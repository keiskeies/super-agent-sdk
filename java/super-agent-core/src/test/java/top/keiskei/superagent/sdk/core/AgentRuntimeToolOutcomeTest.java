package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class AgentRuntimeToolOutcomeTest {
    private static final String YAML = """
            super-agent:
              name: tool-outcome-runtime-test
              default-entry-agent: worker
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              authorization:
                default: controlled
                modes:
                  read-only: {description: read}
                  controlled: {description: controlled}
                  auto-approved: {description: auto}
              security:
                permissions:
                  default: allow
              agents:
                worker:
                  description: worker
                  is-entry: true
                  prompt:
                    content: work
                  powers: [write]
              powers:
                write:
                  description: write
                  input-schema:
                    type: object
                    required: [project-id]
                    properties:
                      project-id: {type: string}
                  handler: {type: bean, bean: write}
                  policy:
                    side-effect: write
                    idempotent: true
                    idempotency-scope: [project-id]
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 2s
            """;

    private JdbcDataSource dataSource;
    private AgentRuntime firstRuntime;
    private AgentRuntime secondRuntime;

    @AfterEach
    void tearDown() throws Exception {
        if (firstRuntime != null) firstRuntime.close();
        if (secondRuntime != null) secondRuntime.close();
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void reconcilesLateHostCallbackAcrossRuntimesWithoutRedispatch() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:runtime-tool-outcome-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        JdbcSessionStore firstStore = new JdbcSessionStore(dataSource, mapper);
        JdbcSessionStore secondStore = new JdbcSessionStore(dataSource, mapper, false);
        CompiledAgentGraph graph = new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8))));
        CountDownLatch releaseTool = new CountDownLatch(1);
        AtomicInteger toolCalls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            toolCalls.incrementAndGet();
            try {
                while (true) releaseTool.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.success(context.toolCallId(), Map.of("id", "late-write"), "written");
        });
        ModelProvider model = provider();
        Actor actor = new Actor("tenant-a", "alice",
                Set.of("super-agent:agent:worker", "super-agent:auto-approved"), null);
        firstRuntime = runtime(graph, powers, firstStore, model, mapper);
        secondRuntime = runtime(graph, powers, secondStore, model, mapper);

        RunHandle handle;
        try {
            handle = firstRuntime.start(TaskRequest.builder().entryAgent("worker").message("write")
                    .authorizationMode("auto-approved").actor(actor).build());
            awaitStatus(firstStore, handle.runId(), RunStatus.OUTCOME_UNKNOWN);
            ToolOutcomeRecord outcome = firstStore.getToolOutcome(handle.runId(), "write-call").orElseThrow();
            assertThat(outcome.status()).isEqualTo(ToolOutcomeRecord.Status.PENDING);
            assertThat(firstStore.getBusinessIdempotencyByOwner(handle.runId(), "write-call").orElseThrow().status())
                    .isEqualTo(BusinessIdempotencyRecord.Status.UNKNOWN);
        } finally {
            releaseTool.countDown();
            firstRuntime.close();
            firstRuntime = null;
        }

        ToolResult result = ToolResult.success("write-call", Map.of("id", "write-1"), "written");
        ToolExecution reconciled = secondRuntime.reconcileToolResult(handle.runId(), "write-call",
                "power:write", result, actor);
        awaitStatus(secondStore, handle.runId(), RunStatus.SUCCEEDED);

        assertThat(reconciled.status()).isEqualTo(ToolExecution.ExecutionStatus.SUCCEEDED);
        assertThat(toolCalls).hasValue(1);
        assertThat(secondStore.getBusinessIdempotencyByOwner(handle.runId(), "write-call").orElseThrow().status())
                .isEqualTo(BusinessIdempotencyRecord.Status.SUCCEEDED);
        assertThat(secondStore.getToolOutcome(handle.runId(), "write-call").orElseThrow().status())
                .isEqualTo(ToolOutcomeRecord.Status.RESOLVED);
        assertThat(secondStore.eventsAfter(handle.runId(), 0).stream().map(AgentEvent::type))
                .contains("tool.reconciled", "run.resumed", "run.completed");
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM sa_run_leases WHERE run_id = ?")) {
            statement.setString(1, handle.runId());
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
        }
        assertThat(secondStore.listToolExecutions(handle.runId())).hasSize(1);
        assertThat(secondRuntime.reconcileToolResult(handle.runId(), "write-call", "power:write", result, actor))
                .isEqualTo(reconciled);

        ToolResult different = ToolResult.success("write-call", Map.of("id", "different"), "written");
        SuperAgentException conflict = catchThrowableOfType(() -> secondRuntime.reconcileToolResult(
                handle.runId(), "write-call", "power:write", different, actor), SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        Actor otherTenant = new Actor("tenant-b", "bob", Set.of(), null);
        SuperAgentException forbidden = catchThrowableOfType(() -> secondRuntime.reconcileToolResult(
                handle.runId(), "write-call", "power:write", result, otherTenant), SuperAgentException.class);
        assertThat(forbidden).isNotNull();
        assertThat(forbidden.getCode()).isEqualTo(ErrorCode.TENANT_FORBIDDEN);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE sa_tool_outcomes SET deadline = '2000-01-01T00:00:00Z'"
                    + " WHERE run_id = '" + handle.runId() + "' AND tool_call_id = 'write-call'");
        }
        SuperAgentException expired = catchThrowableOfType(() -> secondRuntime.reconcileToolResult(
                handle.runId(), "write-call", "power:write", result, actor), SuperAgentException.class);
        assertThat(expired).isNotNull();
        assertThat(expired.getCode()).isEqualTo(ErrorCode.TOOL_OUTCOME_UNKNOWN);
    }

    private AgentRuntime runtime(CompiledAgentGraph graph, PowerRegistry powers, SessionStore store,
                                 ModelProvider model, ObjectMapper mapper) {
        return new AgentRuntime(graph, Map.of("default", model), powers, store,
                new ApprovalManager(store), mapper);
    }

    private static ModelProvider provider() {
        return new ModelProvider() {
            @Override
            public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, false, false, false, 128000, 4096, List.of("off"));
            }

            @Override
            public ModelResponse complete(ModelRequest request) {
                if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                    return ModelResponse.text("done");
                }
                return new ModelResponse("", List.of(new ModelToolCall("write-call", "power:write",
                        Map.of("project-id", "P100"))), Map.of());
            }

            @Override
            public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                throw new UnsupportedOperationException("Non-streaming test provider");
            }
        };
    }

    private static void awaitStatus(SessionStore store, String runId, RunStatus expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            RunStatus status = store.getRun(runId).orElseThrow().status();
            if (status == expected) return;
            if (status == RunStatus.SUCCEEDED || status == RunStatus.FAILED
                    || status == RunStatus.CANCELLED || status == RunStatus.TIMED_OUT) {
                throw new AssertionError("Run ended as " + status);
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not reach " + expected + ": " + store.getRun(runId).orElseThrow()
                + " events=" + store.eventsAfter(runId, 0));
    }
}
