package top.keiskei.superagent.sdk.core;

import java.time.Instant;

public record Approval(
        String approvalId,
        String runId,
        String toolCallId,
        String toolName,
        String actionHash,
        ApprovalStatus status,
        Instant expiresAt,
        String reason,
        Actor requestedBy,
        String agentId,
        String resourceType,
        String resourceId,
        Actor decidedBy,
        String decisionReason
) {
    public Approval(String approvalId, String runId, String toolCallId, String toolName,
                    String actionHash, ApprovalStatus status, Instant expiresAt, String reason) {
        this(approvalId, runId, toolCallId, toolName, actionHash, status, expiresAt, reason,
                null, null, null, null, null, null);
    }

    public enum ApprovalStatus { PENDING, APPROVED, REJECTED, EXPIRED, CONSUMED }
}
