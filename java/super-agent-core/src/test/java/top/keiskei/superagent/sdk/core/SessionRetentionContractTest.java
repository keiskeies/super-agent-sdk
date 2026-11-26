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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

abstract class SessionRetentionContractTest {
    private static final Actor ACTOR = new Actor("tenant-retention", "user", Set.of("admin"), "service");
    private static final Instant OLD = Instant.parse("2026-11-01T00:00:00Z");
    private static final SessionRetention.Policy POLICY = new SessionRetention.Policy(
            Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofNanos(1),
            Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofNanos(1));
    private static final SessionRetention.Policy ARCHIVE_POLICY = new SessionRetention.Policy(
            Duration.ofNanos(1), Duration.ofDays(1), Duration.ofNanos(1), Duration.ofNanos(1),
            Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofNanos(1));
    private static final SessionRetention.Policy PURGE_POLICY = new SessionRetention.Policy(
            Duration.ofDays(1), Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofNanos(1),
            Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofNanos(1));

    protected SessionStore store;

    @BeforeEach
    void setUpStore() throws Exception {
        store = newStore();
    }

    protected abstract SessionStore newStore() throws Exception;

    protected SessionStore secondStore() throws Exception {
        return store;
    }

    @Test
    void validatesCapabilityAndBatchBounds() {
        assertThat(store.supportsRetention()).isTrue();
        assertThatIllegalArgumentException().isThrownBy(() -> store.runRetention(POLICY, retentionNow(), 0));
        assertThatIllegalArgumentException().isThrownBy(() -> store.runRetention(POLICY, retentionNow(),
                SessionRetention.MAX_BATCH_SIZE + 1));
        assertThatIllegalArgumentException().isThrownBy(() -> store.runRetention(null, Instant.now(), 1));
        assertThatIllegalArgumentException().isThrownBy(() -> store.runRetention(POLICY, null, 1));
    }

    @Test
    void archivalIsNonDestructiveAndBlocksOnlyNewRuns() {
        Session session = session();
        Run run = run(session, null, RunStatus.RUNNING, "retained-run");
        store.createRun(run);
        RunCheckpoint savedCheckpoint = checkpoint(run);
        store.saveCheckpoint(savedCheckpoint);
        Approval approval = approval(run, "approval-1", Approval.ApprovalStatus.PENDING);
        store.createApproval(approval);
        store.updateApproval(withStatus(approval, Approval.ApprovalStatus.REJECTED));
        ToolExecution tool = tool(run, "call-1", ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.FAILED);
        store.saveToolExecution(tool);
        terminalizeRun(run);
        AgentEvent event = store.appendEvent(run.runId(), "audit.event", "trace", Map.of("audit", true));

        SessionRetention.Result result = store.runRetention(POLICY, retentionNow(), 10);
        assertThat(result.sessionsArchived()).isEqualTo(1);
        assertThat(result.sessionsPurged()).isZero();
        Session archived = store.getSession(session.sessionId()).orElseThrow();
        assertThat(archived.isArchived()).isTrue();
        assertThat(archived.archivedAt()).isNotNull();
        assertThat(archived.createdAt()).isEqualTo(session.createdAt());
        assertThat(store.listSessions(ACTOR)).doesNotContain(archived);
        assertThat(store.getRun(run.runId())).contains(store.listRuns(session.sessionId()).get(0));
        assertThat(store.eventsAfter(run.runId(), 0)).containsExactly(event);
        assertThat(store.listApprovals(run.runId())).hasSize(1);
        assertThat(store.getToolExecution(run.runId(), tool.toolCallId())).contains(tool);
        assertThat(store.getCheckpoint(run.runId())).contains(savedCheckpoint);

        Run retry = run(session, null, RunStatus.QUEUED, "retained-run");
        assertThat(store.createRun(retry).runId()).isEqualTo(run.runId());
        Run fresh = run(session, null, RunStatus.QUEUED, "new-run");
        SuperAgentException conflict = catchThrowableOfType(() -> store.createRun(fresh), SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
    }

    @Test
    void everyNonterminalRunStateProtectsItsSession() {
        for (RunStatus status : List.of(RunStatus.QUEUED, RunStatus.RUNNING, RunStatus.DISPATCHING,
                RunStatus.WAITING_APPROVAL, RunStatus.OUTCOME_UNKNOWN, RunStatus.CANCEL_REQUESTED)) {
            Session session = session();
            store.createRun(run(session, null, status, "run-" + status));
            assertThat(store.runRetention(POLICY, retentionNow(), 100).sessionsArchived())
                    .as("status %s", status).isZero();
            assertThat(store.getSession(session.sessionId()).orElseThrow().isArchived()).isFalse();
        }
    }

    @Test
    void pendingAndUnconsumedApprovedApprovalsProtectTerminalRuns() {
        for (Approval.ApprovalStatus status : List.of(Approval.ApprovalStatus.PENDING,
                Approval.ApprovalStatus.APPROVED)) {
            Session session = session();
            Run run = run(session, null, RunStatus.WAITING_APPROVAL, "run-" + status);
            store.createRun(run);
            Approval approval = approval(run, "call-" + status, status);
            store.createApproval(approval);
            terminalizeRun(run);
            assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isZero();

            store.updateApproval(withStatus(approval, Approval.ApprovalStatus.CONSUMED));
            assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isEqualTo(1);
        }
    }

    @Test
    void unfinishedAndUnknownToolDispatchesProtectTerminalRuns() {
        List<ToolExecution> protectedTools = List.of(
                toolPhaseStatus(ToolExecution.DispatchPhase.INTENT_PERSISTED,
                        ToolExecution.ExecutionStatus.SUCCEEDED),
                toolPhaseStatus(ToolExecution.DispatchPhase.DISPATCH_STARTED,
                        ToolExecution.ExecutionStatus.FAILED),
                toolPhaseStatus(ToolExecution.DispatchPhase.RESULT_PERSISTED,
                        ToolExecution.ExecutionStatus.UNKNOWN),
                toolPhaseStatus(ToolExecution.DispatchPhase.RESULT_PERSISTED,
                        ToolExecution.ExecutionStatus.RUNNING));
        for (ToolExecution execution : protectedTools) {
            Session session = session();
            Run run = run(session, null, RunStatus.RUNNING, "run-" + UUID.randomUUID());
            store.createRun(run);
            store.saveToolExecution(withRun(execution, run));
            terminalizeRun(run);
            assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived())
                    .as("tool phase %s status %s", execution.dispatchPhase(), execution.status()).isZero();
        }
    }

