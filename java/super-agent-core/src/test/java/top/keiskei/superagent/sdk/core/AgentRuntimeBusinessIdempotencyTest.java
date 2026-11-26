package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeBusinessIdempotencyTest {
    private static final String YAML = """
            super-agent:
              name: business-idempotency-runtime-test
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
                    required: [project-id, name]
                    properties:
                      project-id: {type: string}
                      name: {type: string}
                  handler: {type: bean, bean: write}
                  policy:
                    side-effect: write
                    idempotent: true
                    idempotency-scope: [project-id]
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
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
    void reusesBusinessResultAcrossRuntimesAndRejectsChangedArguments() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:runtime-business-idempotency-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        JdbcSessionStore firstStore = new JdbcSessionStore(dataSource, mapper);
        JdbcSessionStore secondStore = new JdbcSessionStore(dataSource, mapper, false);
        CompiledAgentGraph graph = new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8))));
        AtomicInteger toolCalls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            toolCalls.incrementAndGet();
            return ToolResult.success(context.toolCallId(), Map.of("id", "write-1", "projectId", input.get("project-id")),
                    "written");
        });
        AtomicReference<Map<String, Object>> arguments = new AtomicReference<>(Map.of(
                "project-id", "P100", "name", "login"));
        ModelProvider model = provider(arguments);
        firstRuntime = runtime(graph, powers, firstStore, model, mapper);
        secondRuntime = runtime(graph, powers, secondStore, model, mapper);

        RunHandle first = firstRuntime.start(TaskRequest.builder().entryAgent("worker").message("write")
                .authorizationMode("auto-approved").build());
        awaitTerminal(firstStore, first.runId(), RunStatus.SUCCEEDED);

        RunHandle replay = secondRuntime.start(TaskRequest.builder().entryAgent("worker").message("write again")
                .authorizationMode("auto-approved").build());
        awaitTerminal(secondStore, replay.runId(), RunStatus.SUCCEEDED);

        assertThat(toolCalls).hasValue(1);
        ToolExecution firstExecution = firstStore.listToolExecutions(first.runId()).get(0);
        ToolExecution replayExecution = secondStore.listToolExecutions(replay.runId()).get(0);
        assertThat(replayExecution.idempotencyKey()).isEqualTo(firstExecution.idempotencyKey());
        assertThat(replayExecution.resultJson()).contains("write-1");
        assertThat(secondStore.eventsAfter(replay.runId(), 0).stream().map(AgentEvent::type))
                .contains("tool.completed", "run.completed")
                .doesNotContain("tool.started");
        BusinessIdempotencyRecord record = secondStore.getBusinessIdempotencyByOwner(first.runId(), "write-call")
                .orElseThrow();
        assertThat(record.status()).isEqualTo(BusinessIdempotencyRecord.Status.SUCCEEDED);
        assertThat(record.ownerRunId()).isEqualTo(first.runId());

        arguments.set(Map.of("project-id", "P100", "name", "different-name"));
        RunHandle conflict = secondRuntime.start(TaskRequest.builder().entryAgent("worker").message("conflict")
                .authorizationMode("auto-approved").build());
        awaitTerminal(secondStore, conflict.runId(), RunStatus.FAILED);

        assertThat(secondStore.getRun(conflict.runId()).orElseThrow().error().getCode())
                .isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        assertThat(toolCalls).hasValue(1);
    }

    private AgentRuntime runtime(CompiledAgentGraph graph, PowerRegistry powers, SessionStore store,
                                 ModelProvider model, ObjectMapper mapper) {
        ApprovalManager approvals = new ApprovalManager(store);
        return new AgentRuntime(graph, Map.of("default", model), powers, store, approvals, mapper);
    }

    private static ModelProvider provider(AtomicReference<Map<String, Object>> arguments) {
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
                        arguments.get())), Map.of());
            }

            @Override
            public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                throw new UnsupportedOperationException("Non-streaming test provider");
            }
        };
    }

    private static void awaitTerminal(SessionStore store, String runId, RunStatus expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            Run run = store.getRun(runId).orElseThrow();
            if (run.status() == expected) return;
            if (run.status() == RunStatus.SUCCEEDED || run.status() == RunStatus.FAILED
                    || run.status() == RunStatus.CANCELLED || run.status() == RunStatus.TIMED_OUT) {
                throw new AssertionError("Run ended as " + run.status() + ": "
                        + (run.error() == null ? "no error" : run.error().getCode()));
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish: " + runId);
    }
}
