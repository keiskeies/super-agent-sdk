package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

abstract class BusinessIdempotencyContractTest {
    private static final Instant NOW = Instant.parse("2026-11-25T10:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(2);
    private static final String REQUEST_HASH = "a".repeat(64);
    private static final String SCOPE_HASH = "b".repeat(64);
    private static final String BUSINESS_KEY = "c".repeat(64);

    protected SessionStore store;
    private Actor actor;
    private String sessionId;

    @BeforeEach
    void setUpBusinessIdempotency() {
        store = newStore();
        actor = new Actor("tenant-a", "alice", Set.of("super-agent:agent:worker"), null);
        sessionId = store.createSession(actor, null).sessionId();
    }

    protected abstract SessionStore newStore();

    protected SessionStore secondStore() { return store; }

    @Test
    void replaysPersistedResultAcrossRunsWithoutChangingOwner() {
        Run first = createRun("first");
        Run second = createRun("second");
        RunLease firstLease = store.acquireRunLease(first.runId(), "owner-a", TTL).orElseThrow();
        RunLease secondLease = store.acquireRunLease(second.runId(), "owner-b", TTL).orElseThrow();
        ToolIdempotency idempotency = idempotency(REQUEST_HASH);
        ToolExecution firstExecution = execution(first, "call-1");

        ToolIdempotencyReservation reserved = store.reserveToolExecution(firstExecution, idempotency, firstLease);
        assertThat(reserved.execute()).isTrue();
        ToolExecution started = withPhase(firstExecution, ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null);
        store.saveToolExecution(started, idempotency, firstLease);
        ToolExecution completed = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true,\"data\":{\"id\":\"write-1\"}}");
        store.saveToolExecution(completed, idempotency, firstLease);

        ToolIdempotencyReservation replay = store.reserveToolExecution(execution(second, "call-2"), idempotency, secondLease);
        assertThat(replay.execute()).isFalse();
        assertThat(replay.record().status()).isEqualTo(BusinessIdempotencyRecord.Status.SUCCEEDED);
        assertThat(replay.record().ownerRunId()).isEqualTo(first.runId());
        assertThat(replay.record().ownerToolCallId()).isEqualTo("call-1");
        assertThat(replay.execution().runId()).isEqualTo(second.runId());
        assertThat(replay.execution().dispatchPhase()).isEqualTo(ToolExecution.DispatchPhase.RESULT_PERSISTED);
        assertThat(replay.execution().resultJson()).contains("\"id\":\"write-1\"", "\"ok\":true");
        assertThat(store.getToolExecution(second.runId(), "call-2")).contains(replay.execution());
    }

