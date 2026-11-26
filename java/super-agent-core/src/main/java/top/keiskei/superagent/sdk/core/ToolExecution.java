package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.Map;

public record ToolExecution(
        String toolCallId,
        String runId,
        String capabilityId,
        String name,
        Map<String, Object> arguments,
        String idempotencyKey,
        DispatchPhase dispatchPhase,
        ExecutionStatus status,
        String resultJson,
        Instant createdAt,
        Instant updatedAt
) {
    public ToolExecution {
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }

    public enum DispatchPhase { INTENT_PERSISTED, DISPATCH_STARTED, RESULT_PERSISTED }
    public enum ExecutionStatus { PENDING, RUNNING, SUCCEEDED, FAILED, UNKNOWN }
}
