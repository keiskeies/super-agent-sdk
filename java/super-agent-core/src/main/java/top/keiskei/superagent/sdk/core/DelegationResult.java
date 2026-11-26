package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record DelegationResult(
        String delegationId,
        String childRunId,
        String agentId,
        String status,
        Map<String, Object> output,
        Map<String, Object> usage,
        Failure error
) {
    public DelegationResult {
        delegationId = McpJsonRpc.requireText(delegationId, "delegationId");
        childRunId = McpJsonRpc.requireText(childRunId, "childRunId");
        agentId = McpJsonRpc.requireText(agentId, "delegation agentId");
        if (!"succeeded".equals(status) && !"failed".equals(status) && !"cancelled".equals(status)
                && !"timed_out".equals(status)) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Unsupported delegation status: " + status);
        }
        output = Map.copyOf(output == null ? Map.of() : output);
        usage = Map.copyOf(usage == null ? Map.of() : usage);
    }

    public record Failure(String code, String message, boolean retryable) {
        public Failure {
            code = McpJsonRpc.requireText(code, "delegation error code");
            message = McpJsonRpc.requireText(message, "delegation error message");
        }
    }
}
