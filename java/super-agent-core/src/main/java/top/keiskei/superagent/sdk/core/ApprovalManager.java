package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class ApprovalManager {
    private final SessionStore store;
    private final ScheduledExecutorService scheduler;
    private final RuntimeAccessPolicy accessPolicy;
    private final SdkConfig.ApprovalConfig config;
    private volatile AuditRedactor auditRedactor;
    private final Map<String, CompletableFuture<Boolean>> decisions = new ConcurrentHashMap<>();

    public ApprovalManager(SessionStore store) {
        this(store, java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
    }

    public ApprovalManager(SessionStore store, ScheduledExecutorService scheduler) {
        this(store, scheduler, new DefaultRuntimeAccessPolicy(), defaultConfig());
    }

    public ApprovalManager(SessionStore store, ScheduledExecutorService scheduler,
                           RuntimeAccessPolicy accessPolicy, SdkConfig.ApprovalConfig config) {
        this(store, scheduler, accessPolicy, config, new AuditRedactor(null));
    }

    public ApprovalManager(SessionStore store, ScheduledExecutorService scheduler,
                           RuntimeAccessPolicy accessPolicy, SdkConfig.ApprovalConfig config,
                           AuditRedactor auditRedactor) {
        this.store = store;
        this.scheduler = scheduler;
        this.accessPolicy = accessPolicy;
        this.config = config;
        this.auditRedactor = auditRedactor;
    }

    void useAuditRedactor(AuditRedactor redactor) {
        if (redactor == null) throw new IllegalArgumentException("Audit redactor is required");
        auditRedactor = redactor;
    }

    public PendingApproval request(ApprovalRequest request, Duration timeout) {
        return request(request, timeout, Map.of());
    }

    public PendingApproval request(ApprovalRequest request, Duration timeout, Map<String, Object> additionalPayload) {
        return request(request, timeout, additionalPayload, auditRedactor);
    }

    public PendingApproval request(ApprovalRequest request, Duration timeout, Map<String, Object> additionalPayload,
                                   AuditRedactor redactor) {
        String id = UUID.randomUUID().toString();
        Approval approval = new Approval(id, request.runId(), request.toolCallId(), request.toolName(),
                request.actionHash(), Approval.ApprovalStatus.PENDING, Instant.now().plus(timeout), "写操作需要审批",
                request.requestedBy(), request.agentId(), request.resourceType(), request.resourceId(), null, null);
        EventDraft draft = requestDraft(approval, request.arguments(), additionalPayload, redactor);
        if (store.supportsAtomicApprovalLifecycle()) {
            store.createApprovalWithEvent(approval, draft);
        } else {
            store.createApproval(approval);
        }
        PendingApproval pending = restore(approval);
        return new PendingApproval(approval, pending.decision());
    }

    public PendingApproval restore(Approval approval) {
        CompletableFuture<Boolean> future = decisions.computeIfAbsent(approval.approvalId(), key -> new CompletableFuture<>());
        if (approval.status() == Approval.ApprovalStatus.PENDING) {
            long remaining = Duration.between(Instant.now(), approval.expiresAt()).toMillis();
            if (remaining <= 0) {
                expire(approval);
                future.complete(false);
            } else {
                scheduler.schedule(() -> expireAndComplete(approval.approvalId(), future), remaining, TimeUnit.MILLISECONDS);
            }
        } else {
            future.complete(approval.status() == Approval.ApprovalStatus.APPROVED
                    || approval.status() == Approval.ApprovalStatus.CONSUMED);
        }
        return new PendingApproval(approval, future);
    }

    public Approval decide(Actor approver, String approvalId, boolean approved, String actionHash, String reason) {
        Approval approval = store.getApproval(approvalId)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId));
        return decide(approver, approval, approved, actionHash, reason);
    }

    private Approval decide(Actor approver, Approval approval, boolean approved, String actionHash, String reason) {
        AuditRedactor redactor = auditRedactor;
        if (approver == null) throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Authenticated approver is required");
        Run run = store.getRun(approval.runId())
                .orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found"));
        if (run.status() != RunStatus.WAITING_APPROVAL) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is not waiting for approval");
        }
        validateBinding(approval, run);
        if (approval.status() != Approval.ApprovalStatus.PENDING) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval is not pending: " + approval.approvalId());
        }
        if (!approval.actionHash().equals(actionHash)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval action hash mismatch");
        }
        if (!Instant.now().isBefore(approval.expiresAt())) {
            expire(approval);
            CompletableFuture<Boolean> future = decisions.get(approval.approvalId());
            if (future != null) future.complete(false);
            throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval expired");
        }
        Actor requester = approval.requestedBy() == null ? run.request().actor() : approval.requestedBy();
        if ((config.isForbidSelfApproval() || config.isRequireSeparationOfDuties()) && samePrincipal(approver, requester)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Self approval is forbidden");
        }
        RuntimeAccessPolicy.ApprovalDecision decision = accessPolicy.canApprove(approver, approval, run);
        if (!decision.allowed()) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, decision.reason());
        }
        Approval updated = new Approval(approval.approvalId(), approval.runId(), approval.toolCallId(), approval.toolName(),
                approval.actionHash(), approved ? Approval.ApprovalStatus.APPROVED : Approval.ApprovalStatus.REJECTED,
                approval.expiresAt(), approval.reason(), approval.requestedBy(), approval.agentId(), approval.resourceType(),
                approval.resourceId(), approver, redactor.redactText(reason));
        Approval decided = store.supportsAtomicApprovalLifecycle()
                ? store.compareAndUpdateApprovalWithEvent(approval.approvalId(), Approval.ApprovalStatus.PENDING,
                        updated, decisionDraft(updated, redactor))
                : store.compareAndUpdateApproval(approval.approvalId(), Approval.ApprovalStatus.PENDING, updated);
        CompletableFuture<Boolean> future = decisions.get(approval.approvalId());
        if (future != null) future.complete(approved);
        return decided;
    }

    public Approval consume(String approvalId, String actionHash) {
        Approval approval = store.getApproval(approvalId)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId));
        if (!approval.actionHash().equals(actionHash)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval action hash mismatch");
        }
        if (approval.status() == Approval.ApprovalStatus.CONSUMED) return approval;
        if (approval.status() != Approval.ApprovalStatus.APPROVED) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval is not approved: " + approvalId);
        }
        Run run = store.getRun(approval.runId())
                .orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found"));
        validateBinding(approval, run);
        if (run.status() != RunStatus.WAITING_APPROVAL && run.status() != RunStatus.RUNNING) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot consume an approval");
        }
        if (!Instant.now().isBefore(approval.expiresAt())) {
            throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval expired");
        }
        Approval consumed = store.supportsAtomicApprovalLifecycle()
                ? store.consumeApproval(approvalId, actionHash)
                : store.compareAndUpdateApproval(approvalId, Approval.ApprovalStatus.APPROVED,
                        withStatus(approval, Approval.ApprovalStatus.CONSUMED));
        decisions.remove(approvalId);
        return consumed;
    }

    public void cancelRun(String runId) {
        cancelRun(runId, "Run cancelled");
    }

    public void cancelRun(String runId, String reason) {
        cancelRun(runId, reason, auditRedactor);
    }

    public void cancelRun(String runId, String reason, AuditRedactor redactor) {
        cancelRun(runId, reason, redactor, null);
    }

    public void cancelRun(String runId, String reason, AuditRedactor redactor, RunLease lease) {
        String safeReason = redactor.redactText(reason);
        if (store.supportsAtomicApprovalLifecycle()) {
            for (Approval approval : store.expireRunApprovals(runId, safeReason, redactor, lease)) {
                CompletableFuture<Boolean> future = decisions.remove(approval.approvalId());
                if (future != null) future.complete(false);
            }
            return;
        }
        store.listApprovals(runId).stream()
                .filter(approval -> approval.status() == Approval.ApprovalStatus.PENDING)
                .forEach(approval -> {
                    try {
                        expire(approval, safeReason, redactor);
                    } catch (SuperAgentException conflict) {
                        if (conflict.getCode() != ErrorCode.RUN_STATE_CONFLICT) throw conflict;
                    }
                    CompletableFuture<Boolean> future = decisions.remove(approval.approvalId());
                    if (future != null) future.complete(false);
                });
    }

    public RuntimeAccessPolicy accessPolicy() { return accessPolicy; }

    public void close() { scheduler.shutdownNow(); }

    private void expireAndComplete(String approvalId, CompletableFuture<Boolean> future) {
        try {
            store.getApproval(approvalId).filter(current -> current.status() == Approval.ApprovalStatus.PENDING).ifPresent(this::expire);
        } finally {
            future.complete(false);
        }
    }

    private void expire(Approval approval) {
        expire(approval, "Approval expired");
    }

    private void expire(Approval approval, String reason) {
        expire(approval, reason, auditRedactor);
    }

    private void expire(Approval approval, String reason, AuditRedactor redactor) {
        Approval expired = withStatus(approval, Approval.ApprovalStatus.EXPIRED, redactor.redactText(reason));
        if (store.supportsAtomicApprovalLifecycle()) {
            store.compareAndUpdateApprovalWithEvent(approval.approvalId(), Approval.ApprovalStatus.PENDING,
                    expired, decisionDraft(expired, redactor));
        } else {
            store.compareAndUpdateApproval(approval.approvalId(), Approval.ApprovalStatus.PENDING, expired);
        }
    }

    static EventDraft requestDraft(Approval approval, Map<String, Object> arguments,
                                   Map<String, Object> additionalPayload) {
        return requestDraft(approval, arguments, additionalPayload, new AuditRedactor(null));
    }

    static EventDraft requestDraft(Approval approval, Map<String, Object> arguments,
                                   Map<String, Object> additionalPayload, AuditRedactor redactor) {
        Map<String, Object> payload = new java.util.HashMap<>(additionalPayload);
        payload.put("approvalId", approval.approvalId());
        payload.put("toolCallId", approval.toolCallId());
        payload.put("tool", approval.toolName());
        payload.put("actionHash", approval.actionHash());
        payload.put("arguments", arguments);
        payload.put("expiresAt", approval.expiresAt().toString());
        payload.put("agentId", approval.agentId());
        payload.put("requestedBy", approval.requestedBy());
        if (approval.resourceType() != null) payload.put("resourceType", approval.resourceType());
        if (approval.resourceId() != null) payload.put("resourceId", approval.resourceId());
        return new EventDraft("tool.approval.requested", approval.runId(), redactor.redactMap(payload));
    }

    static void validateRequestEvent(Approval approval, EventDraft event) {
        if (!"tool.approval.requested".equals(event.type())
                || !approval.approvalId().equals(event.payload().get("approvalId"))) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval request event binding is invalid");
        }
    }

    static EventDraft decisionDraft(Approval approval) {
        return decisionDraft(approval, new AuditRedactor(null));
    }

    static EventDraft decisionDraft(Approval approval, AuditRedactor redactor) {
        Map<String, Object> payload = new java.util.HashMap<>();
        payload.put("approvalId", approval.approvalId());
        payload.put("toolCallId", approval.toolCallId());
        payload.put("tool", approval.toolName());
        payload.put("decision", approval.status() == Approval.ApprovalStatus.APPROVED
                || approval.status() == Approval.ApprovalStatus.CONSUMED
                ? "approved" : approval.status().name().toLowerCase(java.util.Locale.ROOT));
        payload.put("approver", approval.decidedBy() == null ? Map.of() : approval.decidedBy());
        payload.put("reason", approval.decisionReason() == null ? "" : approval.decisionReason());
        return new EventDraft("tool.approval.decided", approval.runId(), redactor.redactMap(payload));
    }

    static void validateDecisionEvent(Approval approval, EventDraft event) {
        if (!"tool.approval.decided".equals(event.type())
                || !approval.approvalId().equals(event.payload().get("approvalId"))) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval decision event binding is invalid");
        }
    }

    private Approval withStatus(Approval approval, Approval.ApprovalStatus status) {
        return withStatus(approval, status, approval.decisionReason());
    }

    private Approval withStatus(Approval approval, Approval.ApprovalStatus status, String decisionReason) {
        return new Approval(approval.approvalId(), approval.runId(), approval.toolCallId(), approval.toolName(),
                approval.actionHash(), status, approval.expiresAt(), approval.reason(), approval.requestedBy(),
                approval.agentId(), approval.resourceType(), approval.resourceId(), approval.decidedBy(), decisionReason);
    }

    private static void validateBinding(Approval approval, Run run) {
        if (approval.requestedBy() != null && !samePrincipal(approval.requestedBy(), run.request().actor())) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval requester does not match the run");
        }
        if (approval.agentId() != null && !approval.agentId().equals(run.agentId())) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval agent does not match the run");
        }
    }

    private static boolean samePrincipal(Actor left, Actor right) {
        if (left == null || right == null || !java.util.Objects.equals(left.tenantId(), right.tenantId())) return false;
        if (left.userId() != null || right.userId() != null) {
            return left.userId() != null && left.userId().equals(right.userId());
        }
        return left.serviceId() != null && left.serviceId().equals(right.serviceId());
    }

    private static SdkConfig.ApprovalConfig defaultConfig() {
        SdkConfig.ApprovalConfig config = new SdkConfig.ApprovalConfig();
        config.setTimeout("60s");
        config.setOnTimeout("deny");
        config.setForbidSelfApproval(true);
        config.setRequireSeparationOfDuties(true);
        return config;
    }

    public record PendingApproval(Approval approval, CompletableFuture<Boolean> decision) { }
}
