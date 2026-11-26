package top.keiskei.superagent.sdk.core;

import java.util.Map;

public interface RuntimeAccessPolicy {
    String maximumAuthorizationMode(Actor actor);

    boolean canEnterAgent(Actor actor, String agentId);

    PermissionEffect resourceEffect(Actor actor, String agentId, String toolName,
                                    Map<String, Object> arguments, Map<String, Object> runContext);

    ApprovalDecision canApprove(Actor approver, Approval approval, Run run);

    record ApprovalDecision(boolean allowed, String reason) {
        public static ApprovalDecision allow() {
            return new ApprovalDecision(true, null);
        }

        public static ApprovalDecision deny(String reason) {
            return new ApprovalDecision(false, reason);
        }
    }
}
