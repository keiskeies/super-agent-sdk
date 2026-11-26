package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

abstract class RunLeaseContractTest {
    private static final Instant CREATED_AT = Instant.parse("2026-11-24T10:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(2);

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
    void supportsLeasesAndSafelyRejectsInvalidAcquisitionInputs() {
        Run run = createRun(RunStatus.RUNNING);
        assertThat(store.supportsRunLeases()).isTrue();
        assertThat(store.acquireRunLease(null, "owner", TTL)).isEmpty();
        assertThat(store.acquireRunLease(" ", "owner", TTL)).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), null, TTL)).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), " ", TTL)).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), "x".repeat(256), TTL)).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), "owner", null)).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), "owner", Duration.ZERO)).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), "owner", Duration.ofSeconds(-1))).isEmpty();
        assertThat(store.acquireRunLease(run.runId(), "owner", Duration.ofSeconds(Long.MAX_VALUE))).isEmpty();
        assertThat(store.acquireRunLease("missing-run", "owner", TTL)).isEmpty();

        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        assertThat(lease.runId()).isEqualTo(run.runId());
        assertThat(lease.ownerId()).isEqualTo("owner");
        assertThat(lease.fencingToken()).isEqualTo(1);
        assertThat(lease.expiresAt()).isAfter(Instant.now());
    }

    @Test
    void concurrentAcquisitionHasExactlyOneWinner() throws Exception {
        Run run = createRun(RunStatus.RUNNING);
        int owners = 6;
        ExecutorService executor = Executors.newFixedThreadPool(owners);
        CountDownLatch ready = new CountDownLatch(owners);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<SessionStore> instances = new ArrayList<>();
            instances.add(store);
            for (int index = 1; index < owners; index++) {
                instances.add(secondStore());
            }
            List<Future<Optional<RunLease>>> futures = new ArrayList<>();
            for (int index = 0; index < owners; index++) {
                SessionStore instance = instances.get(index);
                String owner = "owner-" + index;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return instance.acquireRunLease(run.runId(), owner, TTL);
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<RunLease> winners = new ArrayList<>();
            for (Future<Optional<RunLease>> future : futures) {
                future.get(20, TimeUnit.SECONDS).ifPresent(winners::add);
            }
            assertThat(winners).hasSize(1);
            assertThat(winners.get(0).fencingToken()).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void expiredTakeoverAdvancesFencingAndStaleOwnerCannotMutateAnything() {
        Run run = createRun(RunStatus.RUNNING);
        ToolExecution pending = toolExecution(run, "call-1");
        RunCheckpoint checkpoint = checkpoint(run);
        store.saveToolExecution(pending);
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.DISPATCHING);
        store.saveCheckpoint(checkpoint);

        RunLease first = store.acquireRunLease(run.runId(), "owner-a", Duration.ofNanos(1)).orElseThrow();
        awaitExpiry(first);
        RunLease second = store.acquireRunLease(run.runId(), "owner-b", TTL).orElseThrow();
        assertThat(second.fencingToken()).isEqualTo(first.fencingToken() + 1);

        Run current = store.getRun(run.runId()).orElseThrow();
        assertConflict(() -> store.updateRun(withState(current, RunStatus.DISPATCHING), first));
        assertConflict(() -> store.appendEvent(run.runId(), "stale.event", "trace", Map.of(), first));
        assertConflict(() -> store.saveToolExecution(completed(pending), first));
        assertConflict(() -> store.saveCheckpoint(advanced(checkpoint), first));
        assertConflict(() -> store.deleteCheckpoint(run.runId(), first));

        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.DISPATCHING);
        assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
        assertThat(store.getToolExecution(run.runId(), "call-1")).contains(pending);
        assertThat(store.getCheckpoint(run.runId())).contains(checkpoint);

        assertThat(store.appendEvent(run.runId(), "owner.event", "trace", Map.of(), second).sequence()).isEqualTo(1);
    }

    @Test
    void renewalInvalidatesOldTokenAndExpiredRenewalBlocksWrites() {
        Run run = createRun(RunStatus.RUNNING);
        RunLease first = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        RunLease renewed = store.renewRunLease(first, TTL).orElseThrow();
        assertThat(renewed.fencingToken()).isEqualTo(first.fencingToken() + 1);
        assertThat(renewed.expiresAt()).isAfterOrEqualTo(first.expiresAt());
        assertThat(store.renewRunLease(first, TTL)).isEmpty();

        Run current = store.getRun(run.runId()).orElseThrow();
        assertConflict(() -> store.updateRun(withState(current, RunStatus.DISPATCHING), first));
        assertConflict(() -> store.appendEvent(run.runId(), "stale.event", null, Map.of(), first));
        assertConflict(() -> store.saveToolExecution(toolExecution(run, "stale-call"), first));
        assertConflict(() -> store.saveCheckpoint(checkpoint(run), first));
        assertConflict(() -> store.deleteCheckpoint(run.runId(), first));
        assertThat(store.appendEvent(run.runId(), "renewed.event", null, Map.of(), renewed).sequence()).isEqualTo(1);

        Run expiredRun = createRun(RunStatus.RUNNING);
        RunLease expired = store.acquireRunLease(expiredRun.runId(), "owner", Duration.ofNanos(1)).orElseThrow();
        awaitExpiry(expired);
        assertThat(store.renewRunLease(expired, TTL)).isEmpty();
        assertConflict(() -> store.appendEvent(expiredRun.runId(), "expired.event", null, Map.of(), expired));
    }

    @Test
    void releaseIsFencedIdempotentAndNeverReusesTokens() {
        Run run = createRun(RunStatus.RUNNING);
        RunLease first = store.acquireRunLease(run.runId(), "owner-a", Duration.ofNanos(1)).orElseThrow();
        awaitExpiry(first);
        RunLease second = store.acquireRunLease(run.runId(), "owner-b", TTL).orElseThrow();
        assertThat(second.fencingToken()).isEqualTo(first.fencingToken() + 1);

        store.releaseRunLease(first);
        store.releaseRunLease(first);
        assertThat(store.appendEvent(run.runId(), "still.owned", null, Map.of(), second).sequence()).isEqualTo(1);

        store.releaseRunLease(second);
        store.releaseRunLease(second);
        RunLease third = store.acquireRunLease(run.runId(), "owner-c", TTL).orElseThrow();
        assertThat(third.fencingToken()).isEqualTo(second.fencingToken() + 1);
    }

    @Test
    void terminalRunsAllowOwnerFinalizationButRejectBusinessMutations() {
        for (RunStatus status : List.of(RunStatus.SUCCEEDED, RunStatus.FAILED,
                RunStatus.CANCELLED, RunStatus.TIMED_OUT)) {
            Run terminal = createRun(status);
            assertThat(store.acquireRunLease(terminal.runId(), "owner", TTL)).isEmpty();
        }

        Run run = createRun(RunStatus.RUNNING);
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        Run current = store.getRun(run.runId()).orElseThrow();
        store.updateRun(withState(current, RunStatus.SUCCEEDED));
        Run terminal = store.getRun(run.runId()).orElseThrow();
        assertThat(store.acquireRunLease(run.runId(), "other", TTL)).isEmpty();
        assertThat(store.renewRunLease(lease, TTL)).isEmpty();
        RunLease stale = new RunLease(run.runId(), "other", lease.fencingToken() + 1, lease.expiresAt());
        assertConflict(() -> store.appendEvent(run.runId(), "terminal.event", null, Map.of(), stale));
        assertConflict(() -> store.updateRun(withState(terminal, RunStatus.RUNNING), lease));
        assertConflict(() -> store.saveToolExecution(toolExecution(run, "call-1"), lease));
        assertConflict(() -> store.saveCheckpoint(checkpoint(run), lease));
        assertThat(store.appendEvent(run.runId(), "terminal.event", null, Map.of(), lease).type()).isEqualTo("terminal.event");
        store.saveCheckpoint(checkpoint(run));
        store.deleteCheckpoint(run.runId(), lease);
        assertThat(store.getCheckpoint(run.runId())).isEmpty();
    }

    @Test
    void cancellationIsAtomicIdempotentAndRedactsReason() throws Exception {
        Run run = createRun(RunStatus.RUNNING);
        SessionStore first = store;
        SessionStore second = secondStore();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Run>> futures = List.of(
                    executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return first.requestRunCancellation(run.runId(), "authorization=secret-one");
                    }),
                    executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return second.requestRunCancellation(run.runId(), "password=secret-two");
                    }));
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Run> future : futures) {
                assertThat(future.get(20, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        Run cancelled = store.getRun(run.runId()).orElseThrow();
        assertThat(cancelled.status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
        assertThat(cancelled.sequence()).isEqualTo(1);
        List<AgentEvent> events = store.eventsAfter(run.runId(), 0);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).type()).isEqualTo("run.cancel_requested");
        assertThat(events.get(0).payload().get("reason").toString())
                .contains("[REDACTED]").doesNotContain("secret-one", "secret-two");
        assertThat(store.requestRunCancellation(run.runId(), "again")).isEqualTo(cancelled);
        assertThat(store.eventsAfter(run.runId(), 0)).containsExactlyElementsOf(events);

        for (RunStatus status : List.of(RunStatus.OUTCOME_UNKNOWN, RunStatus.CANCEL_REQUESTED,
                RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT)) {
            Run noOp = createRun(status);
            assertThat(store.requestRunCancellation(noOp.runId(), "ignored")).isEqualTo(noOp);
            assertThat(store.eventsAfter(noOp.runId(), 0)).isEmpty();
        }
    }

    @Test
    void cancellationAtomicallyExpiresPendingApprovalsAndBlocksDispatch() {
        Run run = createRun(RunStatus.WAITING_APPROVAL);
        Approval pending = approval(run, "pending-call", Approval.ApprovalStatus.PENDING);
        Approval approved = approval(run, "approved-call", Approval.ApprovalStatus.APPROVED);
        store.createApproval(pending);
        store.createApproval(approved);

        Run cancelled = store.requestRunCancellation(run.runId(), "client cancelled");

        assertThat(cancelled.status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
        assertThat(cancelled.sequence()).isEqualTo(2);
        assertThat(store.getApproval(pending.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.EXPIRED);
        assertThat(store.getApproval(approved.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.APPROVED);
        assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::type)
                .containsExactly("run.cancel_requested", "tool.approval.decided");
        assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::sequence).containsExactly(1L, 2L);
        assertConflict(() -> store.consumeApproval(approved.approvalId(), approved.actionHash()));
        assertConflict(() -> store.createApproval(approval(run, "late-call", Approval.ApprovalStatus.PENDING)));
    }

    @Test
    void dispatchAdmissionIsAtomicAndCancellationCannotRegress() {
        Run run = createRun(RunStatus.RUNNING);
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolExecution intent = toolExecution(run, "dispatch-call");
        store.saveToolExecution(intent, lease);
        ToolExecution started = dispatchStarted(intent);

        store.saveToolExecution(started, lease, Instant.now().plusSeconds(30));

        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.DISPATCHING);
        assertThat(store.getToolOutcome(run.runId(), intent.toolCallId())).isPresent();
        store.requestRunCancellation(run.runId(), "cancel after admission");
        Run cancelled = store.getRun(run.runId()).orElseThrow();
        assertThat(cancelled.status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
        assertConflict(() -> store.updateRun(withState(cancelled, RunStatus.RUNNING), lease));
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
    }

    @Test
    void cancellationRejectsNewDispatchBeforeItIsPersisted() {
        Run run = createRun(RunStatus.RUNNING);
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        ToolExecution intent = toolExecution(run, "cancelled-call");
        store.saveToolExecution(intent, lease);
        store.requestRunCancellation(run.runId(), "cancel before admission");

        assertConflict(() -> store.saveToolExecution(dispatchStarted(intent), lease, Instant.now().plusSeconds(30)));

        assertThat(store.getToolExecution(run.runId(), intent.toolCallId())).contains(intent);
        assertThat(store.getToolOutcome(run.runId(), intent.toolCallId())).isEmpty();
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCEL_REQUESTED);
    }

    @Test
    void staleOwnerCannotExpireSuccessorsApprovals() {
        Run run = createRun(RunStatus.WAITING_APPROVAL);
        Approval pending = approval(run, "owned-call", Approval.ApprovalStatus.PENDING);
        store.createApproval(pending);
        RunLease first = store.acquireRunLease(run.runId(), "owner-a", Duration.ofNanos(1)).orElseThrow();
        awaitExpiry(first);
        RunLease second = store.acquireRunLease(run.runId(), "owner-b", TTL).orElseThrow();

        assertConflict(() -> store.expireRunApprovals(run.runId(), "stale cancellation",
                new AuditRedactor(null), first));

        assertThat(store.getApproval(pending.approvalId())).contains(pending);
        assertThat(store.expireRunApprovals(run.runId(), "owner cancellation",
                new AuditRedactor(null), second)).hasSize(1);
        assertThat(store.getApproval(pending.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.EXPIRED);
    }

    @Test
    void cancellationOfRunningRunWithPendingApprovalIsDurable() {
        Run run = createRun(RunStatus.RUNNING);
        Approval pending = approval(run, "running-call", Approval.ApprovalStatus.PENDING);
        store.createApproval(pending);

        assertThat(store.requestRunCancellation(run.runId(), "cancel running").status())
                .isEqualTo(RunStatus.CANCEL_REQUESTED);
        assertThat(store.getApproval(pending.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.EXPIRED);
    }

    @Test
    void approvalDecisionEventAndRunResumeCommitTogether() {
        Run run = createRun(RunStatus.WAITING_APPROVAL);
        Approval pending = approval(run, "call-1", Approval.ApprovalStatus.PENDING);
        store.createApproval(pending);
        Actor approver = new Actor(run.request().actor().tenantId(), "approver", Set.of("super-agent:admin"), null);
        Approval approved = new Approval(pending.approvalId(), pending.runId(), pending.toolCallId(), pending.toolName(),
                pending.actionHash(), Approval.ApprovalStatus.APPROVED, pending.expiresAt(), pending.reason(),
                pending.requestedBy(), pending.agentId(), pending.resourceType(), pending.resourceId(), approver,
                "password=secret-value");

        Approval decided = store.compareAndUpdateApprovalWithEvent(pending.approvalId(), Approval.ApprovalStatus.PENDING,
                approved, ApprovalManager.decisionDraft(approved));

        assertThat(decided.status()).isEqualTo(Approval.ApprovalStatus.APPROVED);
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(run.runId(), 0)).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("tool.approval.decided");
            assertThat(event.payload().get("reason").toString()).contains("[REDACTED]").doesNotContain("secret-value");
        });
        assertThat(store.consumeApproval(approved.approvalId(), approved.actionHash()).status())
                .isEqualTo(Approval.ApprovalStatus.CONSUMED);
        assertConflict(() -> store.compareAndUpdateApprovalWithEvent(pending.approvalId(), Approval.ApprovalStatus.PENDING,
                approved, ApprovalManager.decisionDraft(approved)));
        assertThat(store.eventsAfter(run.runId(), 0)).hasSize(1);
    }

    @Test
    void bulkApprovalExpiryIsAtomicRedactedAndIdempotent() {
        Run parent = createRun(RunStatus.RUNNING);
        Run child = childRun(parent, RunStatus.WAITING_APPROVAL);
        store.createRun(child);
        Approval first = approval(child, "call-1", Approval.ApprovalStatus.PENDING);
        Approval second = approval(child, "call-2", Approval.ApprovalStatus.PENDING);
        store.createApproval(first);
        store.createApproval(second);

        List<Approval> expired = store.expireRunApprovals(child.runId(), "password=secret-value");

        assertThat(expired).extracting(Approval::approvalId).containsExactlyInAnyOrder(first.approvalId(), second.approvalId());
        assertThat(store.getRun(child.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isEqualTo(2);
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isEqualTo(2);
        assertThat(store.eventsAfter(child.runId(), 0)).allSatisfy(event ->
                assertThat(event.payload().get("reason").toString()).contains("[REDACTED]").doesNotContain("secret-value"));
        assertThat(store.expireRunApprovals(child.runId(), "again")).isEmpty();
        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isEqualTo(2);
    }

    @Test
    void configuredDenyKeysRedactApprovalAndCancellationEvents() {
        SdkConfig.DataPolicyConfig dataPolicy = new SdkConfig.DataPolicyConfig();
        dataPolicy.setDeny(List.of("customerSecret", "reason"));
        AuditRedactor redactor = new AuditRedactor(dataPolicy);
        Run parent = createRun(RunStatus.RUNNING);
        Run child = childRun(parent, RunStatus.WAITING_APPROVAL);
        store.createRun(child);
        Approval pending = approval(child, "call-1", Approval.ApprovalStatus.PENDING);
        EventDraft request = ApprovalManager.requestDraft(pending,
                Map.of("projectId", "P100", "customerSecret", "private-value"), Map.of(), redactor);

        store.createApprovalWithEvent(pending, request);
        store.expireRunApprovals(child.runId(), "private-value", redactor);
        store.requestRunCancellation(child.runId(), "password=private-value", redactor);

        for (String runId : List.of(child.runId(), parent.runId())) {
            List<AgentEvent> events = store.eventsAfter(runId, 0);
            AgentEvent requested = events.stream().filter(event -> "tool.approval.requested".equals(event.type()))
                    .findFirst().orElseThrow();
            Map<?, ?> arguments = (Map<?, ?>) requested.payload().get("arguments");
            assertThat(arguments.get("customerSecret")).isEqualTo("[REDACTED]");
            assertThat(events).filteredOn(event -> "tool.approval.decided".equals(event.type()))
                    .allSatisfy(event -> assertThat(event.payload().get("reason")).isEqualTo("[REDACTED]"));
        }
        assertThat(store.eventsAfter(child.runId(), 0)).filteredOn(event -> "run.cancel_requested".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload().get("reason")).isEqualTo("[REDACTED]"));
    }

    @Test
    void approvalRequestEventCommitsWithApprovalAndMirrorsToParent() {
        Run parent = createRun(RunStatus.RUNNING);
        Run child = childRun(parent, RunStatus.WAITING_APPROVAL);
        store.createRun(child);
        Approval pending = approval(child, "call-1", Approval.ApprovalStatus.PENDING);
        EventDraft draft = ApprovalManager.requestDraft(pending, Map.of("projectId", "P100"),
                Map.of("authorization", "controlled"));

        store.createApprovalWithEvent(pending, draft);

        assertThat(store.getApproval(pending.approvalId())).contains(pending);
        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(child.runId(), 0)).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("tool.approval.requested");
            assertThat(event.payload()).containsEntry("authorization", "controlled");
        });
        assertThat(store.eventsAfter(parent.runId(), 0)).singleElement().satisfies(event ->
                assertThat(event.payload()).containsEntry("childRunId", child.runId()));
    }

    @Test
    void approvalDecisionAndCancellationRemainSerializedAndBlockLateConsumption() throws Exception {
        int attempts = 12;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int index = 0; index < attempts; index++) {
                Run parent = createRun(RunStatus.RUNNING);
                Run run = childRun(parent, RunStatus.WAITING_APPROVAL);
                store.createRun(run);
                Approval pending = approval(run, "race-call-" + index, Approval.ApprovalStatus.PENDING);
                store.createApproval(pending);
                Actor approver = new Actor(run.request().actor().tenantId(), "approver",
                        Set.of("super-agent:admin"), null);
                Approval approved = new Approval(pending.approvalId(), pending.runId(), pending.toolCallId(), pending.toolName(),
                        pending.actionHash(), Approval.ApprovalStatus.APPROVED, pending.expiresAt(), pending.reason(),
                        pending.requestedBy(), pending.agentId(), pending.resourceType(), pending.resourceId(), approver, "verified");
                EventDraft decision = ApprovalManager.decisionDraft(approved);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> decisionResult = executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        store.compareAndUpdateApprovalWithEvent(pending.approvalId(),
                                Approval.ApprovalStatus.PENDING, approved, decision);
                        return true;
                    } catch (SuperAgentException error) {
                        if (error.getCode() != ErrorCode.RUN_STATE_CONFLICT) throw error;
                        return false;
                    }
                });
                Future<Boolean> cancellationResult = executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        store.requestRunCancellation(run.runId(), "cancel race");
                        return true;
                    } catch (SuperAgentException error) {
                        if (error.getCode() != ErrorCode.RUN_STATE_CONFLICT) throw error;
                        return false;
                    }
                });
                assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                boolean decisionAccepted = decisionResult.get(20, TimeUnit.SECONDS);
                boolean cancellationAccepted = cancellationResult.get(20, TimeUnit.SECONDS);
                assertThat(decisionAccepted || cancellationAccepted).isTrue();
                if (decisionAccepted) {
                    assertThat(cancellationAccepted).isTrue();
                    assertThat(store.requestRunCancellation(run.runId(), "late cancellation").status())
                            .isEqualTo(RunStatus.CANCEL_REQUESTED);
                    assertConflict(() -> store.consumeApproval(pending.approvalId(), pending.actionHash()));
                    assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::type)
                            .containsExactly("tool.approval.decided", "run.cancel_requested");
                } else {
                    assertThat(cancellationAccepted).isTrue();
                    assertThat(store.getRun(run.runId()).orElseThrow().status())
                            .isEqualTo(RunStatus.CANCEL_REQUESTED);
                    assertThat(store.getApproval(pending.approvalId()).orElseThrow().status())
                            .isEqualTo(Approval.ApprovalStatus.EXPIRED);
                    assertConflict(() -> store.consumeApproval(pending.approvalId(), pending.actionHash()));
                    assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::type)
                            .containsExactly("run.cancel_requested", "tool.approval.decided");
                }
                Approval result = store.getApproval(pending.approvalId()).orElseThrow();
                Run resultRun = store.getRun(run.runId()).orElseThrow();
                if (resultRun.status() == RunStatus.CANCEL_REQUESTED) {
                    assertThat(result.status()).isIn(
                            Approval.ApprovalStatus.APPROVED, Approval.ApprovalStatus.EXPIRED);
                    assertConflict(() -> store.consumeApproval(pending.approvalId(), pending.actionHash()));
                } else {
                    assertThat(resultRun.status()).isEqualTo(RunStatus.RUNNING);
                    assertThat(decisionAccepted).isTrue();
                    assertThat(result.status()).isEqualTo(Approval.ApprovalStatus.APPROVED);
                    assertThat(store.consumeApproval(pending.approvalId(), pending.actionHash()).status())
                            .isEqualTo(Approval.ApprovalStatus.CONSUMED);
                }
                List<String> expectedRunEvents = result.status() == Approval.ApprovalStatus.APPROVED
                        ? List.of("tool.approval.decided")
                        : List.of("run.cancel_requested", "tool.approval.decided");
                if (resultRun.status() == RunStatus.CANCEL_REQUESTED
                        && result.status() == Approval.ApprovalStatus.APPROVED) {
                    expectedRunEvents = List.of("tool.approval.decided", "run.cancel_requested");
                }
                assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::type)
                        .containsExactlyElementsOf(expectedRunEvents);
                assertThat(store.eventsAfter(parent.runId(), 0)).extracting(AgentEvent::type)
                        .containsExactly("tool.approval.decided");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cancellationRejectsLateAtomicApprovalRequests() {
        Run run = createRun(RunStatus.WAITING_APPROVAL);
        store.requestRunCancellation(run.runId(), "cancel");
        Approval pending = approval(run, "late-call", Approval.ApprovalStatus.PENDING);
        EventDraft draft = ApprovalManager.requestDraft(pending, Map.of(), Map.of());

        assertConflict(() -> store.createApprovalWithEvent(pending, draft));

        assertThat(store.getApproval(pending.approvalId())).isEmpty();
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::type).containsExactly("run.cancel_requested");
    }

    @Test
    void childApprovalDecisionsAndCancellationMirrorToParentAtomically() {
        Run parent = createRun(RunStatus.RUNNING);
        Run child = childRun(parent, RunStatus.WAITING_APPROVAL);
        store.createRun(child);
        Approval decidedPending = approval(child, "decided-call", Approval.ApprovalStatus.PENDING);
        Approval cancelledPending = approval(child, "cancelled-call", Approval.ApprovalStatus.PENDING);
        store.createApproval(decidedPending);
        store.createApproval(cancelledPending);
        Actor approver = new Actor(child.request().actor().tenantId(), "approver", Set.of("super-agent:admin"), null);
        Approval approved = new Approval(decidedPending.approvalId(), decidedPending.runId(), decidedPending.toolCallId(),
                decidedPending.toolName(), decidedPending.actionHash(), Approval.ApprovalStatus.APPROVED,
                decidedPending.expiresAt(), decidedPending.reason(), decidedPending.requestedBy(), decidedPending.agentId(),
                decidedPending.resourceType(), decidedPending.resourceId(), approver, "verified");

        store.compareAndUpdateApprovalWithEvent(decidedPending.approvalId(), Approval.ApprovalStatus.PENDING,
                approved, ApprovalManager.decisionDraft(approved));
        store.requestRunCancellation(child.runId(), "cancel child");

        assertThat(store.getRun(child.runId()).orElseThrow().sequence()).isEqualTo(3);
        assertThat(store.getRun(parent.runId()).orElseThrow().sequence()).isEqualTo(2);
        assertThat(store.eventsAfter(parent.runId(), 0)).extracting(AgentEvent::type)
                .containsExactly("tool.approval.decided", "tool.approval.decided");
        assertThat(store.eventsAfter(parent.runId(), 0)).allSatisfy(event ->
                assertThat(event.payload()).containsEntry("childRunId", child.runId()));
    }

    @Test
    void legacyApisStillWorkAndEventsAfterReturnsSnapshot() {
        Session session = store.createSession(actor("tenant-legacy"), null);
        Run run = new Run(UUID.randomUUID().toString(), session.sessionId(), null, "supervisor", RunStatus.QUEUED,
                TaskRequest.builder().entryAgent("supervisor").sessionId(session.sessionId()).message("hello")
                        .actor(session.actor()).build(),
                "sha256:config", 0, CREATED_AT, CREATED_AT, null);
        assertThat(store.createRun(run)).isEqualTo(run);
        assertThat(store.updateRun(withState(run, RunStatus.RUNNING))).isNotNull();

        AgentEvent first = store.appendEvent(run.runId(), "run.started", "trace", Map.of());
        List<AgentEvent> snapshot = store.eventsAfter(run.runId(), 0);
        ToolExecution execution = toolExecution(run, "legacy-call");
        assertThat(store.saveToolExecution(execution)).isEqualTo(execution);
        RunCheckpoint checkpoint = checkpoint(run);
        store.saveCheckpoint(checkpoint);
        assertThat(store.getCheckpoint(run.runId())).contains(checkpoint);
        AgentEvent second = store.appendEvent(run.runId(), "message.delta", "trace", Map.of("delta", "hello"));

        assertThat(snapshot).containsExactly(first);
        assertThat(store.eventsAfter(run.runId(), 0)).containsExactly(first, second);
        assertThat(store.eventsAfter(run.runId(), first.sequence())).containsExactly(second);
        store.deleteCheckpoint(run.runId());
        assertThat(store.getCheckpoint(run.runId())).isEmpty();
    }

    @Test
    void fencedAppendsKeepSequencesContiguous() throws Exception {
        Run run = createRun(RunStatus.RUNNING);
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        int workers = 4;
        int eventsPerWorker = 5;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Callable<AgentEvent>> tasks = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) {
                int workerNumber = worker;
                tasks.add(() -> {
                    start.await();
                    AgentEvent last = null;
                    for (int event = 0; event < eventsPerWorker; event++) {
                        last = store.appendEvent(run.runId(), "fenced.event", "trace-" + workerNumber,
                                Map.of("event", event), lease);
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
                assertThat(future.get(20, TimeUnit.SECONDS)).isNotNull();
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(store.eventsAfter(run.runId(), 0)).extracting(AgentEvent::sequence)
                .containsExactlyElementsOf(LongStream.rangeClosed(1, workers * eventsPerWorker).boxed().toList());
    }

    @Test
    void concurrentRenewalHasExactlyOneWinner() throws Exception {
        Run run = createRun(RunStatus.RUNNING);
        RunLease lease = store.acquireRunLease(run.runId(), "owner", TTL).orElseThrow();
        SessionStore first = store;
        SessionStore second = secondStore();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Optional<RunLease>>> futures = List.of(
                    executor.submit(() -> {
                        start.await();
                        return first.renewRunLease(lease, TTL);
                    }),
                    executor.submit(() -> {
                        start.await();
                        return second.renewRunLease(lease, TTL);
                    }));
            start.countDown();
            List<RunLease> renewed = new ArrayList<>();
            for (Future<Optional<RunLease>> future : futures) {
                future.get(20, TimeUnit.SECONDS).ifPresent(renewed::add);
            }
            assertThat(renewed).hasSize(1);
            assertThat(renewed.get(0).fencingToken()).isEqualTo(lease.fencingToken() + 1);
            assertConflict(() -> first.appendEvent(run.runId(), "stale.event", null, Map.of(), lease));
            assertThat(second.appendEvent(run.runId(), "renewed.event", null, Map.of(), renewed.get(0))).isNotNull();
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    protected Run createRun(RunStatus status) {
        Session session = store.createSession(actor("tenant-" + UUID.randomUUID()), null);
        Run run = new Run(UUID.randomUUID().toString(), session.sessionId(), null, "supervisor", status,
                TaskRequest.builder().entryAgent("supervisor").sessionId(session.sessionId()).message("hello")
                        .actor(session.actor()).build(),
                "sha256:config", 0, CREATED_AT, CREATED_AT, null);
        store.createRun(run);
        return run;
    }

    private static Actor actor(String tenantId) {
        return new Actor(tenantId, "user", Set.of("admin"), "service");
    }

    private static Run withState(Run run, RunStatus status) {
        return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), status, run.request(),
                run.configFingerprint(), run.sequence(), run.createdAt(), Instant.now(), null);
    }

    private static Run childRun(Run parent, RunStatus status) {
        return new Run(UUID.randomUUID().toString(), parent.sessionId(), parent.runId(), "worker", status,
                parent.request(), parent.configFingerprint(), 0, CREATED_AT, CREATED_AT, null);
    }

    private static Approval approval(Run run, String toolCallId, Approval.ApprovalStatus status) {
        return new Approval("approval-" + toolCallId, run.runId(), toolCallId, "power:write", "sha256:action",
                status, Instant.now().plusSeconds(60), "approval required", run.request().actor(), run.agentId(),
                "project", "P100", null, null);
    }

    private static ToolExecution toolExecution(Run run, String toolCallId) {
        return new ToolExecution(toolCallId, run.runId(), "power:write", "write", Map.of("projectId", "P100"),
                null, ToolExecution.DispatchPhase.INTENT_PERSISTED, ToolExecution.ExecutionStatus.PENDING,
                null, CREATED_AT, CREATED_AT);
    }

    private static ToolExecution dispatchStarted(ToolExecution execution) {
        return new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(), execution.name(),
                execution.arguments(), execution.idempotencyKey(), ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null, execution.createdAt(), Instant.now());
    }

    private static ToolExecution completed(ToolExecution execution) {
        return new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(), execution.name(),
                execution.arguments(), execution.idempotencyKey(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, "{\"ok\":true}", execution.createdAt(), Instant.now());
    }

    private static RunCheckpoint checkpoint(Run run) {
        return new RunCheckpoint(run.runId(), "sha256:config", "supervisor", 0, 0, List.of(), List.of(),
                0, Map.of(), CREATED_AT.plusSeconds(60));
    }

    private static RunCheckpoint advanced(RunCheckpoint checkpoint) {
        return new RunCheckpoint(checkpoint.runId(), checkpoint.configFingerprint(), checkpoint.agentId(),
                checkpoint.depth(), checkpoint.nextStep() + 1, checkpoint.messages(), checkpoint.pendingToolCalls(),
                checkpoint.nextToolIndex(), checkpoint.usage(), checkpoint.deadline(), checkpoint.selectedSkills());
    }

    private static void awaitExpiry(RunLease lease) {
        while (Instant.now().isBefore(lease.expiresAt())) {
            Thread.yield();
        }
    }

    private static void assertConflict(Runnable operation) {
        SuperAgentException conflict = catchThrowableOfType(operation::run, SuperAgentException.class);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
    }
}