    @Test
    void rejectsSameBusinessKeyWithDifferentArguments() {
        Run run = createRun("run");
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolIdempotency idempotency = idempotency(REQUEST_HASH);
        store.reserveToolExecution(execution(run, "call-1"), idempotency, lease);

        SuperAgentException conflict = catchThrowableOfType(() -> store.reserveToolExecution(
                execution(run, "call-2"), idempotency("d".repeat(64)), lease), SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        assertThat(store.getToolExecution(run.runId(), "call-2")).isEmpty();
    }

    @Test
    void concurrentReservationHasOneExecutorAndOneWaiter() throws Exception {
        Run first = createRun("first");
        Run second = createRun("second");
        SessionStore firstStore = store;
        SessionStore secondStore = secondStore();
        RunLease firstLease = firstStore.acquireRunLease(first.runId(), "owner-a", TTL).orElseThrow();
        RunLease secondLease = secondStore.acquireRunLease(second.runId(), "owner-b", TTL).orElseThrow();
        ToolIdempotency idempotency = idempotency(REQUEST_HASH);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<ToolIdempotencyReservation> firstReservation = executor.submit(() -> {
                start.await();
                return firstStore.reserveToolExecution(execution(first, "call-1"), idempotency, firstLease);
            });
            Future<ToolIdempotencyReservation> secondReservation = executor.submit(() -> {
                start.await();
                return secondStore.reserveToolExecution(execution(second, "call-2"), idempotency, secondLease);
            });
            start.countDown();
            List<ToolIdempotencyReservation> reservations = List.of(firstReservation.get(20, TimeUnit.SECONDS),
                    secondReservation.get(20, TimeUnit.SECONDS));
            assertThat(reservations).filteredOn(ToolIdempotencyReservation::execute).hasSize(1);
            assertThat(reservations).filteredOn(reservation -> !reservation.execute()).hasSize(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void cleanupRemovesExpiredTerminalRecordsButProtectsUnknown() {
        Run run = createRun("run");
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolIdempotency unknownIdentity = idempotency(REQUEST_HASH);
        ToolExecution execution = execution(run, "unknown-call");
        store.reserveToolExecution(execution, unknownIdentity, lease);
        store.saveToolExecution(withPhase(execution, ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.UNKNOWN, "{\"error\":\"TOOL_OUTCOME_UNKNOWN\"}"), unknownIdentity, lease);

        Run failedRun = createRun("failed");
        RunLease failedLease = store.acquireRunLease(failedRun.runId(), "owner-failed", TTL).orElseThrow();
        ToolIdempotency failedIdentity = new ToolIdempotency(unknownIdentity.tenantId(),
                "power:failed", SCOPE_HASH, "e".repeat(64), REQUEST_HASH, Duration.ofSeconds(1));
        ToolExecution failed = execution(failedRun, "failed-call");
        store.reserveToolExecution(failed, failedIdentity, failedLease);
        store.saveToolExecution(withPhase(failed, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.FAILED, "{\"ok\":false,\"error\":{\"code\":\"TOOL_EXECUTION_FAILED\"}}"),
                failedIdentity, failedLease);

        assertThat(store.deleteExpiredBusinessIdempotency(Instant.now().plusSeconds(10))).isEqualTo(1);
        assertThat(store.getBusinessIdempotency(unknownIdentity)).isPresent();
        assertThat(store.getBusinessIdempotency(failedIdentity)).isEmpty();
    }

    @Test
    void staleLeaseCannotPublishBusinessResult() {
        Run run = createRun("run");
        RunLease stale = store.acquireRunLease(run.runId(), "owner-a", Duration.ofNanos(1)).orElseThrow();
        awaitExpiry(stale);
        RunLease current = store.acquireRunLease(run.runId(), "owner-b", TTL).orElseThrow();
        ToolIdempotency idempotency = idempotency(REQUEST_HASH);
        ToolExecution execution = execution(run, "call-1");
        store.reserveToolExecution(execution, idempotency, current);

        SuperAgentException conflict = catchThrowableOfType(() -> store.saveToolExecution(
                withPhase(execution, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                        ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true}"), idempotency, stale),
                SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        assertThat(store.getBusinessIdempotency(idempotency).orElseThrow().status())
                .isEqualTo(BusinessIdempotencyRecord.Status.IN_PROGRESS);
    }

    @Test
    void dispatchCreatesPendingOutcomeAndReconciliationResolvesBusinessState() {
        Run run = createRun("run");
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolIdempotency idempotency = idempotency(REQUEST_HASH);
        ToolExecution execution = execution(run, "call-1");
        store.reserveToolExecution(execution, idempotency, lease);
        Instant deadline = Instant.now().plusSeconds(30);
        ToolExecution started = withPhase(execution, ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null);
        store.saveToolExecution(started, idempotency, lease, deadline);

        ToolOutcomeRecord pending = store.getToolOutcome(run.runId(), "call-1").orElseThrow();
        assertThat(pending.status()).isEqualTo(ToolOutcomeRecord.Status.PENDING);
        assertThat(pending.deadline()).isEqualTo(deadline);
        assertThat(pending.fencingToken()).isEqualTo(lease.fencingToken());
        assertThat(pending.sessionId()).isEqualTo(sessionId);
        assertThat(store.listPendingToolOutcomes(10)).containsExactly(pending);

        String resultJson = "{\"ok\":true,\"data\":{\"id\":\"write-1\"}}";
        ToolExecution completed = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, resultJson);
        ToolExecution reconciled = store.reconcileToolExecution(completed, pending.requestHash(), lease);
        assertThat(reconciled.status()).isEqualTo(ToolExecution.ExecutionStatus.SUCCEEDED);
        assertThat(store.getToolOutcome(run.runId(), "call-1").orElseThrow().status())
                .isEqualTo(ToolOutcomeRecord.Status.RESOLVED);
        assertThat(store.listPendingToolOutcomes(10)).isEmpty();
        assertThat(store.getBusinessIdempotency(idempotency).orElseThrow().status())
                .isEqualTo(BusinessIdempotencyRecord.Status.SUCCEEDED);
        assertThat(store.reconcileToolExecution(completed, pending.requestHash(), lease)).isEqualTo(reconciled);
    }

    @Test
    void reconciliationRejectsDifferentDuplicateResultAndChangedRequest() {
        Run run = createRun("run");
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolExecution started = withPhase(execution(run, "call-1"), ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null);
        store.saveToolExecution(started, lease, Instant.now().plusSeconds(30));
        ToolOutcomeRecord outcome = store.getToolOutcome(run.runId(), "call-1").orElseThrow();
        ToolExecution completed = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true,\"data\":1}");
        store.reconcileToolExecution(completed, outcome.requestHash(), lease);
        ToolExecution different = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true,\"data\":2}");

        SuperAgentException duplicateConflict = catchThrowableOfType(() ->
                store.reconcileToolExecution(different, outcome.requestHash(), lease), SuperAgentException.class);
        assertThat(duplicateConflict).isNotNull();
        assertThat(duplicateConflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        SuperAgentException requestConflict = catchThrowableOfType(() ->
                store.reconcileToolExecution(different, "f".repeat(64), lease), SuperAgentException.class);
        assertThat(requestConflict).isNotNull();
        assertThat(requestConflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        assertThat(store.getToolExecution(run.runId(), "call-1").orElseThrow().resultJson())
                .contains("\"data\":1");
    }

    @Test
    void failedReconciliationResolvesBusinessStateAsFailed() {
        Run run = createRun("run");
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolIdempotency idempotency = idempotency(REQUEST_HASH);
        ToolExecution execution = execution(run, "call-1");
        store.reserveToolExecution(execution, idempotency, lease);
        ToolExecution started = withPhase(execution, ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null);
        store.saveToolExecution(started, idempotency, lease, Instant.now().plusSeconds(30));
        ToolOutcomeRecord outcome = store.getToolOutcome(run.runId(), "call-1").orElseThrow();
        ToolExecution failed = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.FAILED, "{\"ok\":false,\"error\":{\"code\":\"TOOL_EXECUTION_FAILED\"}}");

        store.reconcileToolExecution(failed, outcome.requestHash(), lease);

        assertThat(store.getBusinessIdempotency(idempotency).orElseThrow().status())
                .isEqualTo(BusinessIdempotencyRecord.Status.FAILED);
        assertThat(store.getToolOutcome(run.runId(), "call-1").orElseThrow().status())
                .isEqualTo(ToolOutcomeRecord.Status.RESOLVED);
    }

    @Test
    void staleLeaseCannotReconcileToolOutcome() {
        Run run = createRun("run");
        RunLease stale = store.acquireRunLease(run.runId(), "owner-a", TTL).orElseThrow();
        ToolExecution started = withPhase(execution(run, "call-1"), ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null);
        store.saveToolExecution(started, stale, Instant.now().plusSeconds(30));
        ToolOutcomeRecord outcome = store.getToolOutcome(run.runId(), "call-1").orElseThrow();
        store.releaseRunLease(stale);
        store.acquireRunLease(run.runId(), "owner-b", TTL).orElseThrow();
        ToolExecution completed = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true}");

        SuperAgentException conflict = catchThrowableOfType(() ->
                store.reconcileToolExecution(completed, outcome.requestHash(), stale), SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        assertThat(store.getToolOutcome(run.runId(), "call-1").orElseThrow().status())
                .isEqualTo(ToolOutcomeRecord.Status.PENDING);
    }

    @Test
    void unknownOutcomeRemainsPendingAndResolvedDispatchCannotBeRestarted() {
        Run run = createRun("run");
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolExecution started = withPhase(execution(run, "call-1"), ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null);
        store.saveToolExecution(started, lease, Instant.now().plusSeconds(30));
        ToolExecution unknown = withPhase(started, ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.UNKNOWN, "{\"error\":\"TOOL_OUTCOME_UNKNOWN\"}");
        store.saveToolExecution(unknown, lease);
        ToolOutcomeRecord outcome = store.getToolOutcome(run.runId(), "call-1").orElseThrow();
        assertThat(outcome.status()).isEqualTo(ToolOutcomeRecord.Status.PENDING);
        assertThat(store.listPendingToolOutcomes(10)).containsExactly(outcome);

        store.reconcileToolExecution(withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true}"), outcome.requestHash(), lease);
        SuperAgentException conflict = catchThrowableOfType(() -> store.saveToolExecution(started, lease),
                SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
        ToolExecution changedResult = withPhase(started, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true,\"data\":2}");
        SuperAgentException resultConflict = catchThrowableOfType(() -> store.saveToolExecution(changedResult, lease),
                SuperAgentException.class);
        assertThat(resultConflict).isNotNull();
        assertThat(resultConflict.getCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
    }

    private Run createRun(String suffix) {
        Run run = new Run(UUID.randomUUID().toString(), sessionId, null, "worker", RunStatus.RUNNING,
                TaskRequest.builder().entryAgent("worker").sessionId(sessionId).message("write")
                        .actor(actor).build(), "sha256:config", 0, NOW, NOW, null);
        store.createRun(run);
        return run;
    }

    private static ToolIdempotency idempotency(String requestHash) {
        return new ToolIdempotency("tenant-a", "power:write", SCOPE_HASH, BUSINESS_KEY,
                requestHash, Duration.ofHours(24));
    }

    private static ToolExecution execution(Run run, String toolCallId) {
        return new ToolExecution(toolCallId, run.runId(), "power:write", "power:write",
                Map.of("project-id", "P100"), "power:write:sha256:" + BUSINESS_KEY,
                ToolExecution.DispatchPhase.INTENT_PERSISTED, ToolExecution.ExecutionStatus.PENDING,
                null, NOW, NOW);
    }

    private static ToolExecution withPhase(ToolExecution execution, ToolExecution.DispatchPhase phase,
                                           ToolExecution.ExecutionStatus status, String resultJson) {
        return new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(), execution.name(),
                execution.arguments(), execution.idempotencyKey(), phase, status, resultJson,
                execution.createdAt(), Instant.now());
    }

    private static void awaitExpiry(RunLease lease) {
        while (Instant.now().isBefore(lease.expiresAt())) Thread.yield();
    }
}
