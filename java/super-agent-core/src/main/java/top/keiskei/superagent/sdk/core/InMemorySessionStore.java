package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

public class InMemorySessionStore implements SessionStore {
    private static final AuditRedactor CANCELLATION_REDACTOR = new AuditRedactor(null);
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final Map<String, List<AgentEvent>> events = new ConcurrentHashMap<>();
    private final Map<String, Approval> approvals = new ConcurrentHashMap<>();
    private final Map<String, Map<String, ToolExecution>> toolExecutions = new ConcurrentHashMap<>();
    private final Map<String, RunCheckpoint> checkpoints = new ConcurrentHashMap<>();
    private final Map<String, RunLease> runLeases = new ConcurrentHashMap<>();
    private final Map<String, Long> lastFencingTokens = new ConcurrentHashMap<>();
    private final Map<ResourceWriteKey, ResourceWriteLock> resourceWriteLocks = new ConcurrentHashMap<>();
    private final Map<String, Long> resourceWriteFencingTokens = new ConcurrentHashMap<>();
    private final Map<String, String> sessionIdempotency = new ConcurrentHashMap<>();
    private final Map<String, String> runIdempotency = new ConcurrentHashMap<>();
    private final Map<String, BusinessIdempotencyRecord> businessIdempotency = new ConcurrentHashMap<>();
    private final Map<String, Map<String, ToolOutcomeRecord>> toolOutcomes = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public synchronized Session createSession(Actor actor, String idempotencyKey) {
        String key = idempotencyKey == null ? null : actor.tenantId() + ":" + idempotencyKey;
        String existing = key == null ? null : sessionIdempotency.get(key);
        if (existing != null) return sessions.get(existing);
        String id = UUID.randomUUID().toString();
        Session session = new Session(id, actor, java.time.Instant.now(), Map.of());
        sessions.put(id, session);
        if (key != null) sessionIdempotency.put(key, id);
        return session;
    }

    @Override
    public Optional<Session> getSession(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }

    @Override
    public List<Session> listSessions(Actor actor) {
        return sessions.values().stream()
                .filter(session -> !session.isArchived())
                .filter(session -> session.actor().tenantId().equals(actor.tenantId()))
                .sorted((a, b) -> b.createdAt().compareTo(a.createdAt()))
                .toList();
    }

