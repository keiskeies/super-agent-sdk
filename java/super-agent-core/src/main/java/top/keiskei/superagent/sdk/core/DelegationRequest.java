package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record DelegationRequest(
        String delegationId,
        String parentRunId,
        String parentAgentId,
        String targetAgentId,
        String objective,
        Map<String, Object> input,
        List<String> allowedToolSubset,
        Actor actor,
        Instant deadline,
        String contextPolicy
) {
    public DelegationRequest {
        delegationId = McpJsonRpc.requireText(delegationId, "delegationId");
        parentRunId = McpJsonRpc.requireText(parentRunId, "parentRunId");
        parentAgentId = McpJsonRpc.requireText(parentAgentId, "parentAgentId");
        targetAgentId = McpJsonRpc.requireText(targetAgentId, "targetAgentId");
        objective = McpJsonRpc.requireText(objective, "delegation objective");
        input = McpJsonRpc.immutableMap(input == null ? Map.of() : input);
        allowedToolSubset = List.copyOf(allowedToolSubset == null ? List.of() : allowedToolSubset);
        if (actor == null || deadline == null) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Delegation actor and deadline are required");
        }
        if (!"isolated".equals(contextPolicy) && !"shared-summary".equals(contextPolicy)) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Unsupported delegation context policy: " + contextPolicy);
        }
    }
}