    @Test
    void pendingOutcomeProtectsRunAndResolvedOutcomeCleanupKeepsExecutionAudit() {
        Session session = session();
        Run run = run(session, null, RunStatus.RUNNING, "outcome-run");
        store.createRun(run);
        ToolExecution pending = tool(run, "call-1", ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING);
        store.saveToolExecution(pending, null, Instant.now().plusSeconds(30));
        terminalizeRun(run);
        assertThat(store.getToolOutcome(run.runId(), pending.toolCallId()).orElseThrow().status())
                .isEqualTo(ToolOutcomeRecord.Status.PENDING);
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isZero();

        ToolExecution completed = tool(run, pending.toolCallId(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED);
        store.saveToolExecution(completed);
        SessionRetention.Result result = store.runRetention(POLICY, retentionNow(), 10);
        assertThat(result.sessionsArchived()).isEqualTo(1);
        assertThat(result.resolvedToolOutcomesDeleted()).isEqualTo(1);
        assertThat(store.getToolOutcome(run.runId(), pending.toolCallId())).isEmpty();
        assertThat(store.getToolExecution(run.runId(), pending.toolCallId())).contains(completed);
    }

    @Test
    void activeRunLeaseAndResourceWriteProtectTerminalRuns() {
        Session leasedSession = session();
        Run leased = run(leasedSession, null, RunStatus.RUNNING, "leased-run");
        store.createRun(leased);
        RunLease lease = store.acquireRunLease(leased.runId(), "owner", Duration.ofMinutes(2)).orElseThrow();
        terminalizeRun(leased);
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isZero();
        store.releaseRunLease(lease);
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isEqualTo(1);

        Session resourceSession = session();
        Run resourceRun = run(resourceSession, null, RunStatus.SUCCEEDED, "resource-run");
        store.createRun(resourceRun);
        ResourceWriteLock resource = store.tryAcquireResourceWrite(ACTOR.tenantId(), "project", "P100",
                "owner", Duration.ofMinutes(2)).orElseThrow();
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isZero();
        assertThat(store.releaseResourceWrite(resource)).isTrue();
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isEqualTo(1);
    }

    @Test
    void parentChildWorkProtectsTheWholeRelationshipGraph() {
        Session parentSession = session();
        Run parent = run(parentSession, null, RunStatus.SUCCEEDED, "parent");
        store.createRun(parent);
        Session childSession = session();
        Run child = run(childSession, parent.runId(), RunStatus.RUNNING, "child");
        store.createRun(child);
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isZero();

        terminalizeRun(child);
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isEqualTo(2);
        SessionRetention.Result result = store.runRetention(PURGE_POLICY, purgeNow(), 10);
        assertThat(result.sessionsPurged()).isEqualTo(2);
        assertThat(store.getSession(parentSession.sessionId())).isEmpty();
        assertThat(store.getSession(childSession.sessionId())).isEmpty();
    }

    @Test
    void purgeNeverBreaksAnUnarchivedRelationshipOrExceedsTheBatch() {
        Session parentSession = session();
        Run parent = run(parentSession, null, RunStatus.SUCCEEDED, "parent-batch");
        store.createRun(parent);
        Session childSession = session();
        Run child = run(childSession, parent.runId(), RunStatus.SUCCEEDED, "child-batch");
        store.createRun(child);

        assertThat(store.runRetention(POLICY, retentionNow(), 1).sessionsArchived()).isEqualTo(1);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 2).sessionsPurged()).isZero();
        assertThat(store.getSession(parentSession.sessionId())).isPresent();
        assertThat(store.getSession(childSession.sessionId())).isPresent();

