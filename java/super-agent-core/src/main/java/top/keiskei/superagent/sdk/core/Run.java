package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.Map;

public record Run(
        String runId,
        String sessionId,
        String parentRunId,
        String agentId,
        RunStatus status,
        TaskRequest request,
        String configFingerprint,
        long sequence,
        Instant createdAt,
        Instant updatedAt,
        SuperAgentException error
) {
}
