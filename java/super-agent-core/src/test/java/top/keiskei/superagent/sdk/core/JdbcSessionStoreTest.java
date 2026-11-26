package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JdbcSessionStoreTest {
    private static final Instant CREATED_AT = Instant.parse("2026-11-24T10:00:00.123456789Z");
    private static final Instant UPDATED_AT = Instant.parse("2026-11-24T10:01:00.987654321Z");
    private static final Instant EXPIRES_AT = Instant.parse("2026-11-24T11:00:00Z");

    private JdbcDataSource dataSource;
    private ObjectMapper mapper;
    private JdbcSessionStore store;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:jdbc-store-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        mapper = new ObjectMapper().findAndRegisterModules();
        store = new JdbcSessionStore(dataSource, mapper);
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void createsRequiredSchemaAndSupportsDisablingInitialization() throws Exception {
        List<String> tables = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getTables(null, null, "SA_%", new String[] { "TABLE" })) {
            while (rows.next()) {
                tables.add(rows.getString("TABLE_NAME"));
            }
        }
        assertThat(tables).containsExactlyInAnyOrder("SA_SESSIONS", "SA_SESSION_IDEMPOTENCY", "SA_RUNS",
                "SA_RUN_IDEMPOTENCY", "SA_RUN_LEASES", "SA_EVENTS", "SA_APPROVALS", "SA_TOOL_EXECUTIONS",
                "SA_TOOL_EXECUTIONS_V2", "SA_TOOL_IDEMPOTENCY", "SA_TOOL_OUTCOMES", "SA_RUN_CHECKPOINTS",
                "SA_EVENT_OUTBOX", "SA_EVENT_DELIVERIES", "SA_EVENT_INBOX", "SA_STORAGE_HEALTH",
                "SA_RESOURCE_WRITE_GATES", "SA_RESOURCE_WRITE_LOCKS", "SA_RETENTION_GATE");

        Session session = store.createSession(actor("tenant-a"), null);
        JdbcSessionStore reopened = new JdbcSessionStore(dataSource, mapper, false);
        assertThat(reopened.getSession(session.sessionId())).contains(session);
    }

    @Test
    void persistsSessionRunEventApprovalAndToolExecutionWithCanonicalJson() throws Exception {
        Actor actor = new Actor("tenant-a", "user-a", Set.of("writer", "reader"), "service-a");
        Session created = store.createSession(actor, null);
        try (Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "UPDATE sa_sessions SET created_at = ? WHERE session_id = ?")) {
            statement.setString(1, CREATED_AT.toString());
            statement.setString(2, created.sessionId());
            statement.executeUpdate();
        }
        Session session = new Session(created.sessionId(), actor, CREATED_AT, Map.of());

        Run run = run(session, null, RunStatus.QUEUED);
        assertThat(store.createRun(run)).isEqualTo(run);
        assertThat(store.getRun(run.runId())).contains(run);
        assertThat(store.listRuns(session.sessionId())).containsExactly(run);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT actor_json, created_at FROM sa_sessions")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("created_at")).isEqualTo(CREATED_AT.toString());
            assertThat(rows.getString("actor_json")).contains("\"roles\":[\"reader\",\"writer\"]");
        }

        AgentEvent first = store.appendEvent(run.runId(), "run.started", "trace-1",
                Map.of("z", 3, "a", Map.of("y", 2, "x", 1)));
        AgentEvent second = store.appendEvent(run.runId(), "message.delta", "trace-2", Map.of("delta", "hello"));
        assertThat(first.schemaVersion()).isEqualTo(2);
        assertThat(first.sessionId()).isEqualTo(session.sessionId());
        assertThat(first.agentId()).isEqualTo("supervisor");
        assertThat(first.payloadHash()).startsWith("sha256:");
        assertThat(first.sequence()).isEqualTo(1);
        assertThat(second.sequence()).isEqualTo(2);
        assertThat(store.eventsAfter(run.runId(), 0)).containsExactly(first, second);
        assertThat(store.eventsAfter(run.runId(), 1)).containsExactly(second);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isEqualTo(2);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT payload_json, event_timestamp FROM sa_events WHERE sequence = 1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("payload_json")).isEqualTo("{\"a\":{\"x\":1,\"y\":2},\"z\":3}");
            assertThat(rows.getString("event_timestamp")).isEqualTo(first.timestamp().toString());
        }

        Actor approver = new Actor("tenant-a", "approver-a", Set.of("super-agent:approver"), "service-a");
        Approval approval = new Approval("approval-1", run.runId(), "call-1", "power:write", "sha256:action",
                Approval.ApprovalStatus.PENDING, EXPIRES_AT, "approval required", actor, "supervisor",
                "project", "P100", null, null);
        assertThat(store.createApproval(approval)).isEqualTo(approval);
        Approval decided = new Approval(approval.approvalId(), approval.runId(), approval.toolCallId(),
                approval.toolName(), approval.actionHash(), Approval.ApprovalStatus.APPROVED,
                approval.expiresAt(), approval.reason(), actor, "supervisor", "project", "P100",
                approver, "verified");
        assertThat(store.updateApproval(decided)).isEqualTo(decided);
        assertThat(store.getApproval(decided.approvalId())).contains(decided);
        assertThat(store.listApprovals(run.runId())).containsExactly(decided);

        ToolExecution execution = new ToolExecution("call-1", run.runId(), "power:write", "write",
                Map.of("z", 3, "a", Map.of("y", 2, "x", 1)), "tool-key",
                ToolExecution.DispatchPhase.INTENT_PERSISTED, ToolExecution.ExecutionStatus.PENDING,
                "{\"z\":3,\"a\":{\"y\":2,\"x\":1}}", CREATED_AT, CREATED_AT);
        assertThat(store.saveToolExecution(execution)).isEqualTo(execution);
        ToolExecution persisted = store.getToolExecution(run.runId(), execution.toolCallId()).orElseThrow();
        assertThat(persisted.arguments()).isEqualTo(execution.arguments());
        assertThat(persisted.resultJson()).isEqualTo("{\"a\":{\"x\":1,\"y\":2},\"z\":3}");
        assertThat(persisted.createdAt()).isEqualTo(CREATED_AT);
        assertThat(persisted.updatedAt()).isEqualTo(CREATED_AT);
        assertThat(store.listToolExecutions(run.runId())).containsExactly(persisted);

        ToolExecution completed = new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(),
                execution.name(), execution.arguments(), execution.idempotencyKey(),
                ToolExecution.DispatchPhase.RESULT_PERSISTED, ToolExecution.ExecutionStatus.SUCCEEDED,
                "{\"ok\":true}", execution.createdAt(), UPDATED_AT);
        assertThat(store.saveToolExecution(completed)).isEqualTo(completed);
        assertThat(store.getToolExecution(completed.runId(), completed.toolCallId())).contains(completed);
    }

    @Test
    void savingToolExecutionForMissingRunReturnsDomainError() {
        ToolExecution execution = new ToolExecution("call-missing", "missing-run", "power:write", "write",
                Map.of(), "tool-key", ToolExecution.DispatchPhase.INTENT_PERSISTED,
                ToolExecution.ExecutionStatus.PENDING, null, CREATED_AT, CREATED_AT);

        SuperAgentException failure = catchThrowableOfType(() -> store.saveToolExecution(execution),
                SuperAgentException.class);
        assertThat(failure).isNotNull();
        assertThat(failure.getCode()).isEqualTo(ErrorCode.RUN_NOT_FOUND);
    }

    @Test
    void persistsAndReplacesExecutionCheckpoints() {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.RUNNING);
        store.createRun(run);
        ModelToolCall call = new ModelToolCall("call-1", "power:api-create", Map.of("project-id", "P100", "name", "登录接口"));
        RunCheckpoint checkpoint = new RunCheckpoint(run.runId(), "sha256:config", "api-agent", 1, 3,
                List.of(ModelMessage.system("system"), ModelMessage.user("create api"), ModelMessage.assistant(null, List.of(call))),
                List.of(call), 0, Map.of("inputTokens", 12, "outputTokens", 8), CREATED_AT.plusSeconds(60));

        store.saveCheckpoint(checkpoint);
        assertThat(store.getCheckpoint(run.runId())).contains(checkpoint);

        List<ModelMessage> messages = new ArrayList<>(checkpoint.messages());
        messages.add(ModelMessage.tool("{\"id\":\"api-1\"}", "call-1", "power:api-create"));
        RunCheckpoint advanced = new RunCheckpoint(run.runId(), checkpoint.configFingerprint(), checkpoint.agentId(),
                checkpoint.depth(), checkpoint.nextStep() + 1, messages, checkpoint.pendingToolCalls(),
                1, Map.of("inputTokens", 24, "outputTokens", 16), checkpoint.deadline());
        store.saveCheckpoint(advanced);
        assertThat(store.getCheckpoint(run.runId())).contains(advanced);

        store.deleteCheckpoint(run.runId());
        assertThat(store.getCheckpoint(run.runId())).isEmpty();
    }

    @Test
    void sessionIdempotencyIsScopedByTenantAndListsOnlyTheRequestedTenant() {
        Actor first = actor("tenant-a");
        Session session = store.createSession(first, "session-key");
        assertThat(store.createSession(first, "session-key")).isEqualTo(session);
        assertThat(store.createSession(new Actor("tenant-a", "another-user", Set.of(), null), "session-key"))
                .isEqualTo(session);

        Session otherTenant = store.createSession(actor("tenant-b"), "session-key");
        assertThat(otherTenant.sessionId()).isNotEqualTo(session.sessionId());
        assertThat(store.listSessions(first)).containsExactly(session);
        assertThat(store.listSessions(actor("tenant-b"))).containsExactly(otherTenant);
        assertThat(store.getSession("missing")).isEmpty();
    }

    @Test
    void runIdempotencyUsesCanonicalRequestComparisonAndRejectsDifferentRequests() {
        Session session = store.createSession(actor("tenant-a"), null);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("z", 1);
        context.put("a", Map.of("y", 2, "x", 3));
        Run original = run(session, "run-key", RunStatus.QUEUED, context);
        assertThat(store.createRun(original)).isEqualTo(original);

        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("a", Map.of("x", 3, "y", 2));
        reordered.put("z", 1);
        Run retry = run(session, "run-key", RunStatus.QUEUED, reordered);
        assertThat(store.createRun(retry)).isEqualTo(original);
        assertThat(store.listRuns(session.sessionId())).containsExactly(original);

        Run different = run(session, "run-key", RunStatus.QUEUED, Map.of("different", true));
        SuperAgentException conflict = catchThrowableOfType(() -> store.createRun(different), SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        assertThat(store.listRuns(session.sessionId())).containsExactly(original);

        Session otherTenant = store.createSession(actor("tenant-b"), null);
        Run tenantRun = run(otherTenant, "run-key", RunStatus.QUEUED, Map.of("different", true));
        assertThat(store.createRun(tenantRun)).isEqualTo(tenantRun);
    }

    @Test
    void updateRunUsesSequenceOptimisticLockAndRoundTripsErrors() {
        Session session = store.createSession(actor("tenant-a"), null);
        Run original = run(session, null, RunStatus.QUEUED);
        store.createRun(original);
        store.appendEvent(original.runId(), "run.started", original.runId(), Map.of());

        SuperAgentException staleConflict = catchThrowableOfType(
                () -> store.updateRun(withState(original, RunStatus.RUNNING, 0, null)), SuperAgentException.class);
        assertThat(staleConflict).isNotNull();
        assertThat(staleConflict.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);

        Run current = store.getRun(original.runId()).orElseThrow();
        SuperAgentException error = new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "tool failed", true,
                Map.of("toolCallId", "call-1", "retryAfter", 30));
        Run updated = withState(current, RunStatus.FAILED, current.sequence(), error);
        assertThat(store.updateRun(updated)).isEqualTo(updated);

        Run persisted = store.getRun(original.runId()).orElseThrow();
        assertThat(persisted.status()).isEqualTo(RunStatus.FAILED);
        assertThat(persisted.sequence()).isEqualTo(1);
        assertThat(persisted.updatedAt()).isEqualTo(UPDATED_AT);
        assertThat(persisted.error().getCode()).isEqualTo(ErrorCode.TOOL_EXECUTION_FAILED);
        assertThat(persisted.error().getMessage()).isEqualTo("tool failed");
        assertThat(persisted.error().isRetryable()).isTrue();
        assertThat(persisted.error().getDetails()).isEqualTo(error.getDetails());

        SuperAgentException missing = catchThrowableOfType(
                () -> store.updateRun(withState(original, RunStatus.RUNNING, 0, null)), SuperAgentException.class);
        assertThat(missing).isNotNull();
        assertThat(missing.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);

        Run unknown = new Run("missing-run", session.sessionId(), null, "supervisor", RunStatus.RUNNING,
                original.request(), "sha256:config", 0, CREATED_AT, UPDATED_AT, null);
        SuperAgentException notFound = catchThrowableOfType(() -> store.updateRun(unknown), SuperAgentException.class);
        assertThat(notFound).isNotNull();
        assertThat(notFound.getCode()).isEqualTo(ErrorCode.RUN_NOT_FOUND);
    }

    @Test
    void appendEventRollsBackEventInsertWhenRunSequenceUpdateFails() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.QUEUED);
        store.createRun(run);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_runs ADD CONSTRAINT ck_test_no_sequence_advance CHECK (sequence < 1)");
        }

        SuperAgentException failure = catchThrowableOfType(
                () -> store.appendEvent(run.runId(), "run.started", run.runId(), Map.of()), SuperAgentException.class);
        assertThat(failure).isNotNull();
        assertThat(failure.getCode()).isEqualTo(ErrorCode.SESSION_STORE_UNAVAILABLE);
        assertThat(failure.getCause()).isInstanceOf(SQLException.class);
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_runs DROP CONSTRAINT ck_test_no_sequence_advance");
        }
        AgentEvent event = store.appendEvent(run.runId(), "run.started", run.runId(), Map.of());
        assertThat(event.sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(run.runId(), 0)).containsExactly(event);
    }

    @Test
    void concurrentAppendsKeepSequencesContiguousAndUnique() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.RUNNING);
        store.createRun(run);

        int workers = 4;
        int eventsPerWorker = 10;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Callable<AgentEvent>> tasks = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) {
                int workerNumber = worker;
                tasks.add(() -> {
                    start.await();
                    AgentEvent last = null;
                    for (int eventNumber = 0; eventNumber < eventsPerWorker; eventNumber++) {
                        last = store.appendEvent(run.runId(), "worker.event", "trace-" + workerNumber,
                                Map.of("worker", workerNumber, "eventNumber", eventNumber));
                    }
                    return last;
                });
            }
            List<Future<AgentEvent>> futures = new ArrayList<>();
            for (Callable<AgentEvent> task : tasks) {
                futures.add(executor.submit(task));
            }
            start.countDown();
            for (Future<AgentEvent> future : futures) {
                assertThat(future.get(15, TimeUnit.SECONDS)).isNotNull();
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        List<AgentEvent> events = store.eventsAfter(run.runId(), 0);
        assertThat(events).hasSize(workers * eventsPerWorker);
        assertThat(events).extracting(AgentEvent::sequence)
                .containsExactlyElementsOf(LongStream.rangeClosed(1, workers * eventsPerWorker).boxed().toList());
        assertThat(events).extracting(AgentEvent::eventId).doesNotHaveDuplicates();
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isEqualTo(workers * eventsPerWorker);
    }

    @Test
    void listsNonTerminalRunsAndFiltersToolExecutionsByRun() {
        Session session = store.createSession(actor("tenant-a"), null);
        List<Run> runs = new ArrayList<>();
        for (RunStatus status : RunStatus.values()) {
            Run run = run(session, null, status);
            store.createRun(run);
            runs.add(run);
        }
        assertThat(store.listNonTerminalRuns()).containsExactlyInAnyOrder(
                runWithStatus(runs, RunStatus.QUEUED), runWithStatus(runs, RunStatus.RUNNING),
                runWithStatus(runs, RunStatus.DISPATCHING), runWithStatus(runs, RunStatus.WAITING_APPROVAL),
                runWithStatus(runs, RunStatus.CANCEL_REQUESTED), runWithStatus(runs, RunStatus.OUTCOME_UNKNOWN));

        Run first = runWithStatus(runs, RunStatus.RUNNING);
        Run second = runWithStatus(runs, RunStatus.DISPATCHING);
        ToolExecution firstExecution = toolExecution(first, "call-1");
        ToolExecution secondExecution = toolExecution(second, "call-1");
        store.saveToolExecution(firstExecution);
        store.saveToolExecution(secondExecution);
        assertThat(store.getToolExecution(first.runId(), "call-1")).contains(firstExecution);
        assertThat(store.getToolExecution(second.runId(), "call-1")).contains(secondExecution);
        assertThat(store.getToolExecution(first.runId(), "missing")).isEmpty();
        assertThat(store.listToolExecutions(first.runId())).containsExactly(firstExecution);
        assertThat(store.listToolExecutions(second.runId())).containsExactly(secondExecution);
        assertThat(store.listToolExecutions("missing-run")).isEmpty();
    }

    @Test
    void migratesLegacyToolExecutionsBeforeEnforcingRunScopedIdentity() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run first = run(session, null, RunStatus.RUNNING);
        Run second = run(session, null, RunStatus.RUNNING);
        store.createRun(first);
        store.createRun(second);
        ToolExecution legacy = toolExecution(first, "shared-call");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE sa_tool_executions_v2");
            statement.execute("DROP TABLE sa_tool_executions");
            statement.execute("""
                    CREATE TABLE sa_tool_executions (
                        run_id VARCHAR(255) NOT NULL,
                        tool_call_id VARCHAR(255) PRIMARY KEY,
                        capability_id VARCHAR(255) NOT NULL,
                        name VARCHAR(255) NOT NULL,
                        arguments_json CLOB NOT NULL,
                        idempotency_key VARCHAR(255),
                        dispatch_phase VARCHAR(32) NOT NULL,
                        status VARCHAR(32) NOT NULL,
                        result_json CLOB,
                        created_at VARCHAR(64) NOT NULL,
                        updated_at VARCHAR(64) NOT NULL,
                        CONSTRAINT fk_sa_tool_executions_run
                            FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
                    )
                    """);
            try (java.sql.PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO sa_tool_executions
                        (run_id, tool_call_id, capability_id, name, arguments_json, idempotency_key,
                         dispatch_phase, status, result_json, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                insert.setString(1, legacy.runId());
                insert.setString(2, legacy.toolCallId());
                insert.setString(3, legacy.capabilityId());
                insert.setString(4, legacy.name());
                insert.setString(5, "{\"projectId\":\"P100\"}");
                insert.setString(6, legacy.idempotencyKey());
                insert.setString(7, legacy.dispatchPhase().name());
                insert.setString(8, legacy.status().name());
                insert.setString(9, legacy.resultJson());
                insert.setString(10, legacy.createdAt().toString());
                insert.setString(11, legacy.updatedAt().toString());
                insert.executeUpdate();
            }
        }

        JdbcSessionStore reopened = new JdbcSessionStore(dataSource, mapper);
        assertThat(reopened.getToolExecution(first.runId(), "shared-call")).contains(legacy);
        ToolExecution secondExecution = toolExecution(second, "shared-call");
        reopened.saveToolExecution(secondExecution);
        assertThat(reopened.getToolExecution(second.runId(), "shared-call")).contains(secondExecution);
        assertThat(reopened.listToolExecutions(first.runId())).containsExactly(legacy);
        assertThat(reopened.listToolExecutions(second.runId())).containsExactly(secondExecution);

        new JdbcSessionStore(dataSource, mapper);
        assertThat(reopened.listToolExecutions(first.runId())).containsExactly(legacy);
        assertThat(reopened.listToolExecutions(second.runId())).containsExactly(secondExecution);
    }

    @Test
    void migratesLegacyApprovalsWithoutLosingPendingDecisions() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.WAITING_APPROVAL);
        store.createRun(run);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE sa_approvals");
            statement.execute("""
                    CREATE TABLE sa_approvals (
                        approval_id VARCHAR(255) PRIMARY KEY,
                        run_id VARCHAR(255) NOT NULL,
                        tool_call_id VARCHAR(255) NOT NULL,
                        tool_name VARCHAR(255) NOT NULL,
                        action_hash VARCHAR(255) NOT NULL,
                        status VARCHAR(32) NOT NULL,
                        expires_at VARCHAR(64),
                        reason VARCHAR(1024),
                        CONSTRAINT fk_sa_approvals_run
                            FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
                    )
                    """);
            try (java.sql.PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO sa_approvals
                        (approval_id, run_id, tool_call_id, tool_name, action_hash, status, expires_at, reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                insert.setString(1, "legacy-approval");
                insert.setString(2, run.runId());
                insert.setString(3, "legacy-call");
                insert.setString(4, "power:write");
                insert.setString(5, "sha256:legacy");
                insert.setString(6, Approval.ApprovalStatus.PENDING.name());
                insert.setString(7, EXPIRES_AT.toString());
                insert.setString(8, "legacy approval");
                insert.executeUpdate();
            }
        }

        JdbcSessionStore reopened = new JdbcSessionStore(dataSource, mapper);
        Approval migrated = reopened.getApproval("legacy-approval").orElseThrow();
        assertThat(migrated.status()).isEqualTo(Approval.ApprovalStatus.PENDING);
        assertThat(migrated.requestedBy()).isNull();
        assertThat(migrated.agentId()).isNull();
        assertThat(migrated.resourceType()).isNull();
        assertThat(migrated.resourceId()).isNull();
        assertThat(migrated.decidedBy()).isNull();
        assertThat(migrated.decisionReason()).isNull();

        Actor approver = new Actor("tenant-a", "approver-a", Set.of("super-agent:admin"), null);
        Approval decided = new Approval(migrated.approvalId(), migrated.runId(), migrated.toolCallId(),
                migrated.toolName(), migrated.actionHash(), Approval.ApprovalStatus.APPROVED,
                migrated.expiresAt(), migrated.reason(), null, null, null, null, approver, "approved");
        assertThat(reopened.updateApproval(decided)).isEqualTo(decided);
        assertThat(reopened.getApproval(decided.approvalId())).contains(decided);
    }

    @Test
    void reportsMissingRunOnAppendAndRejectsInvalidToolResultJson() {
        SuperAgentException missing = catchThrowableOfType(
                () -> store.appendEvent("missing-run", "run.started", null, Map.of()), SuperAgentException.class);
        assertThat(missing).isNotNull();
        assertThat(missing.getCode()).isEqualTo(ErrorCode.RUN_NOT_FOUND);

        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.RUNNING);
        store.createRun(run);
        ToolExecution invalid = new ToolExecution("call-1", run.runId(), "power:write", "write", Map.of(),
                null, ToolExecution.DispatchPhase.INTENT_PERSISTED, ToolExecution.ExecutionStatus.PENDING,
                "not-json", CREATED_AT, CREATED_AT);
        SuperAgentException invalidJson = catchThrowableOfType(
                () -> store.saveToolExecution(invalid), SuperAgentException.class);
        assertThat(invalidJson).isNotNull();
        assertThat(invalidJson.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
        assertThat(store.getToolExecution(invalid.runId(), invalid.toolCallId())).isEmpty();
    }

    @Test
    void connectionFailureFailsClosedUntilAnExplicitHealthProbeSucceeds() throws Exception {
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
        JdbcSessionStore recovering = new JdbcSessionStore(intermittent, mapper, false);

        offline.set(true);
        assertThat(recovering.isHealthy()).isFalse();
        offline.set(false);

        assertThatThrownBy(() -> recovering.getRun("run-1"))
                .isInstanceOfSatisfying(SuperAgentException.class, error ->
                        assertThat(error.getCode()).isEqualTo(ErrorCode.SESSION_STORE_UNAVAILABLE));
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT status FROM sa_storage_health WHERE namespace = 'super_agent'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("status")).isEqualTo("DEGRADED");
        }

        assertThat(recovering.isHealthy()).isTrue();
        assertThat(recovering.getRun("run-1")).isEmpty();
    }

    @Test
    void terminalStateEventsAndOutboxCommitAtomically() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.RUNNING);
        store.createRun(run);
        Run updated = store.saveRunAndEvents(withState(run, RunStatus.SUCCEEDED, 0, null), List.of(
                new EventDraft("usage.recorded", "trace", Map.of("totalTokens", 3)),
                new EventDraft("run.completed", "trace", Map.of("content", "done"))), null);

        assertThat(updated.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(updated.sequence()).isEqualTo(2);
        assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::sequence).containsExactly(1L, 2L);
        assertThat(store.eventsAfter(run.runId(), 0)).allSatisfy(event -> {
            assertThat(event.sessionId()).isEqualTo(session.sessionId());
            assertThat(event.payloadHash()).startsWith("sha256:");
        });
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM sa_event_outbox")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(2);
        }
    }

    @Test
    void mirroredEventAppendCommitsBothStreamsAndRejectsAStaleMirrorLease() {
        Session session = store.createSession(actor("tenant-a"), null);
        Run parent = run(session, null, RunStatus.RUNNING);
        Run child = new Run("child-run", session.sessionId(), parent.runId(), "worker", RunStatus.RUNNING,
                parent.request(), parent.configFingerprint(), 0, CREATED_AT, CREATED_AT, null);
        store.createRun(parent);
        store.createRun(child);
        RunLease parentLease = store.acquireRunLease(parent.runId(), "owner", Duration.ofMinutes(5)).orElseThrow();
        RunLease childLease = store.acquireRunLease(child.runId(), "owner", Duration.ofMinutes(5)).orElseThrow();
        SessionStore.EventMirror mirror = new SessionStore.EventMirror(parent.runId(), List.of(
                new EventDraft("tool.started", parent.runId(), Map.of("childRunId", child.runId(), "callId", "call-1"))));

        AgentEvent appended = store.appendEventWithMirror(child.runId(), "tool.started", child.runId(),
                Map.of("callId", "call-1"), mirror, childLease, parentLease);

        assertThat(appended.sequence()).isEqualTo(1);
        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(parent.runId(), 0)).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("tool.started");
            assertThat(event.payload()).containsEntry("childRunId", child.runId());
        });

        RunLease staleMirrorLease = new RunLease(parent.runId(), parentLease.ownerId(),
                parentLease.fencingToken() + 1, parentLease.expiresAt());
        SuperAgentException failure = catchThrowableOfType(() -> store.appendEventWithMirror(
                child.runId(), "tool.completed", child.runId(), Map.of("callId", "call-1"),
                new SessionStore.EventMirror(parent.runId(), List.of(
                        new EventDraft("tool.completed", parent.runId(), Map.of("childRunId", child.runId())))),
                childLease, staleMirrorLease), SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.getMessage()).contains(parent.runId());
        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(child.runId(), 0)).hasSize(1);
        assertThat(store.eventsAfter(parent.runId(), 0)).hasSize(1);
    }

    @Test
    void mirroredRunTransitionCommitsStatusEventsAndBothSequences() {
        Session session = store.createSession(actor("tenant-a"), null);
        Run parent = run(session, null, RunStatus.RUNNING);
        Run child = new Run("child-run", session.sessionId(), parent.runId(), "worker", RunStatus.RUNNING,
                parent.request(), parent.configFingerprint(), 0, CREATED_AT, CREATED_AT, null);
        store.createRun(parent);
        store.createRun(child);
        RunLease parentLease = store.acquireRunLease(parent.runId(), "owner", Duration.ofMinutes(5)).orElseThrow();
        RunLease childLease = store.acquireRunLease(child.runId(), "owner", Duration.ofMinutes(5)).orElseThrow();

        Run updated = store.saveRunAndEventsWithMirror(withState(child, RunStatus.FAILED, 0, null),
                List.of(new EventDraft("run.failed", child.runId(), Map.of("reason", "model unavailable"))),
                new SessionStore.EventMirror(parent.runId(), List.of(
                        new EventDraft("tool.outcome_unknown", parent.runId(), Map.of("childRunId", child.runId())))),
                childLease, parentLease);

        assertThat(updated.status()).isEqualTo(RunStatus.FAILED);
        assertThat(updated.sequence()).isEqualTo(1);
        assertThat(store.getRun(parent.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(child.runId(), 0)).extracting(AgentEvent::type).containsExactly("run.failed");
        assertThat(store.eventsAfter(parent.runId(), 0)).singleElement().satisfies(event ->
                assertThat(event.type()).isEqualTo("tool.outcome_unknown"));
    }

    @Test
    void mirrorOutboxFailureRollsBackChildTransitionAndBothEventStreams() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run parent = run(session, null, RunStatus.RUNNING);
        Run child = new Run("child-run", session.sessionId(), parent.runId(), "worker", RunStatus.RUNNING,
                parent.request(), parent.configFingerprint(), 0, CREATED_AT, CREATED_AT, null);
        store.createRun(parent);
        store.createRun(child);
        RunLease parentLease = store.acquireRunLease(parent.runId(), "owner", Duration.ofMinutes(5)).orElseThrow();
        RunLease childLease = store.acquireRunLease(child.runId(), "owner", Duration.ofMinutes(5)).orElseThrow();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_event_outbox ADD CONSTRAINT reject_unknown CHECK (topic <> 'tool.outcome_unknown')");
        }

        SuperAgentException failure = catchThrowableOfType(() -> store.saveRunAndEventsWithMirror(
                withState(child, RunStatus.FAILED, 0, null),
                List.of(new EventDraft("run.failed", child.runId(), Map.of("reason", "model unavailable"))),
                new SessionStore.EventMirror(parent.runId(), List.of(
                        new EventDraft("tool.outcome_unknown", parent.runId(), Map.of("childRunId", child.runId())))),
                childLease, parentLease), SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(store.getRun(child.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.eventsAfter(child.runId(), 0)).isEmpty();
        assertThat(store.eventsAfter(parent.runId(), 0)).isEmpty();
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM sa_event_outbox")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isZero();
        }
    }

    @Test
    void approvalRequestOutboxFailureRollsBackApprovalAndEvent() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.WAITING_APPROVAL);
        store.createRun(run);
        Approval pending = new Approval("approval-1", run.runId(), "call-1", "power:write", "sha256:action",
                Approval.ApprovalStatus.PENDING, Instant.now().plusSeconds(60), "approval required", session.actor(),
                run.agentId(), "project", "P100", null, null);
        EventDraft draft = ApprovalManager.requestDraft(pending, Map.of("projectId", "P100"),
                Map.of("authorization", "controlled"));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_event_outbox ADD CONSTRAINT reject_request CHECK (topic <> 'tool.approval.requested')");
        }

        SuperAgentException failure = catchThrowableOfType(() -> store.createApprovalWithEvent(pending, draft),
                SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(store.getApproval(pending.approvalId())).isEmpty();
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
    }

    @Test
    void approvalDecisionOutboxFailureRollsBackDecisionEventAndRunResume() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.WAITING_APPROVAL);
        store.createRun(run);
        Approval pending = new Approval("approval-1", run.runId(), "call-1", "power:write", "sha256:action",
                Approval.ApprovalStatus.PENDING, Instant.now().plusSeconds(60), "approval required", session.actor(),
                run.agentId(), "project", "P100", null, null);
        store.createApproval(pending);
        Approval approved = new Approval(pending.approvalId(), pending.runId(), pending.toolCallId(), pending.toolName(),
                pending.actionHash(), Approval.ApprovalStatus.APPROVED, pending.expiresAt(), pending.reason(),
                pending.requestedBy(), pending.agentId(), pending.resourceType(), pending.resourceId(),
                new Actor("tenant-a", "approver", Set.of("super-agent:admin"), null), "verified");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_event_outbox ADD CONSTRAINT reject_decision CHECK (topic <> 'tool.approval.decided')");
        }

        SuperAgentException failure = catchThrowableOfType(() -> store.compareAndUpdateApprovalWithEvent(
                pending.approvalId(), Approval.ApprovalStatus.PENDING, approved, ApprovalManager.decisionDraft(approved)),
                SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(store.getApproval(pending.approvalId()).orElseThrow().status()).isEqualTo(Approval.ApprovalStatus.PENDING);
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
    }

    @Test
    void cancellationOutboxFailureRollsBackApprovalExpiryAndCancellation() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.WAITING_APPROVAL);
        store.createRun(run);
        Approval pending = new Approval("approval-1", run.runId(), "call-1", "power:write", "sha256:action",
                Approval.ApprovalStatus.PENDING, Instant.now().plusSeconds(60), "approval required", session.actor(),
                run.agentId(), "project", "P100", null, null);
        store.createApproval(pending);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_event_outbox ADD CONSTRAINT reject_decision CHECK (topic <> 'tool.approval.decided')");
        }

        SuperAgentException failure = catchThrowableOfType(() -> store.requestRunCancellation(run.runId(), "cancel"),
                SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(store.getApproval(pending.approvalId()).orElseThrow().status()).isEqualTo(Approval.ApprovalStatus.PENDING);
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
    }

    @Test
    void bulkApprovalExpiryOutboxFailureRollsBackAllDecisions() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.WAITING_APPROVAL);
        store.createRun(run);
        Approval first = new Approval("approval-1", run.runId(), "call-1", "power:write", "sha256:action-1",
                Approval.ApprovalStatus.PENDING, Instant.now().plusSeconds(60), "approval required", session.actor(),
                run.agentId(), "project", "P100", null, null);
        Approval second = new Approval("approval-2", run.runId(), "call-2", "power:write", "sha256:action-2",
                Approval.ApprovalStatus.PENDING, Instant.now().plusSeconds(60), "approval required", session.actor(),
                run.agentId(), "project", "P100", null, null);
        store.createApproval(first);
        store.createApproval(second);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_event_outbox ADD CONSTRAINT reject_bulk_decision CHECK (topic <> 'tool.approval.decided')");
        }

        SuperAgentException failure = catchThrowableOfType(() -> store.expireRunApprovals(run.runId(), "expired"),
                SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(store.getApproval(first.approvalId()).orElseThrow().status()).isEqualTo(Approval.ApprovalStatus.PENDING);
        assertThat(store.getApproval(second.approvalId()).orElseThrow().status()).isEqualTo(Approval.ApprovalStatus.PENDING);
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
    }

    @Test
    void outboxFailureRollsBackTerminalStateAndEvent() throws Exception {
        Session session = store.createSession(actor("tenant-a"), null);
        Run run = run(session, null, RunStatus.RUNNING);
        store.createRun(run);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_event_outbox ADD CONSTRAINT reject_completion CHECK (topic <> 'run.completed')");
        }
        SuperAgentException failure = catchThrowableOfType(() -> store.saveRunAndEvents(
                withState(run, RunStatus.SUCCEEDED, 0, null),
                List.of(new EventDraft("run.completed", "trace", Map.of("content", "done"))), null),
                SuperAgentException.class);

        assertThat(failure).isNotNull();
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM sa_event_outbox")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isZero();
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT status FROM sa_storage_health WHERE namespace = 'super_agent'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("status")).isEqualTo("OK");
        }
    }

    @Test
    void missingSessionForRunIsReported() {
        Run run = new Run("run-1", "missing-session", null, "supervisor", RunStatus.QUEUED,
                TaskRequest.builder().message("hello").actor(actor("tenant-a")).build(),
                "sha256:config", 0, CREATED_AT, CREATED_AT, null);
        SuperAgentException failure = catchThrowableOfType(() -> store.createRun(run), SuperAgentException.class);
        assertThat(failure).isNotNull();
        assertThat(failure.getCode()).isEqualTo(ErrorCode.SESSION_NOT_FOUND);
        assertThat(store.getRun(run.runId())).isEmpty();
    }

    private static Actor actor(String tenantId) {
        return new Actor(tenantId, "user-" + tenantId, Set.of("admin"), "service-" + tenantId);
    }

    private static Run run(Session session, String idempotencyKey, RunStatus status) {
        return run(session, idempotencyKey, status, Map.of("projectId", "P100"));
    }

    private static Run run(Session session, String idempotencyKey, RunStatus status, Map<String, Object> context) {
        TaskRequest request = TaskRequest.builder().entryAgent("supervisor").sessionId(session.sessionId())
                .message("hello").context(context).model("default").thinking("medium")
                .authorizationMode("controlled").idempotencyKey(idempotencyKey).actor(session.actor()).build();
        return new Run(UUID.randomUUID().toString(), session.sessionId(), null, "supervisor", status, request,
                "sha256:config", 0, CREATED_AT, CREATED_AT, null);
    }

    private static Run withState(Run run, RunStatus status, long sequence, SuperAgentException error) {
        return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), status, run.request(),
                run.configFingerprint(), sequence, run.createdAt(), UPDATED_AT, error);
    }

    private static ToolExecution toolExecution(Run run, String toolCallId) {
        return new ToolExecution(toolCallId, run.runId(), "power:write", "write", Map.of("projectId", "P100"),
                null, ToolExecution.DispatchPhase.INTENT_PERSISTED, ToolExecution.ExecutionStatus.PENDING,
                null, CREATED_AT, CREATED_AT);
    }

    private static Run runWithStatus(List<Run> runs, RunStatus status) {
        return runs.stream().filter(run -> run.status() == status).findFirst().orElseThrow();
    }
}