        assertThat(store.runRetention(POLICY, retentionNow(), 1).sessionsArchived()).isEqualTo(1);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 1).sessionsPurged()).isZero();
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 2).sessionsPurged()).isEqualTo(2);
    }

    @Test
    void archiveAndPurgeBatchesAreBoundedAndPurgeRemovesAllDependentHistory() {
        for (int index = 0; index < 7; index++) session();
        assertThat(store.runRetention(ARCHIVE_POLICY, retentionNow(), 2).sessionsArchived()).isEqualTo(2);
        assertThat(store.runRetention(ARCHIVE_POLICY, retentionNow(), 2).sessionsArchived()).isEqualTo(2);
        assertThat(store.runRetention(ARCHIVE_POLICY, retentionNow(), 2).sessionsArchived()).isEqualTo(2);
        assertThat(store.runRetention(ARCHIVE_POLICY, retentionNow(), 2).sessionsArchived()).isEqualTo(1);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 2).sessionsPurged()).isEqualTo(2);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 2).sessionsPurged()).isEqualTo(2);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 2).sessionsPurged()).isEqualTo(2);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 2).sessionsPurged()).isEqualTo(1);
        assertThat(store.listSessions(ACTOR)).isEmpty();

        Session historySession = session();
        Run historyRun = run(historySession, null, RunStatus.RUNNING, "history");
        store.createRun(historyRun);
        Approval approval = approval(historyRun, "approval", Approval.ApprovalStatus.PENDING);
        store.createApproval(approval);
        store.updateApproval(withStatus(approval, Approval.ApprovalStatus.REJECTED));
        ToolExecution tool = tool(historyRun, "call", ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED);
        store.saveToolExecution(tool);
        store.saveCheckpoint(checkpoint(historyRun));
        store.appendEvent(historyRun.runId(), "audit.event", "trace", Map.of());
        terminalizeRun(historyRun);
        assertThat(store.runRetention(POLICY, retentionNow(), 10).sessionsArchived()).isEqualTo(1);
        assertThat(store.runRetention(PURGE_POLICY, purgeNow(), 10).sessionsPurged()).isEqualTo(1);
        assertThat(store.getSession(historySession.sessionId())).isEmpty();
        assertThat(store.getRun(historyRun.runId())).isEmpty();
        assertThat(store.eventsAfter(historyRun.runId(), 0)).isEmpty();
        assertThat(store.getApproval(approval.approvalId())).isEmpty();
        assertThat(store.getToolExecution(historyRun.runId(), tool.toolCallId())).isEmpty();
        assertThat(store.getCheckpoint(historyRun.runId())).isEmpty();
    }

    @Test
    void concurrentInstancesCannotArchiveOrPurgeTheSameBatchTwice() throws Exception {
        for (int index = 0; index < 12; index++) session();
        SessionStore first = store;
        SessionStore second = secondStore();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<SessionRetention.Result>> archive = List.of(
                    executor.submit(() -> { start.await(); return first.runRetention(ARCHIVE_POLICY, retentionNow(), 100); }),
                    executor.submit(() -> { start.await(); return second.runRetention(ARCHIVE_POLICY, retentionNow(), 100); }));
            start.countDown();
            List<SessionRetention.Result> archived = new ArrayList<>();
            for (Future<SessionRetention.Result> future : archive) archived.add(future.get(20, TimeUnit.SECONDS));
            assertThat(archived).extracting(SessionRetention.Result::sessionsArchived)
                    .containsExactlyInAnyOrder(12, 0);

            Instant purgeTime = purgeNow();
            List<Future<SessionRetention.Result>> purge = List.of(
                    executor.submit(() -> first.runRetention(PURGE_POLICY, purgeTime, 100)),
                    executor.submit(() -> second.runRetention(PURGE_POLICY, purgeTime, 100)));
            List<SessionRetention.Result> purged = new ArrayList<>();
            for (Future<SessionRetention.Result> future : purge) purged.add(future.get(20, TimeUnit.SECONDS));
            assertThat(purged).extracting(SessionRetention.Result::sessionsPurged)
                    .containsExactlyInAnyOrder(12, 0);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    protected static Instant retentionNow() {
        return Instant.now().plusSeconds(2);
    }

    private static Instant purgeNow() {
        return retentionNow().plusSeconds(1);
    }

    private Session session() {
        return store.createSession(ACTOR, UUID.randomUUID().toString());
    }

    private static Run run(Session session, String parentRunId, RunStatus status, String idempotencyKey) {
        return new Run(UUID.randomUUID().toString(), session.sessionId(), parentRunId, "supervisor", status,
                TaskRequest.builder().sessionId(session.sessionId()).message("retention")
                        .idempotencyKey(idempotencyKey).actor(ACTOR).build(),
                "sha256:config", 0, OLD, OLD, null);
    }

    private void terminalizeRun(Run run) {
        Run current = store.getRun(run.runId()).orElseThrow();
        Run terminal = new Run(current.runId(), current.sessionId(), current.parentRunId(), current.agentId(),
                RunStatus.SUCCEEDED, current.request(), current.configFingerprint(), current.sequence(),
                current.createdAt(), OLD, null);
        store.updateRun(terminal);
    }

    private static Approval approval(Run run, String callId, Approval.ApprovalStatus status) {
        return new Approval("approval-" + callId, run.runId(), callId, "power:write", "sha256:action",
                status, Instant.now().plusSeconds(60), "approval", ACTOR, run.agentId(), "project", "P100", null, null);
    }

    private static Approval withStatus(Approval approval, Approval.ApprovalStatus status) {
        return new Approval(approval.approvalId(), approval.runId(), approval.toolCallId(), approval.toolName(),
                approval.actionHash(), status, approval.expiresAt(), approval.reason(), approval.requestedBy(),
                approval.agentId(), approval.resourceType(), approval.resourceId(), approval.decidedBy(),
                approval.decisionReason());
    }

    private static ToolExecution tool(Run run, String callId, ToolExecution.DispatchPhase phase,
                                      ToolExecution.ExecutionStatus status) {
        return new ToolExecution(callId, run.runId(), "power:write", "write", Map.of("project", "P100"), null,
                phase, status, "{\"ok\":true}", OLD, OLD);
    }

    private static ToolExecution toolPhaseStatus(ToolExecution.DispatchPhase phase,
                                                 ToolExecution.ExecutionStatus status) {
        return new ToolExecution("call", "run", "power:write", "write", Map.of(), null,
                phase, status, "{\"ok\":true}", OLD, OLD);
    }

    private static ToolExecution withRun(ToolExecution tool, Run run) {
        return new ToolExecution(tool.toolCallId(), run.runId(), tool.capabilityId(), tool.name(), tool.arguments(),
                tool.idempotencyKey(), tool.dispatchPhase(), tool.status(), tool.resultJson(),
                tool.createdAt(), tool.updatedAt());
    }

    private static RunCheckpoint checkpoint(Run run) {
        return new RunCheckpoint(run.runId(), "sha256:config", run.agentId(), 0, 0, List.of(), List.of(),
                0, Map.of(), Instant.now().plusSeconds(60));
    }
}
