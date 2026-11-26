package top.keiskei.superagent.sdk.core;

import java.time.Instant;

public record BusinessIdempotencyRecord(
        String tenantId,
        String capabilityId,
        String idempotencyScopeHash,
        String businessKey,
        String requestHash,
        Status status,
        String resultJson,
        String ownerRunId,
        String ownerToolCallId,
        Instant createdAt,
        Instant updatedAt,
        Instant expiresAt
) {
    public enum Status { IN_PROGRESS, SUCCEEDED, FAILED, UNKNOWN }
}
