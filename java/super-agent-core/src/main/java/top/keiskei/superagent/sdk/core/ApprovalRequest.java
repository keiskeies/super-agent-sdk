package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.Map;

public record ApprovalRequest(
        String runId,
        String toolCallId,
        String toolName,
        Map<String, Object> arguments,
        String actionHash,
        Instant expiresAt,
        Actor requestedBy,
        String agentId,
        String resourceType,
        String resourceId
) {
    public ApprovalRequest(String runId, String toolCallId, String toolName,
                           Map<String, Object> arguments, String actionHash, Instant expiresAt) {
        this(runId, toolCallId, toolName, arguments, actionHash, expiresAt, null, null, null, null);
    }

    public ApprovalRequest {
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }
}