    @Override
    public Run createRun(Run run) {
        lock.lock();
        try {
            String key = run.request().idempotencyKey();
            if (key != null) {
                String idempotency = run.request().actor().tenantId() + ":" + key;
                String existing = runIdempotency.get(idempotency);
                if (existing != null) {
                    Run previous = runs.get(existing);
                    if (!requestHash(run.request()).equals(requestHash(previous.request()))) {
                        throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency key reused with a different request");
                    }
                    return previous;
                }
            }
            Session session = sessions.get(run.sessionId());
            if (session == null) throw new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found: " + run.sessionId());
            if (session.isArchived()) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Session is archived");
            if (run.parentRunId() != null) {
                if (run.runId().equals(run.parentRunId())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot be its own parent");
                }
                if (!runs.containsKey(run.parentRunId())) {
                    throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Parent run not found: " + run.parentRunId());
                }
            }
            if (key != null) runIdempotency.put(run.request().actor().tenantId() + ":" + key, run.runId());
            runs.put(run.runId(), run);
            return run;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Run> getRun(String runId) { return Optional.ofNullable(runs.get(runId)); }

    @Override
    public Run updateRun(Run run, RunLease lease) {
        lock.lock();
        try {
            Run current = runs.get(run.runId());
            if (lease != null) {
                requireActiveLease(run.runId(), lease, current, Instant.now());
            }
            if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId());
            if (isTerminal(current.status())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + run.runId());
            }
            if (current.status() == RunStatus.CANCEL_REQUESTED && run.status() != RunStatus.CANCEL_REQUESTED
                    && run.status() != RunStatus.CANCELLED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cancellation is pending: " + run.runId());
            }
            if (current.sequence() != run.sequence()) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            runs.put(run.runId(), run);
            return run;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsRunLeases() { return true; }

    @Override
    public Optional<RunLease> acquireRunLease(String runId, String ownerId, Duration ttl) {
        if (!validRunId(runId) || !validOwner(ownerId) || !validTtl(ttl)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Run run = runs.get(runId);
            Instant now = Instant.now();
            if (run == null || isTerminal(run.status())) {
                return Optional.empty();
            }
            RunLease existing = runLeases.get(runId);
            if (existing != null && existing.expiresAt() != null && existing.expiresAt().isAfter(now)) {
                return Optional.empty();
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return Optional.empty();
            }
            RunLease lease = new RunLease(runId, ownerId, nextFencingToken(runId), expiresAt);
            runLeases.put(runId, lease);
            return Optional.of(lease);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<RunLease> renewRunLease(RunLease lease, Duration ttl) {
        if (!validLease(lease) || !validTtl(ttl)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Run run = runs.get(lease.runId());
            Instant now = Instant.now();
            if (run == null || isTerminal(run.status())) {
                return Optional.empty();
            }
            RunLease current = runLeases.get(lease.runId());
            if (!matches(current, lease) || current.expiresAt() == null || !current.expiresAt().isAfter(now)) {
                return Optional.empty();
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return Optional.empty();
            }
            RunLease renewed = new RunLease(lease.runId(), lease.ownerId(), nextFencingToken(lease.runId()), expiresAt);
            runLeases.put(lease.runId(), renewed);
            return Optional.of(renewed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void releaseRunLease(RunLease lease) {
        if (!validLease(lease)) {
            return;
        }
        lock.lock();
        try {
            RunLease current = runLeases.get(lease.runId());
            if (matches(current, lease)) {
                runLeases.remove(lease.runId());
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsResourceWriteCoordination() { return true; }

    @Override
    public Optional<ResourceWriteLock> tryAcquireResourceWrite(String tenantId, String resourceType,
                                                              String resourceId, String ownerId,
                                                              Duration ttl) {
        if (!validResourceIdentifier(tenantId) || !validResourceIdentifier(resourceType)
                || !validResourceIdentifier(resourceId) || !validResourceIdentifier(ownerId)
                || !validTtl(ttl)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Instant now = Instant.now();
            resourceWriteLocks.entrySet().removeIf(entry -> {
                ResourceWriteLock current = entry.getValue();
                return current.tenantId().equals(tenantId) && !current.expiresAt().isAfter(now);
            });
            ResourceWriteKey key = new ResourceWriteKey(tenantId, resourceType, resourceId);
            for (ResourceWriteLock current : resourceWriteLocks.values()) {
                if (resourceWritesConflict(current, tenantId, resourceType, resourceId)) {
                    return Optional.empty();
                }
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return Optional.empty();
            }
            ResourceWriteLock acquired = new ResourceWriteLock(tenantId, resourceType, resourceId,
                    ownerId, nextResourceWriteFencingToken(tenantId), expiresAt);
            resourceWriteLocks.put(key, acquired);
            return Optional.of(acquired);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean renewResourceWrite(ResourceWriteLock lock, Duration ttl) {
        if (!validResourceWriteLock(lock) || !validTtl(ttl)) {
            return false;
        }
        this.lock.lock();
        try {
            ResourceWriteKey key = resourceWriteKey(lock);
            ResourceWriteLock current = resourceWriteLocks.get(key);
            Instant now = Instant.now();
            if (!matches(current, lock) || !current.expiresAt().isAfter(now)) {
                return false;
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return false;
            }
            resourceWriteLocks.put(key, new ResourceWriteLock(lock.tenantId(), lock.resourceType(),
                    lock.resourceId(), lock.ownerId(), lock.fencingToken(), expiresAt));
            return true;
        } finally {
            this.lock.unlock();
        }
    }

    @Override
    public boolean releaseResourceWrite(ResourceWriteLock lock) {
        if (!validResourceWriteLock(lock)) {
            return false;
        }
        this.lock.lock();
        try {
            ResourceWriteKey key = resourceWriteKey(lock);
            ResourceWriteLock current = resourceWriteLocks.get(key);
            if (matches(current, lock)) {
                resourceWriteLocks.remove(key);
                return true;
            }
            if (current != null) {
                return false;
            }
            Instant now = Instant.now();
            for (ResourceWriteLock active : resourceWriteLocks.values()) {
                if (active.tenantId().equals(lock.tenantId()) && active.expiresAt().isAfter(now)
                        && resourceWritesConflict(active, lock.tenantId(), lock.resourceType(), lock.resourceId())) {
                    return false;
                }
            }
            return lock.fencingToken() <= resourceWriteFencingTokens.getOrDefault(lock.tenantId(), 0L);
        } finally {
            this.lock.unlock();
        }
    }

    @Override
    public Run requestRunCancellation(String runId, String reason) {
        return requestRunCancellation(runId, reason, new AuditRedactor(null));
    }

    @Override
    public Run requestRunCancellation(String runId, String reason, AuditRedactor redactor) {
        lock.lock();
        try {
            Run run = runs.get(runId);
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN
                    || run.status() == RunStatus.CANCEL_REQUESTED) {
                return run;
            }
            List<Approval> pending = pendingApprovals(runId);
            if (pending.size() > Long.MAX_VALUE - 1 - run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            long sequence = run.sequence() + 1;
            List<AgentEvent> appended = new ArrayList<>();
            appended.add(newEvent(run, sequence, "run.cancel_requested", runId,
                    redactor.redactMap(Map.of("reason", cancellationReason(reason)))));
            Map<String, Approval> expired = new LinkedHashMap<>();
            List<EventDraft> decisionDrafts = new ArrayList<>();
            for (Approval approval : pending) {
                Approval decision = withApprovalStatus(approval, Approval.ApprovalStatus.EXPIRED, "Run cancelled");
                EventDraft draft = ApprovalManager.decisionDraft(decision, redactor);
                appended.add(newEvent(run, ++sequence, draft.type(), draft.traceId(), draft.payload()));
                decisionDrafts.add(draft);
                expired.put(approval.approvalId(), decision);
            }
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, decisionDrafts);
            Run mirrorRun = mirror == null ? null : runs.get(mirror.runId());
            if (mirror != null && mirrorRun == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            }
            if (mirrorRun != null && mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + mirror.runId());
            }
            List<AgentEvent> mirrored = new ArrayList<>();
            long mirrorSequence = mirrorRun == null ? 0 : mirrorRun.sequence();
            if (mirror != null) {
                for (EventDraft draft : mirror.drafts()) {
                    mirrored.add(newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload()));
                }
            }
            events.computeIfAbsent(runId, key -> new ArrayList<>()).addAll(appended);
            if (mirror != null) events.computeIfAbsent(mirror.runId(), key -> new ArrayList<>()).addAll(mirrored);
            expired.forEach(approvals::put);
            Run cancelled = withState(run, RunStatus.CANCEL_REQUESTED, sequence, null);
            runs.put(runId, cancelled);
            if (mirrorRun != null) {
                runs.put(mirrorRun.runId(), withState(mirrorRun, mirrorRun.status(), mirrorSequence, mirrorRun.error()));
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Run> listRuns(String sessionId) {
        return runs.values().stream().filter(run -> run.sessionId().equals(sessionId)).toList();
    }

    @Override
    public AgentEvent appendEvent(String runId, String type, String traceId, Map<String, Object> payload,
                                   RunLease lease) {
        lock.lock();
        try {
            Run run = runs.get(runId);
            if (lease != null) {
                requireActiveLease(runId, lease, run, Instant.now());
            }
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            if (run.sequence() == Long.MAX_VALUE) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            long sequence = run.sequence() + 1;
            AgentEvent event = newEvent(run, sequence, type, traceId, payload);
            events.computeIfAbsent(runId, key -> new ArrayList<>()).add(event);
            runs.put(runId, withState(run, run.status(), sequence, run.error()));
            return event;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsAtomicRunEvents() { return true; }

    @Override
    public boolean supportsAtomicEventMirroring() { return true; }

    @Override
    public AgentEvent appendEventWithMirror(String runId, String type, String traceId, Map<String, Object> payload,
                                            EventMirror mirror, RunLease lease, RunLease mirrorLease) {
        lock.lock();
        try {
            if (runId.equals(mirror.runId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot mirror itself: " + runId);
            }
            Run run = runs.get(runId);
            Run mirrorRun = runs.get(mirror.runId());
            if (lease != null) requireActiveLease(runId, lease, run, Instant.now());
            if (mirrorLease != null) requireActiveLease(mirror.runId(), mirrorLease, mirrorRun, Instant.now());
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            if (mirrorRun == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            if (run.sequence() == Long.MAX_VALUE || mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            AgentEvent event = newEvent(run, run.sequence() + 1, type, traceId, payload);
            List<AgentEvent> mirrored = new ArrayList<>();
            long mirrorSequence = mirrorRun.sequence();
            for (EventDraft draft : mirror.drafts()) {
                mirrored.add(newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload()));
            }
            events.computeIfAbsent(runId, key -> new ArrayList<>()).add(event);
            events.computeIfAbsent(mirror.runId(), key -> new ArrayList<>()).addAll(mirrored);
            runs.put(runId, withState(run, run.status(), event.sequence(), run.error()));
            runs.put(mirror.runId(), withState(mirrorRun, mirrorRun.status(), mirrorSequence, mirrorRun.error()));
            return event;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Run saveRunAndEvents(Run run, List<EventDraft> drafts, RunLease lease) {
        lock.lock();
        try {
            Run current = runs.get(run.runId());
            if (lease != null) requireActiveLease(run.runId(), lease, current, Instant.now());
            if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId());
            if (isTerminal(current.status())) return current;
            if (current.sequence() != run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            }
            if (run.sequence() > Long.MAX_VALUE - drafts.size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
            }
            List<AgentEvent> appended = new ArrayList<>();
            long sequence = current.sequence();
            Instant timestamp = Instant.now();
            for (EventDraft draft : drafts) {
                AgentEvent event = newEvent(current, ++sequence, draft.type(), draft.traceId(), draft.payload());
                appended.add(event);
                timestamp = event.timestamp();
            }
            events.computeIfAbsent(run.runId(), key -> new ArrayList<>()).addAll(appended);
            Run updated = new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), run.status(),
                    run.request(), run.configFingerprint(), sequence, run.createdAt(), timestamp, run.error());
            runs.put(run.runId(), updated);
            return updated;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Run saveRunAndEventsWithMirror(Run run, List<EventDraft> drafts, EventMirror mirror,
                                          RunLease lease, RunLease mirrorLease) {
        lock.lock();
        try {
            Run current = runs.get(run.runId());
            Run mirrorRun = runs.get(mirror.runId());
            if (lease != null) requireActiveLease(run.runId(), lease, current, Instant.now());
            if (mirrorLease != null) requireActiveLease(mirror.runId(), mirrorLease, mirrorRun, Instant.now());
            if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId());
            if (mirrorRun == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            if (isTerminal(current.status())) return current;
            if (current.sequence() != run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            }
            if (run.sequence() > Long.MAX_VALUE - drafts.size()
                    || mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
            }
            List<AgentEvent> appended = new ArrayList<>();
            List<AgentEvent> mirrored = new ArrayList<>();
            long sequence = current.sequence();
            long mirrorSequence = mirrorRun.sequence();
            Instant timestamp = Instant.now();
            for (EventDraft draft : drafts) {
                AgentEvent event = newEvent(current, ++sequence, draft.type(), draft.traceId(), draft.payload());
                appended.add(event);
                timestamp = event.timestamp();
            }
            Instant mirrorTimestamp = Instant.now();
            for (EventDraft draft : mirror.drafts()) {
                AgentEvent event = newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload());
                mirrored.add(event);
                mirrorTimestamp = event.timestamp();
            }
            events.computeIfAbsent(run.runId(), key -> new ArrayList<>()).addAll(appended);
            events.computeIfAbsent(mirror.runId(), key -> new ArrayList<>()).addAll(mirrored);
            Run updated = new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), run.status(),
                    run.request(), run.configFingerprint(), sequence, run.createdAt(), timestamp, run.error());
            Run mirrorUpdated = new Run(mirrorRun.runId(), mirrorRun.sessionId(), mirrorRun.parentRunId(),
                    mirrorRun.agentId(), mirrorRun.status(), mirrorRun.request(), mirrorRun.configFingerprint(),
                    mirrorSequence, mirrorRun.createdAt(), mirrorTimestamp, mirrorRun.error());
            runs.put(run.runId(), updated);
            runs.put(mirror.runId(), mirrorUpdated);
            return updated;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<AgentEvent> eventsAfter(String runId, long after) {
        lock.lock();
        try {
            return events.getOrDefault(runId, List.of()).stream().filter(event -> event.sequence() > after).toList();
        } finally {
            lock.unlock();
        }
    }

    private AgentEvent newEvent(Run run, long sequence, String type, String traceId, Map<String, Object> payload) {
        String hash;
        try {
            hash = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(CanonicalJson.stringify(mapper, payload).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Hash failed");
        }
        return AgentEvent.of(run, sequence, type, traceId, payload, hash);
    }

    @Override
    public Approval createApproval(Approval approval) {
        lock.lock();
        try {
            Run run = runs.get(approval.runId());
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + approval.runId());
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN
                    || run.status() == RunStatus.CANCEL_REQUESTED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot create an approval: " + approval.runId());
            }
            if (approvals.containsKey(approval.approvalId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval already exists: " + approval.approvalId());
            }
            approvals.put(approval.approvalId(), approval);
            return approval;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Approval createApprovalWithEvent(Approval approval, EventDraft requestEvent) {
        lock.lock();
        try {
            Run run = runs.get(approval.runId());
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + approval.runId());
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN
                    || run.status() == RunStatus.CANCEL_REQUESTED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot create an approval: " + approval.runId());
            }
            if (approvals.containsKey(approval.approvalId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval already exists: " + approval.approvalId());
            }
            ApprovalManager.validateRequestEvent(approval, requestEvent);
            if (run.sequence() == Long.MAX_VALUE) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
            }
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, List.of(requestEvent));
            Run mirrorRun = mirror == null ? null : runs.get(mirror.runId());
            if (mirror != null && mirrorRun == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            }
            if (mirrorRun != null && mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + mirror.runId());
            }
            AgentEvent event = newEvent(run, run.sequence() + 1, requestEvent.type(), requestEvent.traceId(), requestEvent.payload());
            List<AgentEvent> mirrored = new ArrayList<>();
            long mirrorSequence = mirrorRun == null ? 0 : mirrorRun.sequence();
            if (mirror != null) {
                for (EventDraft draft : mirror.drafts()) {
                    mirrored.add(newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload()));
                }
            }
            approvals.put(approval.approvalId(), approval);
            events.computeIfAbsent(run.runId(), key -> new ArrayList<>()).add(event);
            if (mirror != null) events.computeIfAbsent(mirror.runId(), key -> new ArrayList<>()).addAll(mirrored);
            runs.put(run.runId(), withState(run, run.status(), event.sequence(), run.error()));
            if (mirrorRun != null) {
                runs.put(mirrorRun.runId(), withState(mirrorRun, mirrorRun.status(), mirrorSequence, mirrorRun.error()));
            }
            return approval;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Approval> getApproval(String approvalId) { return Optional.ofNullable(approvals.get(approvalId)); }

    @Override
    public Approval updateApproval(Approval approval) {
        lock.lock();
        try {
            if (!approvals.containsKey(approval.approvalId())) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approval.approvalId());
            }
            approvals.put(approval.approvalId(), approval);
            return approval;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Approval compareAndUpdateApproval(String approvalId, Approval.ApprovalStatus expected, Approval updated) {
        lock.lock();
        try {
            return compareAndUpdateApprovalLocked(approvalId, expected, updated);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsAtomicApprovalLifecycle() { return true; }

    @Override
    public Approval compareAndUpdateApprovalWithEvent(String approvalId, Approval.ApprovalStatus expected,
                                                       Approval updated, EventDraft decisionEvent) {
        lock.lock();
        try {
            Run run = runs.get(updated.runId());
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + updated.runId());
            if (run.status() != RunStatus.WAITING_APPROVAL) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is not waiting for approval: " + run.runId());
            }
            ApprovalManager.validateDecisionEvent(updated, decisionEvent);
            Approval candidate = approvals.get(approvalId);
            if (candidate == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
            if (!candidate.runId().equals(updated.runId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval run mismatch: " + approvalId);
            }
            if (candidate.status() != expected) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval state conflict: " + approvalId);
            }
            if (run.sequence() == Long.MAX_VALUE) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
            }
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, List.of(decisionEvent));
            Run mirrorRun = mirror == null ? null : runs.get(mirror.runId());
            if (mirror != null && mirrorRun == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            }
            if (mirrorRun != null && mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + mirror.runId());
            }
            AgentEvent event = newEvent(run, run.sequence() + 1, decisionEvent.type(), decisionEvent.traceId(), decisionEvent.payload());
            List<AgentEvent> mirrored = new ArrayList<>();
            long mirrorSequence = mirrorRun == null ? 0 : mirrorRun.sequence();
            if (mirror != null) {
                for (EventDraft draft : mirror.drafts()) {
                    mirrored.add(newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload()));
                }
            }
            Approval decided = compareAndUpdateApprovalLocked(approvalId, expected, updated);
            events.computeIfAbsent(run.runId(), key -> new ArrayList<>()).add(event);
            if (mirror != null) events.computeIfAbsent(mirror.runId(), key -> new ArrayList<>()).addAll(mirrored);
            boolean pending = approvals.values().stream().anyMatch(item -> item.runId().equals(run.runId())
                    && item.status() == Approval.ApprovalStatus.PENDING);
            runs.put(run.runId(), withState(run, pending ? RunStatus.WAITING_APPROVAL : RunStatus.RUNNING,
                    event.sequence(), run.error()));
            if (mirrorRun != null) {
                runs.put(mirrorRun.runId(), withState(mirrorRun, mirrorRun.status(), mirrorSequence, mirrorRun.error()));
            }
            return decided;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Approval consumeApproval(String approvalId, String actionHash) {
        lock.lock();
        try {
            Approval approval = approvals.get(approvalId);
            if (approval == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
            if (!approval.actionHash().equals(actionHash)) {
                throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval action hash mismatch");
            }
            if (approval.status() == Approval.ApprovalStatus.CONSUMED) return approval;
            if (approval.status() != Approval.ApprovalStatus.APPROVED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval is not approved: " + approvalId);
            }
            Run run = runs.get(approval.runId());
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + approval.runId());
            if (run.status() != RunStatus.WAITING_APPROVAL && run.status() != RunStatus.RUNNING) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot consume an approval: " + run.runId());
            }
            if (!Instant.now().isBefore(approval.expiresAt())) {
                throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval expired: " + approvalId);
            }
            Approval consumed = withApprovalStatus(approval, Approval.ApprovalStatus.CONSUMED, approval.decisionReason());
            approvals.put(approvalId, consumed);
            return consumed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Approval> expireRunApprovals(String runId, String reason) {
        return expireRunApprovals(runId, reason, new AuditRedactor(null));
    }

    @Override
    public List<Approval> expireRunApprovals(String runId, String reason, AuditRedactor redactor) {
        return expireRunApprovals(runId, reason, redactor, null);
    }

    @Override
    public List<Approval> expireRunApprovals(String runId, String reason, AuditRedactor redactor, RunLease lease) {
        lock.lock();
        try {
            Run run = runs.get(runId);
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            if (lease != null) requireActiveLease(runId, lease, run, Instant.now());
            List<Approval> pending = pendingApprovals(runId);
            if (pending.isEmpty()) return List.of();
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot expire approvals: " + runId);
            }
            if (pending.size() > Long.MAX_VALUE - run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            List<EventDraft> drafts = new ArrayList<>();
            List<Approval> expired = new ArrayList<>();
            for (Approval approval : pending) {
                Approval decision = withApprovalStatus(approval, Approval.ApprovalStatus.EXPIRED, reason);
                drafts.add(ApprovalManager.decisionDraft(decision, redactor));
                expired.add(decision);
            }
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, drafts);
            Run mirrorRun = mirror == null ? null : runs.get(mirror.runId());
            if (mirror != null && mirrorRun == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            }
            if (mirrorRun != null && mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + mirror.runId());
            }
            List<AgentEvent> appended = new ArrayList<>();
            List<AgentEvent> mirrored = new ArrayList<>();
            long sequence = run.sequence();
            long mirrorSequence = mirrorRun == null ? 0 : mirrorRun.sequence();
            for (EventDraft draft : drafts) appended.add(newEvent(run, ++sequence, draft.type(), draft.traceId(), draft.payload()));
            if (mirror != null) {
                for (EventDraft draft : mirror.drafts()) {
                    mirrored.add(newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload()));
                }
            }
            for (Approval approval : expired) approvals.put(approval.approvalId(), approval);
            events.computeIfAbsent(runId, key -> new ArrayList<>()).addAll(appended);
            if (mirror != null) events.computeIfAbsent(mirror.runId(), key -> new ArrayList<>()).addAll(mirrored);
            RunStatus status = run.status() == RunStatus.WAITING_APPROVAL ? RunStatus.RUNNING : run.status();
            runs.put(runId, withState(run, status, sequence, run.error()));
            if (mirrorRun != null) {
                runs.put(mirrorRun.runId(), withState(mirrorRun, mirrorRun.status(), mirrorSequence, mirrorRun.error()));
            }
            return expired;
        } finally {
            lock.unlock();
        }
    }

    private Approval compareAndUpdateApprovalLocked(String approvalId, Approval.ApprovalStatus expected, Approval updated) {
        Approval current = approvals.get(approvalId);
        if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
        if (current.status() != expected) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval state conflict: " + approvalId);
        if (!current.runId().equals(updated.runId())) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval run mismatch: " + approvalId);
        }
        approvals.put(approvalId, updated);
        return updated;
    }

    private static Approval withApprovalStatus(Approval approval, Approval.ApprovalStatus status, String reason) {
        return new Approval(approval.approvalId(), approval.runId(), approval.toolCallId(), approval.toolName(),
                approval.actionHash(), status, approval.expiresAt(), approval.reason(), approval.requestedBy(),
                approval.agentId(), approval.resourceType(), approval.resourceId(), approval.decidedBy(), reason);
    }

    @Override
    public List<Approval> listApprovals(String runId) {
        return approvals.values().stream().filter(approval -> approval.runId().equals(runId)).toList();
    }

    private List<Approval> pendingApprovals(String runId) {
        return approvals.values().stream().filter(approval -> approval.runId().equals(runId)
                        && approval.status() == Approval.ApprovalStatus.PENDING)
                .sorted(java.util.Comparator.comparing(Approval::approvalId)).toList();
    }

    @Override
    public Optional<ToolExecution> getToolExecution(String runId, String toolCallId) {
        return Optional.ofNullable(toolExecutions.getOrDefault(runId, Map.of()).get(toolCallId));
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, RunLease lease) {
        return saveToolExecution(execution, lease, null);
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, RunLease lease, Instant deadline) {
        return saveToolExecutionState(execution, lease, deadline, null, null);
    }

    @Override
    public boolean supportsToolOutcomeOutbox() { return true; }

    @Override
    public Optional<ToolOutcomeRecord> getToolOutcome(String runId, String toolCallId) {
        return Optional.ofNullable(toolOutcomes.getOrDefault(runId, Map.of()).get(toolCallId));
    }

    @Override
    public List<ToolOutcomeRecord> listPendingToolOutcomes(int limit) {
        if (limit <= 0 || limit > 1000) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Tool outcome limit is invalid");
        }
        return toolOutcomes.values().stream().flatMap(map -> map.values().stream())
                .filter(record -> record.status() == ToolOutcomeRecord.Status.PENDING)
                .sorted(java.util.Comparator.comparing(ToolOutcomeRecord::deadline)
                        .thenComparing(ToolOutcomeRecord::createdAt).thenComparing(ToolOutcomeRecord::runId)
                        .thenComparing(ToolOutcomeRecord::toolCallId))
                .limit(limit).toList();
    }

    @Override
    public ToolExecution reconcileToolExecution(ToolExecution execution, String expectedRequestHash, RunLease lease) {
        return saveToolExecutionState(execution, lease, null, null, expectedRequestHash);
    }

    private ToolExecution saveToolExecutionState(ToolExecution execution, RunLease lease, Instant deadline,
                                                  ToolIdempotency idempotency, String expectedRequestHash) {
        lock.lock();
        try {
            Run run = runs.get(execution.runId());
            if (lease != null) {
                requireActiveLease(execution.runId(), lease, run, Instant.now());
                if (isTerminal(run.status())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
                }
            }
            Map<String, ToolOutcomeRecord> outcomes = toolOutcomes.computeIfAbsent(execution.runId(),
                    key -> new ConcurrentHashMap<>());
            ToolOutcomeRecord outcome = outcomes.get(execution.toolCallId());
            ToolExecution current = toolExecutions.getOrDefault(execution.runId(), Map.of()).get(execution.toolCallId());
            boolean admitDispatch = expectedRequestHash == null
                    && (execution.dispatchPhase() == ToolExecution.DispatchPhase.INTENT_PERSISTED && current == null
                    || execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED
                    && (current == null || current.dispatchPhase() != ToolExecution.DispatchPhase.DISPATCH_STARTED));
            if (admitDispatch && (isTerminal(run.status()) || run.status() == RunStatus.CANCEL_REQUESTED
                    || run.status() == RunStatus.OUTCOME_UNKNOWN)) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                        "Run cannot admit tool dispatch: " + execution.runId());
            }
            if (expectedRequestHash != null) {
                if (outcome == null || current == null || !outcome.requestHash().equals(expectedRequestHash)) {
                    throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                            "Tool outcome request does not match the dispatched request");
                }
                if (execution.dispatchPhase() != ToolExecution.DispatchPhase.RESULT_PERSISTED
                        || execution.status() != ToolExecution.ExecutionStatus.SUCCEEDED
                        && execution.status() != ToolExecution.ExecutionStatus.FAILED) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                            "Reconciled tool execution must contain a persisted result");
                }
                if (current.dispatchPhase() == ToolExecution.DispatchPhase.RESULT_PERSISTED) {
                    if (outcome.status() != ToolOutcomeRecord.Status.RESOLVED
                            || current.status() != execution.status()
                            || !java.util.Objects.equals(current.resultJson(), execution.resultJson())) {
                        throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                                "Tool outcome was already reconciled with a different result");
                    }
                    return current;
                }
                if (outcome.status() != ToolOutcomeRecord.Status.PENDING
                        || current.dispatchPhase() != ToolExecution.DispatchPhase.DISPATCH_STARTED) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Tool outcome cannot be reconciled");
                }
                execution = new ToolExecution(current.toolCallId(), current.runId(), current.capabilityId(),
                        current.name(), current.arguments(), current.idempotencyKey(),
                        ToolExecution.DispatchPhase.RESULT_PERSISTED, execution.status(),
                        execution.resultJson(), current.createdAt(), execution.updatedAt());
            }
            if (idempotency != null) {
                requireActiveLease(execution.runId(), lease, run, Instant.now());
                if (isTerminal(run.status())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
                }
                BusinessIdempotencyRecord existing = businessIdempotency.get(businessIdempotencyKey(idempotency));
                if (existing == null || !existing.requestHash().equals(idempotency.requestHash())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Tool idempotency reservation is missing");
                }
                if (!execution.runId().equals(existing.ownerRunId())
                        || !execution.toolCallId().equals(existing.ownerToolCallId())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Tool idempotency record belongs to another call");
                }
            }
            if (execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED && outcome != null) {
                if (outcome.status() == ToolOutcomeRecord.Status.RESOLVED
                        || !outcome.requestHash().equals(toolOutcomeRequestHash(execution))) {
                    throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Tool dispatch request changed");
                }
            }
            if (admitDispatch && run.status() != RunStatus.DISPATCHING) {
                run = withState(run, RunStatus.DISPATCHING, run.sequence(), run.error());
                runs.put(run.runId(), run);
            }
            ToolExecution updatedExecution = execution;
            toolExecutions.computeIfAbsent(updatedExecution.runId(), key -> new ConcurrentHashMap<>())
                    .put(updatedExecution.toolCallId(), updatedExecution);
            if (idempotency != null) {
                BusinessIdempotencyRecord existing = businessIdempotency.get(businessIdempotencyKey(idempotency));
                businessIdempotency.put(businessIdempotencyKey(idempotency),
                        withExecution(existing, updatedExecution, Instant.now()));
            } else if (expectedRequestHash != null) {
                businessIdempotency.values().stream()
                        .filter(record -> record.ownerRunId().equals(updatedExecution.runId())
                                && record.ownerToolCallId().equals(updatedExecution.toolCallId()))
                        .findFirst()
                        .ifPresent(record -> businessIdempotency.put(businessIdempotencyKey(record),
                                withExecution(record, updatedExecution, Instant.now())));
            }
            updateToolOutcome(updatedExecution, run, lease, deadline, outcome, outcomes, expectedRequestHash);
            return updatedExecution;
        } finally {
            lock.unlock();
        }
    }

    private void updateToolOutcome(ToolExecution execution, Run run, RunLease lease, Instant deadline,
                                   ToolOutcomeRecord existing, Map<String, ToolOutcomeRecord> outcomes,
                                   String expectedRequestHash) {
        if (execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED) {
            String requestHash = toolOutcomeRequestHash(execution);
            if (existing != null && !existing.requestHash().equals(requestHash)) {
                throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Tool dispatch request changed");
            }
            Instant now = execution.updatedAt();
            outcomes.put(execution.toolCallId(), new ToolOutcomeRecord(execution.runId(), run.sessionId(),
                    execution.toolCallId(), execution.capabilityId(), execution.name(), execution.idempotencyKey(),
                    requestHash, lease == null ? 0 : lease.fencingToken(),
                    existing == null ? (deadline == null ? now.plusSeconds(20) : deadline) : existing.deadline(),
                    ToolOutcomeRecord.Status.PENDING, null, existing == null ? now : existing.createdAt(), now));
            return;
        }
        if (execution.dispatchPhase() != ToolExecution.DispatchPhase.RESULT_PERSISTED || existing == null) return;
        if (expectedRequestHash != null && !existing.requestHash().equals(expectedRequestHash)) {
            throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Tool outcome request does not match");
        }
        if (existing.status() == ToolOutcomeRecord.Status.RESOLVED
                && !java.util.Objects.equals(existing.resultJson(), execution.resultJson())) {
            throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Tool outcome was already reconciled with a different result");
        }
        outcomes.put(execution.toolCallId(), new ToolOutcomeRecord(existing.runId(), existing.sessionId(),
                existing.toolCallId(), existing.capabilityId(), existing.name(), existing.idempotencyKey(),
                existing.requestHash(), existing.fencingToken(), existing.deadline(), ToolOutcomeRecord.Status.RESOLVED,
                execution.resultJson(), existing.createdAt(), execution.updatedAt()));
    }

    private String toolOutcomeRequestHash(ToolExecution execution) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("capabilityId", execution.capabilityId());
        request.put("name", execution.name());
        request.put("arguments", execution.arguments());
        request.put("idempotencyKey", execution.idempotencyKey());
        return McpJsonRpc.fingerprint(mapper, request);
    }

    @Override
    public List<ToolExecution> listToolExecutions(String runId) {
        return List.copyOf(toolExecutions.getOrDefault(runId, Map.of()).values());
    }

    @Override
    public boolean supportsBusinessIdempotency() { return true; }

    @Override
    public Optional<BusinessIdempotencyRecord> getBusinessIdempotency(ToolIdempotency idempotency) {
        return Optional.ofNullable(businessIdempotency.get(businessIdempotencyKey(idempotency)));
    }

    @Override
    public Optional<BusinessIdempotencyRecord> getBusinessIdempotencyByOwner(String runId, String toolCallId) {
        return businessIdempotency.values().stream()
                .filter(record -> record.ownerRunId().equals(runId) && record.ownerToolCallId().equals(toolCallId))
                .findFirst();
    }

    @Override
    public synchronized ToolIdempotencyReservation reserveToolExecution(ToolExecution execution,
                                                                         ToolIdempotency idempotency,
                                                                         RunLease lease) {
        lock.lock();
        try {
            Run run = runs.get(execution.runId());
            requireActiveLease(execution.runId(), lease, run, Instant.now());
            if (isTerminal(run.status())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
            }
            String key = businessIdempotencyKey(idempotency);
            BusinessIdempotencyRecord existing = businessIdempotency.get(key);
            if (existing != null) {
                requireMatchingRequest(existing, idempotency);
                if (isTerminal(existing.status())) {
                    ToolExecution replay = replayExecution(execution, existing);
                    toolExecutions.computeIfAbsent(execution.runId(), runId -> new ConcurrentHashMap<>())
                            .put(execution.toolCallId(), replay);
                    return new ToolIdempotencyReservation(replay, existing, false);
                }
                ToolExecution current = toolExecutions.getOrDefault(execution.runId(), Map.of())
                        .get(execution.toolCallId());
                if (execution.runId().equals(existing.ownerRunId())
                        && execution.toolCallId().equals(existing.ownerToolCallId()) && current != null
                        && current.dispatchPhase() == ToolExecution.DispatchPhase.INTENT_PERSISTED
                        && current.status() == ToolExecution.ExecutionStatus.PENDING) {
                    return new ToolIdempotencyReservation(execution, existing, true);
                }
                return new ToolIdempotencyReservation(execution, existing, false);
            }
            Instant now = Instant.now();
            BusinessIdempotencyRecord reserved = new BusinessIdempotencyRecord(
                    idempotency.tenantId(), idempotency.capabilityId(), idempotency.idempotencyScopeHash(),
                    idempotency.businessKey(), idempotency.requestHash(), BusinessIdempotencyRecord.Status.IN_PROGRESS,
                    null, execution.runId(), execution.toolCallId(), now, now, now.plus(idempotency.retention()));
            businessIdempotency.put(key, reserved);
            toolExecutions.computeIfAbsent(execution.runId(), runId -> new ConcurrentHashMap<>())
                    .put(execution.toolCallId(), execution);
            return new ToolIdempotencyReservation(execution, reserved, true);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency, RunLease lease) {
        return saveToolExecution(execution, idempotency, lease, null);
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency, RunLease lease,
                                            Instant deadline) {
        return saveToolExecutionState(execution, lease, deadline, idempotency, null);
    }

    @Override
    public boolean supportsRetention() { return true; }

    @Override
    public SessionRetention.Result runRetention(SessionRetention.Policy policy, Instant now, int batchSize) {
        if (policy == null || now == null) throw new IllegalArgumentException("Retention policy and time are required");
        SessionRetention.validateBatchSize(batchSize);
        lock.lock();
        try {
            int archived = 0;
            int purged = 0;
            Instant activityCutoff = now.minus(policy.archiveAfter());
            boolean writesActive = resourceWriteLocks.values().stream()
                    .anyMatch(current -> current.expiresAt().isAfter(now));
            if (!writesActive) {
                List<Session> candidates = sessions.values().stream()
                        .filter(session -> !session.isArchived() && !session.createdAt().isAfter(activityCutoff))
                        .sorted(Comparator.comparing(Session::createdAt).thenComparing(Session::sessionId))
                        .toList();
                for (Session session : candidates) {
                    if (archived >= batchSize) break;
                    if (sessionGraphSafe(session.sessionId(), activityCutoff, now, policy, false)) {
                        sessions.put(session.sessionId(), new Session(session.sessionId(), session.actor(),
                                session.createdAt(), session.metadata(), now));
                        archived++;
                    }
                }

                Instant purgeCutoff = now.minus(policy.purgeAfter());
                candidates = sessions.values().stream()
                        .filter(session -> session.isArchived() && !session.archivedAt().isAfter(purgeCutoff))
                        .sorted(Comparator.comparing(Session::sessionId))
                        .toList();
                for (Session session : candidates) {
                    if (purged >= batchSize) break;
                    Session current = sessions.get(session.sessionId());
                    if (current == null || !current.isArchived() || current.archivedAt().isAfter(purgeCutoff)) continue;
                    Set<String> runIds = relatedRunIds(current.sessionId());
                    Set<String> sessionIds = new HashSet<>();
                    sessionIds.add(current.sessionId());
                    boolean safe = true;
                    for (String runId : runIds) {
                        Run run = runs.get(runId);
                        if (run == null) {
                            safe = false;
                            continue;
                        }
                        sessionIds.add(run.sessionId());
                        safe &= runRetentionSafe(run, null, now, policy, true);
                    }
                    if (!safe) continue;
                    for (String sessionId : sessionIds) {
                        Session related = sessions.get(sessionId);
                        safe &= related != null && related.isArchived() && !related.archivedAt().isAfter(purgeCutoff);
                    }
                    if (!safe || sessionIds.size() > batchSize - purged) continue;
                    for (String runId : runIds) purgeRun(runId);
                    for (String sessionId : sessionIds) purgeSession(sessionId);
                    purged += sessionIds.size();
                }
            }

            int outcomes = 0;
            for (Map<String, ToolOutcomeRecord> byRun : toolOutcomes.values()) {
                for (Map.Entry<String, ToolOutcomeRecord> entry : byRun.entrySet()) {
                    if (outcomes >= batchSize) break;
                    ToolOutcomeRecord outcome = entry.getValue();
                    Session session = sessions.get(outcome.sessionId());
                    Run run = runs.get(outcome.runId());
                    ToolExecution execution = toolExecutions.getOrDefault(outcome.runId(), Map.of())
                            .get(outcome.toolCallId());
                    if (session != null && session.isArchived() && run != null && SessionRetention.isTerminal(run.status())
                            && SessionRetention.isCompletedTool(execution)
                            && outcome.status() == ToolOutcomeRecord.Status.RESOLVED
                            && !outcome.updatedAt().isAfter(now.minus(policy.resolvedToolOutcomeRetention()))
                            && byRun.remove(entry.getKey(), outcome)) {
                        outcomes++;
                    }
                }
            }
            return new SessionRetention.Result(archived, purged, 0, 0, 0, 0, outcomes);
        } finally {
            lock.unlock();
        }
    }

    private boolean sessionGraphSafe(String sessionId, Instant activityCutoff, Instant now,
                                     SessionRetention.Policy policy, boolean purge) {
        if (!hasSessionRuns(sessionId)) return true;
        for (String runId : relatedRunIds(sessionId)) {
            Run run = runs.get(runId);
            if (run == null || !runRetentionSafe(run, activityCutoff, now, policy, purge)) return false;
        }
        return true;
    }

    private boolean runRetentionSafe(Run run, Instant activityCutoff, Instant now,
                                     SessionRetention.Policy policy, boolean purge) {
        if (!SessionRetention.isTerminal(run.status())) return false;
        if (!purge && run.updatedAt().isAfter(activityCutoff)) return false;
        RunLease lease = runLeases.get(run.runId());
        if (lease != null && lease.expiresAt() != null && lease.expiresAt().isAfter(now)) return false;
        if (approvals.values().stream().anyMatch(approval -> approval.runId().equals(run.runId())
                && SessionRetention.approvalBlocksRetention(approval))) return false;
        if (toolExecutions.getOrDefault(run.runId(), Map.of()).values().stream()
                .anyMatch(execution -> !SessionRetention.isCompletedTool(execution))) return false;
        if (toolOutcomes.getOrDefault(run.runId(), Map.of()).values().stream()
                .anyMatch(outcome -> outcome.status() == ToolOutcomeRecord.Status.PENDING)) return false;
        for (BusinessIdempotencyRecord record : businessIdempotency.values()) {
            if (!run.runId().equals(record.ownerRunId())) continue;
            if (record.status() == BusinessIdempotencyRecord.Status.IN_PROGRESS
                    || record.status() == BusinessIdempotencyRecord.Status.UNKNOWN
                    || (purge && record.expiresAt().isAfter(now))) return false;
        }
        return true;
    }

    private boolean hasSessionRuns(String sessionId) {
        return runs.values().stream().anyMatch(run -> run.sessionId().equals(sessionId));
    }

    /** Follows both parent and child edges so transitive in-flight work also protects the group. */
    private Set<String> relatedRunIds(String sessionId) {
        Set<String> result = new LinkedHashSet<>();
        List<String> pending = new ArrayList<>(runs.values().stream()
                .filter(run -> run.sessionId().equals(sessionId))
                .map(Run::runId).toList());
        while (!pending.isEmpty()) {
            String runId = pending.remove(pending.size() - 1);
            if (!result.add(runId)) continue;
            Run run = runs.get(runId);
            if (run == null) continue;
            if (run.parentRunId() != null && !result.contains(run.parentRunId())) pending.add(run.parentRunId());
            runs.values().stream().filter(child -> runId.equals(child.parentRunId()))
                    .map(Run::runId).filter(childId -> !result.contains(childId)).forEach(pending::add);
        }
        return result;
    }

    private void purgeRun(String runId) {
        events.remove(runId);
        checkpoints.remove(runId);
        runLeases.remove(runId);
        lastFencingTokens.remove(runId);
        toolExecutions.remove(runId);
        toolOutcomes.remove(runId);
        approvals.values().removeIf(approval -> runId.equals(approval.runId()));
        businessIdempotency.values().removeIf(record -> runId.equals(record.ownerRunId()));
        runIdempotency.values().removeIf(runId::equals);
        runs.remove(runId);
    }

    private void purgeSession(String sessionId) {
        sessionIdempotency.values().removeIf(sessionId::equals);
        sessions.remove(sessionId);
    }

    @Override
    public synchronized int deleteExpiredBusinessIdempotency(Instant cutoff) {
        int removed = 0;
        for (Map.Entry<String, BusinessIdempotencyRecord> entry : businessIdempotency.entrySet()) {
            BusinessIdempotencyRecord record = entry.getValue();
            if (isTerminal(record.status()) && !record.expiresAt().isAfter(cutoff)
                    && businessIdempotency.remove(entry.getKey(), record)) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public void saveCheckpoint(RunCheckpoint checkpoint, RunLease lease) {
        lock.lock();
        try {
            if (lease != null) {
                Run run = runs.get(checkpoint.runId());
                requireActiveLease(checkpoint.runId(), lease, run, Instant.now());
                if (isTerminal(run.status())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + checkpoint.runId());
                }
            }
            checkpoints.put(checkpoint.runId(), checkpoint);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<RunCheckpoint> getCheckpoint(String runId) { return Optional.ofNullable(checkpoints.get(runId)); }

    @Override
    public void deleteCheckpoint(String runId, RunLease lease) {
        lock.lock();
        try {
            if (lease != null) {
                requireActiveLease(runId, lease, runs.get(runId), Instant.now());
            }
            checkpoints.remove(runId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Run> listNonTerminalRuns() {
        return runs.values().stream().filter(run -> run.status() != RunStatus.SUCCEEDED && run.status() != RunStatus.FAILED
                && run.status() != RunStatus.CANCELLED && run.status() != RunStatus.TIMED_OUT)
                .sorted(java.util.Comparator.comparing(Run::runId)).toList();
    }

    private void requireActiveLease(String runId, RunLease lease, Run run, Instant now) {
        RunLease current = runLeases.get(runId);
        if (run == null || lease == null || !runId.equals(lease.runId())
                || !matches(current, lease) || current.expiresAt() == null || !current.expiresAt().isAfter(now)) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run lease is stale or lost: " + runId);
        }
    }

    private long nextFencingToken(String runId) {
        try {
            long token = Math.incrementExact(lastFencingTokens.getOrDefault(runId, 0L));
            lastFencingTokens.put(runId, token);
            return token;
        } catch (ArithmeticException error) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run fencing token exhausted: " + runId);
        }
    }

    private long nextResourceWriteFencingToken(String tenantId) {
        try {
            long token = Math.incrementExact(resourceWriteFencingTokens.getOrDefault(tenantId, 0L));
            resourceWriteFencingTokens.put(tenantId, token);
            return token;
        } catch (ArithmeticException error) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                    "Resource write fencing token exhausted: " + tenantId);
        }
    }

    private static ResourceWriteKey resourceWriteKey(ResourceWriteLock lock) {
        return new ResourceWriteKey(lock.tenantId(), lock.resourceType(), lock.resourceId());
    }

    private static boolean matches(ResourceWriteLock current, ResourceWriteLock expected) {
        return current != null && expected != null
                && current.tenantId().equals(expected.tenantId())
                && current.resourceType().equals(expected.resourceType())
                && current.resourceId().equals(expected.resourceId())
                && current.ownerId().equals(expected.ownerId())
                && current.fencingToken() == expected.fencingToken();
    }

    private static boolean resourceWritesConflict(ResourceWriteLock current, String tenantId,
                                                   String resourceType, String resourceId) {
        return current.tenantId().equals(tenantId)
                && ("*".equals(current.resourceType()) || "*".equals(current.resourceId())
                || "*".equals(resourceType) || "*".equals(resourceId)
                || current.resourceType().equals(resourceType) && current.resourceId().equals(resourceId));
    }

    private static boolean validResourceWriteLock(ResourceWriteLock lock) {
        return lock != null && validResourceIdentifier(lock.tenantId())
                && validResourceIdentifier(lock.resourceType()) && validResourceIdentifier(lock.resourceId())
                && validResourceIdentifier(lock.ownerId()) && lock.fencingToken() > 0
                && lock.expiresAt() != null;
    }

    private static boolean validResourceIdentifier(String value) {
        return value != null && !value.isBlank() && value.length() <= 255;
    }

    private record ResourceWriteKey(String tenantId, String resourceType, String resourceId) {
    }

    private static boolean matches(RunLease current, RunLease expected) {
        return current != null && expected != null && current.runId().equals(expected.runId())
                && current.ownerId().equals(expected.ownerId()) && current.fencingToken() == expected.fencingToken();
    }

    private static boolean validLease(RunLease lease) {
        return lease != null && validRunId(lease.runId()) && validOwner(lease.ownerId())
                && lease.fencingToken() > 0 && lease.expiresAt() != null;
    }

    private static boolean validRunId(String runId) {
        return runId != null && !runId.isBlank();
    }

    private static boolean validOwner(String ownerId) {
        return ownerId != null && !ownerId.isBlank() && ownerId.length() <= 255;
    }

    private static boolean validTtl(Duration ttl) {
        return ttl != null && !ttl.isZero() && !ttl.isNegative();
    }

    private static String cancellationReason(String reason) {
        String value = reason == null || reason.isBlank() ? "cancellation requested" : reason;
        return CANCELLATION_REDACTOR.redactText(value);
    }

    private static boolean isTerminal(RunStatus status) {
        return SessionRetention.isTerminal(status);
    }

    private static boolean isTerminal(BusinessIdempotencyRecord.Status status) {
        return status == BusinessIdempotencyRecord.Status.SUCCEEDED
                || status == BusinessIdempotencyRecord.Status.FAILED;
    }

    private static void requireMatchingRequest(BusinessIdempotencyRecord record, ToolIdempotency idempotency) {
        if (!record.requestHash().equals(idempotency.requestHash())) {
            throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Business idempotency key reused with different arguments");
        }
    }

    private static ToolExecution replayExecution(ToolExecution execution, BusinessIdempotencyRecord record) {
        ToolExecution.ExecutionStatus status = record.status() == BusinessIdempotencyRecord.Status.SUCCEEDED
                ? ToolExecution.ExecutionStatus.SUCCEEDED : ToolExecution.ExecutionStatus.FAILED;
        return new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(), execution.name(),
                execution.arguments(), execution.idempotencyKey(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                status, record.resultJson(), execution.createdAt(), Instant.now());
    }

    private static BusinessIdempotencyRecord withExecution(BusinessIdempotencyRecord record,
                                                           ToolExecution execution, Instant now) {
        BusinessIdempotencyRecord.Status status = BusinessIdempotencyRecord.Status.IN_PROGRESS;
        String resultJson = null;
        if (execution.status() == ToolExecution.ExecutionStatus.UNKNOWN) {
            status = BusinessIdempotencyRecord.Status.UNKNOWN;
            resultJson = execution.resultJson();
        } else if (execution.dispatchPhase() == ToolExecution.DispatchPhase.RESULT_PERSISTED) {
            status = execution.status() == ToolExecution.ExecutionStatus.SUCCEEDED
                    ? BusinessIdempotencyRecord.Status.SUCCEEDED : BusinessIdempotencyRecord.Status.FAILED;
            resultJson = execution.resultJson();
        }
        return new BusinessIdempotencyRecord(record.tenantId(), record.capabilityId(),
                record.idempotencyScopeHash(), record.businessKey(), record.requestHash(), status, resultJson,
                record.ownerRunId(), record.ownerToolCallId(), record.createdAt(), now, record.expiresAt());
    }

    private String businessIdempotencyKey(ToolIdempotency idempotency) {
        return businessIdempotencyKey(idempotency.tenantId(), idempotency.capabilityId(),
                idempotency.idempotencyScopeHash(), idempotency.businessKey());
    }

    private String businessIdempotencyKey(BusinessIdempotencyRecord record) {
        return businessIdempotencyKey(record.tenantId(), record.capabilityId(),
                record.idempotencyScopeHash(), record.businessKey());
    }

    private String businessIdempotencyKey(String tenantId, String capabilityId, String scopeHash, String businessKey) {
        return McpJsonRpc.fingerprint(mapper, List.of(tenantId, capabilityId, scopeHash, businessKey));
    }

    private String requestHash(TaskRequest request) {
        return CanonicalJson.stringify(mapper, request);
    }

    private Run withState(Run run, RunStatus status, long sequence, SuperAgentException error) {
        return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), status,
                run.request(), run.configFingerprint(), sequence, run.createdAt(), java.time.Instant.now(), error);
    }
}
