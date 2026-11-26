package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLNonTransientConnectionException;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class AgentRuntimeJdbcRecoveryTest {
    private static final Actor REQUESTER = new Actor("tenant-a", "alice",
            Set.of("super-agent:agent:worker"), null);
    private static final Actor APPROVER = new Actor("tenant-a", "bob",
            Set.of(DefaultRuntimeAccessPolicy.ADMIN_ROLE), null);
    private static final String YAML = """
            super-agent:
              name: jdbc-runtime-recovery-test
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
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
            """;

    private JdbcDataSource dataSource;
    private ObjectMapper mapper;
    private JdbcSessionStore firstStore;
    private JdbcSessionStore secondStore;
    private PowerRegistry powers;
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:runtime-recovery-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        mapper = new ObjectMapper().findAndRegisterModules();
        firstStore = new JdbcSessionStore(dataSource, mapper);
        secondStore = new JdbcSessionStore(dataSource, mapper, false);
        powers = new PowerRegistry().register("write", (context, input) -> {
            toolCalls.incrementAndGet();
            return ToolResult.success(context.toolCallId(), Map.of("id", "write-1"), "written");
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        for (int index = runtimes.size() - 1; index >= 0; index--) {
            runtimes.get(index).close();
        }
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void recoversExpiredOwnerFromCheckpointAndFencesDelayedWrites() throws Exception {
        SdkConfig config = config(false);
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        CountDownLatch enteredBlockedCall = new CountDownLatch(1);
        CountDownLatch releaseBlockedCall = new CountDownLatch(1);
        CountDownLatch firstModelReturned = new CountDownLatch(1);
        ModelProvider firstModel = provider(request -> {
            if (!hasToolResult(request)) return toolCall();
            enteredBlockedCall.countDown();
            if (!releaseBlockedCall.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("blocked model call was not released");
            }
            firstModelReturned.countDown();
            return ModelResponse.text("");
        });
        AgentRuntime first = runtime(graph, firstModel, firstStore);
        RunHandle handle = first.start(TaskRequest.builder().entryAgent("worker").message("write")
                .authorizationMode("auto-approved").build());
        assertThat(enteredBlockedCall.await(5, TimeUnit.SECONDS)).isTrue();
        awaitCheckpoint(handle.runId());
        RunLease staleLease = currentLease(handle.runId());
        assertThat(staleLease.fencingToken()).isEqualTo(1);

        expireLease(handle.runId());
        AtomicInteger recoveredModelCalls = new AtomicInteger();
        ModelProvider secondModel = provider(request -> {
            recoveredModelCalls.incrementAndGet();
            if (!hasToolResult(request)) throw new AssertionError("Recovery repeated the initial model call");
            return ModelResponse.text("recovered completion");
        });
        AgentRuntime second = runtime(graph, secondModel, secondStore);
        awaitTerminal(handle.runId(), RunStatus.SUCCEEDED);

        Run completed = secondStore.getRun(handle.runId()).orElseThrow();
        assertThat(completed.error()).isNull();
        assertThat(recoveredModelCalls).hasValue(1);
        assertThat(toolCalls).hasValue(1);
        assertThat(secondStore.getCheckpoint(handle.runId())).isEmpty();
        assertThat(fencingToken(handle.runId())).isEqualTo(2);
        assertThat(secondStore.eventsAfter(handle.runId(), 0))
                .filteredOn(event -> "run.completed".equals(event.type()))
                .singleElement().extracting(event -> event.payload().get("content"))
                .isEqualTo("recovered completion");

        releaseBlockedCall.countDown();
        assertThat(firstModelReturned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(secondStore.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertConflict(() -> secondStore.appendEvent(handle.runId(), "stale.event", null, Map.of(), staleLease));
        assertConflict(() -> secondStore.saveCheckpoint(new RunCheckpoint(handle.runId(), graph.configFingerprint(),
                "worker", 0, 99, List.of(), List.of(), 0, Map.of(), Instant.now().plusSeconds(30)), staleLease));
        assertThat(secondStore.eventsAfter(handle.runId(), 0).stream().map(AgentEvent::type))
                .doesNotContain("stale.event");
    }

    @Test
    void degradedStorageBlocksNewDispatchUntilAHealthProbeRecovers() throws Exception {
        AtomicBoolean offline = new AtomicBoolean(false);
        DataSource intermittent = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getConnection") && offline.get()) {
                        throw new SQLNonTransientConnectionException("Database offline");
                    }
                    try {
                        return method.invoke(dataSource, arguments);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
        JdbcSessionStore recovering = new JdbcSessionStore(intermittent, mapper);
        CompiledAgentGraph graph = new ConfigCompiler().compile(config(false));
        AtomicInteger modelCalls = new AtomicInteger();
        ModelProvider model = provider(request -> {
            modelCalls.incrementAndGet();
            return hasToolResult(request) ? ModelResponse.text("recovered") : toolCall();
        });
        AgentRuntime runtime = runtime(graph, model, recovering);

        offline.set(true);
        assertThat(recovering.isHealthy()).isFalse();
        assertThatThrownBy(() -> runtime.start(TaskRequest.builder().entryAgent("worker").message("write")
                .authorizationMode("auto-approved").build()))
                .isInstanceOfSatisfying(SuperAgentException.class, error ->
                        assertThat(error.getCode()).isEqualTo(ErrorCode.SESSION_STORE_UNAVAILABLE));
        assertThat(modelCalls).hasValue(0);
        assertThat(toolCalls).hasValue(0);

        offline.set(false);
        assertThat(recovering.isHealthy()).isTrue();
        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("worker").message("write")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId(), RunStatus.SUCCEEDED);
        assertThat(modelCalls).hasValue(2);
        assertThat(toolCalls).hasValue(1);
    }

    @Test
    void remoteCancellationInterruptsOwnerAndFinalizesOnce() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config(false));
        CountDownLatch enteredBlockedCall = new CountDownLatch(1);
        CountDownLatch releaseBlockedCall = new CountDownLatch(1);
        ModelProvider firstModel = provider(request -> {
            if (!hasToolResult(request)) return toolCall();
            enteredBlockedCall.countDown();
            if (!releaseBlockedCall.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("blocked model call was not released");
            }
            return ModelResponse.text("late completion");
        });
        AgentRuntime first = runtime(graph, firstModel, firstStore);
        RunHandle handle = first.start(TaskRequest.builder().entryAgent("worker").message("write")
                .authorizationMode("auto-approved").build());
        assertThat(enteredBlockedCall.await(5, TimeUnit.SECONDS)).isTrue();
        awaitCheckpoint(handle.runId());

        AtomicInteger secondModelCalls = new AtomicInteger();
        AgentRuntime second = runtime(graph, provider(request -> {
            secondModelCalls.incrementAndGet();
            return ModelResponse.text("must not run");
        }), secondStore);
        assertThat(secondModelCalls).hasValue(0);

        second.cancel(handle.runId());
        assertThat(secondStore.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
        awaitTerminal(handle.runId(), RunStatus.CANCELLED);
        releaseBlockedCall.countDown();

        assertThat(toolCalls).hasValue(1);
        assertThat(secondModelCalls).hasValue(0);
        assertThat(secondStore.getCheckpoint(handle.runId())).isEmpty();
        assertThat(secondStore.eventsAfter(handle.runId(), 0).stream().map(AgentEvent::type))
                .containsOnlyOnce("run.cancel_requested")
                .containsOnlyOnce("run.cancelled")
                .doesNotContain("run.completed", "run.failed");
    }

    @Test
    void remoteApprovalIsPolledAndConsumedByOwner() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config(true));
        ModelProvider model = provider(request -> hasToolResult(request)
                ? ModelResponse.text("approved completion") : toolCall());
        AgentRuntime first = runtime(graph, model, firstStore);
        RunHandle handle = first.start(TaskRequest.builder().entryAgent("worker").message("write")
                .actor(REQUESTER).authorizationMode("controlled").build());
        awaitStatus(handle.runId(), RunStatus.WAITING_APPROVAL);
        Approval approval = firstStore.listApprovals(handle.runId()).stream()
                .filter(item -> item.status() == Approval.ApprovalStatus.PENDING)
                .findFirst().orElseThrow();

        AtomicInteger secondModelCalls = new AtomicInteger();
        AgentRuntime second = runtime(graph, provider(request -> {
            secondModelCalls.incrementAndGet();
            return ModelResponse.text("must not run");
        }), secondStore);
        assertThat(secondModelCalls).hasValue(0);
        Approval decided = second.decideApproval(APPROVER, approval.approvalId(), true,
                approval.actionHash(), "verified by another instance");
        assertThat(decided.status()).isEqualTo(Approval.ApprovalStatus.APPROVED);

        awaitTerminal(handle.runId(), RunStatus.SUCCEEDED);
        assertThat(toolCalls).hasValue(1);
        assertThat(secondModelCalls).hasValue(0);
        assertThat(secondStore.getApproval(approval.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.CONSUMED);
        assertThat(secondStore.eventsAfter(handle.runId(), 0).stream().map(AgentEvent::type))
                .containsOnlyOnce("tool.approval.decided")
                .containsOnlyOnce("run.completed");
    }

    private AgentRuntime runtime(CompiledAgentGraph graph, ModelProvider model, SessionStore store) {
        ApprovalManager approvals = new ApprovalManager(store, Executors.newSingleThreadScheduledExecutor(),
                new DefaultRuntimeAccessPolicy(), graph.security().getApproval());
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", model), powers, store, approvals, mapper);
        runtimes.add(runtime);
        return runtime;
    }

    private SdkConfig config(boolean explicitAsk) {
        SdkConfig config = new ConfigLoader().load(new ByteArrayInputStream(
                YAML.getBytes(StandardCharsets.UTF_8)));
        if (explicitAsk) {
            SdkConfig.PermissionRule rule = new SdkConfig.PermissionRule();
            rule.getMatch().setTools(List.of("power:write"));
            rule.setEffect("ask");
            config.getSecurity().getPermissions().setRules(List.of(rule));
        }
        return config;
    }

    private static ModelProvider provider(Completer completer) {
        return new ModelProvider() {
            @Override
            public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, false, false, false, 128000, 4096, List.of("off"));
            }

            @Override
            public ModelResponse complete(ModelRequest request) {
                try {
                    return completer.complete(request);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Model call interrupted");
                } catch (Exception error) {
                    throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, error.getMessage(), false,
                            Map.of("cause", error.getClass().getSimpleName()));
                }
            }

            @Override
            public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                throw new UnsupportedOperationException("Non-streaming test provider");
            }
        };
    }

    private static ModelResponse toolCall() {
        return new ModelResponse("", List.of(new ModelToolCall("write-call", "power:write",
                Map.of("project-id", "P100", "name", "login"))), Map.of());
    }

    private static boolean hasToolResult(ModelRequest request) {
        return request.messages().stream().anyMatch(message -> "tool".equals(message.role()));
    }

    private void awaitCheckpoint(String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (firstStore.getCheckpoint(runId).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(firstStore.getCheckpoint(runId)).isPresent();
    }

    private void awaitStatus(String runId, RunStatus status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (secondStore.getRun(runId).orElseThrow().status() == status) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not reach " + status + ": " + runId);
    }

    private void awaitTerminal(String runId, RunStatus expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            Run run = secondStore.getRun(runId).orElseThrow();
            if (run.status() == expected) return;
            if (run.status() == RunStatus.SUCCEEDED || run.status() == RunStatus.FAILED
                    || run.status() == RunStatus.CANCELLED || run.status() == RunStatus.TIMED_OUT) {
                throw new AssertionError("Run ended as " + run.status() + " instead of " + expected
                        + ": " + (run.error() == null ? "no error" : run.error().getCode()));
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish: " + runId + " events=" + secondStore.eventsAfter(runId, 0));
    }

    private RunLease currentLease(String runId) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT owner_id, fencing_token, expires_at FROM sa_run_leases WHERE run_id = ?
                     """)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return new RunLease(runId, rows.getString("owner_id"), rows.getLong("fencing_token"),
                        Instant.parse(rows.getString("expires_at")));
            }
        }
    }

    private void expireLease(String runId) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE sa_run_leases SET expires_at = ? WHERE run_id = ?
                     """)) {
            statement.setString(1, Instant.now().minusSeconds(1).toString());
            statement.setString(2, runId);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private long fencingToken(String runId) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT last_fencing_token FROM sa_runs WHERE run_id = ?
                     """)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private interface Completer {
        ModelResponse complete(ModelRequest request) throws Exception;
    }

    private static void assertConflict(Runnable operation) {
        SuperAgentException conflict = catchThrowableOfType(operation::run, SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
    }
}
