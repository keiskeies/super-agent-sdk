package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface SessionStore {
    Session createSession(Actor actor, String idempotencyKey);
    Optional<Session> getSession(String sessionId);
    List<Session> listSessions(Actor actor);
    Run createRun(Run run);
    Optional<Run> getRun(String runId);

    /**
     * Legacy unfenced update. Built-in stores route this through the fenced
     * overload with a {@code null} lease.
     */
    default Run updateRun(Run run) { return updateRun(run, null); }

    /** Updates a run only while {@code lease} is its active owner and token. */
    default Run updateRun(Run run, RunLease lease) { throw unsupportedRunLeases(); }

    List<Run> listRuns(String sessionId);

    /** Legacy unfenced event append. */
    default AgentEvent appendEvent(String runId, String type, String traceId, Map<String, Object> payload) {
        return appendEvent(runId, type, traceId, payload, null);
    }

    /** Appends an event only while {@code lease} is the run's active owner and token. */
    default AgentEvent appendEvent(String runId, String type, String traceId, Map<String, Object> payload,
                                   RunLease lease) {
        throw unsupportedRunLeases();
    }

    /** Atomically appends events, advances the sequence, and applies a Run transition. */
    default Run saveRunAndEvents(Run run, List<EventDraft> drafts, RunLease lease) {
        throw unsupportedAtomicRunEvents();
    }

    default boolean supportsAtomicRunEvents() { return false; }

    default boolean supportsAtomicEventMirroring() { return false; }

    default AgentEvent appendEventWithMirror(String runId, String type, String traceId, Map<String, Object> payload,
                                             EventMirror mirror, RunLease lease, RunLease mirrorLease) {
        throw unsupportedAtomicEventMirroring();
    }

    default Run saveRunAndEventsWithMirror(Run run, List<EventDraft> drafts, EventMirror mirror,
                                           RunLease lease, RunLease mirrorLease) {
        throw unsupportedAtomicEventMirroring();
    }

    List<AgentEvent> eventsAfter(String runId, long after);
    Approval createApproval(Approval approval);
    default Approval createApprovalWithEvent(Approval approval, EventDraft requestEvent) {
        throw unsupportedAtomicApprovalLifecycle();
    }

    Optional<Approval> getApproval(String approvalId);
    Approval updateApproval(Approval approval);
    Approval compareAndUpdateApproval(String approvalId, Approval.ApprovalStatus expected, Approval updated);
    default boolean supportsAtomicApprovalLifecycle() { return false; }

    default Approval compareAndUpdateApprovalWithEvent(String approvalId, Approval.ApprovalStatus expected,
                                                       Approval updated, EventDraft decisionEvent) {
        throw unsupportedAtomicApprovalLifecycle();
    }

    default Approval consumeApproval(String approvalId, String actionHash) {
        throw unsupportedAtomicApprovalLifecycle();
    }

    default List<Approval> expireRunApprovals(String runId, String reason) {
        throw unsupportedAtomicApprovalLifecycle();
    }

    default List<Approval> expireRunApprovals(String runId, String reason, AuditRedactor redactor) {
        return expireRunApprovals(runId, reason);
    }

    /** Expires approvals only while {@code lease} is the Run's active owner and token. */
    default List<Approval> expireRunApprovals(String runId, String reason, AuditRedactor redactor, RunLease lease) {
        if (lease == null) return expireRunApprovals(runId, reason, redactor);
        throw unsupportedRunLeases();
    }

    List<Approval> listApprovals(String runId);
    Optional<ToolExecution> getToolExecution(String runId, String toolCallId);

    /** Legacy unfenced tool execution save. */
    default ToolExecution saveToolExecution(ToolExecution execution) {
        return saveToolExecution(execution, null);
    }

    /** Saves tool state only while {@code lease} is the run's active owner and token. */
    default ToolExecution saveToolExecution(ToolExecution execution, RunLease lease) {
        throw unsupportedRunLeases();
    }

    /**
     * Saves dispatch state and its outcome outbox record in the same transaction.
     * A new INTENT_PERSISTED or DISPATCH_STARTED record must atomically admit the Run and move it to
     * DISPATCHING only while the supplied lease is active and cancellation has not committed.
     */
    default ToolExecution saveToolExecution(ToolExecution execution, RunLease lease, Instant deadline) {
        return saveToolExecution(execution, lease);
    }

    List<ToolExecution> listToolExecutions(String runId);

    default boolean supportsBusinessIdempotency() { return false; }

    default Optional<BusinessIdempotencyRecord> getBusinessIdempotency(ToolIdempotency idempotency) {
        return Optional.empty();
    }

    default Optional<BusinessIdempotencyRecord> getBusinessIdempotencyByOwner(String runId, String toolCallId) {
        return Optional.empty();
    }

    default ToolIdempotencyReservation reserveToolExecution(ToolExecution execution, ToolIdempotency idempotency,
                                                              RunLease lease) {
        throw unsupportedBusinessIdempotency();
    }

    default ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency, RunLease lease) {
        throw unsupportedBusinessIdempotency();
    }

    default ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency, RunLease lease,
                                            Instant deadline) {
        return saveToolExecution(execution, idempotency, lease);
    }

    default boolean supportsToolOutcomeOutbox() { return false; }

    default Optional<ToolOutcomeRecord> getToolOutcome(String runId, String toolCallId) {
        return Optional.empty();
    }

    default List<ToolOutcomeRecord> listPendingToolOutcomes(int limit) { return List.of(); }

    default ToolExecution reconcileToolExecution(ToolExecution execution, String expectedRequestHash, RunLease lease) {
        throw unsupportedToolOutcomeOutbox();
    }

    default int deleteExpiredBusinessIdempotency(Instant cutoff) { return 0; }

    /** Whether the store implements safe, bounded archival and retention cleanup. */
    default boolean supportsRetention() { return false; }

    /**
     * Archives eligible sessions and purges already archived data. Implementations must hold
     * durable cross-instance coordination for the cleanup transaction, apply {@code batchSize}
     * independently to each cleanup category, and retain all pending or in-flight state.
     * Archival must not remove history or prevent event delivery; purge is irreversible.
     */
    default SessionRetention.Result runRetention(SessionRetention.Policy policy, Instant now, int batchSize) {
        throw new UnsupportedOperationException("SessionStore does not support archival and retention cleanup");
    }

    /** Legacy unfenced checkpoint save. */
    default void saveCheckpoint(RunCheckpoint checkpoint) { saveCheckpoint(checkpoint, null); }

    /** Saves a checkpoint only while {@code lease} is the run's active owner and token. */
    default void saveCheckpoint(RunCheckpoint checkpoint, RunLease lease) { throw unsupportedRunLeases(); }

    Optional<RunCheckpoint> getCheckpoint(String runId);

    /** Legacy unfenced checkpoint deletion. */
    default void deleteCheckpoint(String runId) { deleteCheckpoint(runId, null); }

    /** Deletes a checkpoint only while {@code lease} is the run's active owner and token. */
    default void deleteCheckpoint(String runId, RunLease lease) { throw unsupportedRunLeases(); }

    List<Run> listNonTerminalRuns();

    /** Whether this store implements the atomic lease and fenced-write APIs. */
    default boolean supportsRunLeases() { return false; }

    default Optional<RunLease> acquireRunLease(String runId, String ownerId, Duration ttl) {
        throw unsupportedRunLeases();
    }

    default Optional<RunLease> renewRunLease(RunLease lease, Duration ttl) {
        throw unsupportedRunLeases();
    }

    default void releaseRunLease(RunLease lease) { throw unsupportedRunLeases(); }

    /** Atomically requests cancellation and records its event without requiring a lease. */
    default Run requestRunCancellation(String runId, String reason) { throw unsupportedRunLeases(); }

    default Run requestRunCancellation(String runId, String reason, AuditRedactor redactor) {
        return requestRunCancellation(runId, reason);
    }

    /** Whether this store coordinates fenced writes to resources across Runs. */
    default boolean supportsResourceWriteCoordination() { return false; }

    /**
     * Attempts to acquire an exclusive resource-write lease. The unknown-resource
     * convention is {@code resourceType="*"} and {@code resourceId="*"}, which
     * conflicts with every write in the tenant. Conflicts and invalid inputs return empty.
     */
    default Optional<ResourceWriteLock> tryAcquireResourceWrite(String tenantId, String resourceType,
                                                               String resourceId, String ownerId,
                                                               Duration ttl) {
        throw unsupportedResourceWriteCoordination();
    }

    /** Renews the exact, unexpired lease while retaining its fencing token. */
    default boolean renewResourceWrite(ResourceWriteLock lock, Duration ttl) {
        throw unsupportedResourceWriteCoordination();
    }

    /** Releases the exact lease, or reports an idempotent release when no replacement exists. */
    default boolean releaseResourceWrite(ResourceWriteLock lock) {
        throw unsupportedResourceWriteCoordination();
    }

    default boolean isHealthy() { return true; }

    static EventMirror toolEventMirror(Run run, List<EventDraft> drafts) {
        if (run.parentRunId() == null) return null;
        List<EventDraft> mirrored = drafts.stream()
                .filter(draft -> draft.type().startsWith("tool."))
                .map(draft -> {
                    Map<String, Object> payload = new java.util.HashMap<>(draft.payload());
                    payload.put("childRunId", run.runId());
                    return new EventDraft(draft.type(), run.parentRunId(), payload);
                })
                .toList();
        return mirrored.isEmpty() ? null : new EventMirror(run.parentRunId(), mirrored);
    }

    record EventMirror(String runId, List<EventDraft> drafts) {
        public EventMirror {
            if (runId == null || runId.isBlank()) throw new IllegalArgumentException("Mirror run ID is required");
            drafts = drafts == null ? List.of() : List.copyOf(drafts);
            if (drafts.isEmpty()) throw new IllegalArgumentException("Mirror events are required");
        }
    }

    private static UnsupportedOperationException unsupportedAtomicRunEvents() {
        return new UnsupportedOperationException("SessionStore does not support atomic Run events");
    }

    private static UnsupportedOperationException unsupportedAtomicEventMirroring() {
        return new UnsupportedOperationException("SessionStore does not support atomic event mirroring");
    }

    private static UnsupportedOperationException unsupportedAtomicApprovalLifecycle() {
        return new UnsupportedOperationException("SessionStore does not support atomic approval lifecycle updates");
    }

    private static UnsupportedOperationException unsupportedRunLeases() {
        return new UnsupportedOperationException("SessionStore does not support run leases");
    }

    private static UnsupportedOperationException unsupportedResourceWriteCoordination() {
        return new UnsupportedOperationException("SessionStore does not support resource write coordination");
    }

    private static UnsupportedOperationException unsupportedBusinessIdempotency() {
        return new UnsupportedOperationException("SessionStore does not support business idempotency");
    }

    private static UnsupportedOperationException unsupportedToolOutcomeOutbox() {
        return new UnsupportedOperationException("SessionStore does not support tool outcome reconciliation");
    }
}
