package top.keiskei.superagent.sdk.core;

import java.time.Instant;

public record ToolOutcomeRecord(
        String runId,
        String sessionId,
        String toolCallId,
        String capabilityId,
        String name,
        String idempotencyKey,
        String requestHash,
        long fencingToken,
        Instant deadline,
        Status status,
        String resultJson,
        Instant createdAt,
        Instant updatedAt
) {
    public enum Status { PENDING, RESOLVED }
}
