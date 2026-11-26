package top.keiskei.superagent.sdk.core;

import java.time.Duration;

public record ToolIdempotency(
        String tenantId,
        String capabilityId,
        String idempotencyScopeHash,
        String businessKey,
        String requestHash,
        Duration retention
) { }
