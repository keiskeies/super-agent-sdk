package top.keiskei.superagent.sdk.core;

import java.util.Map;
import java.util.Set;

public final class DefaultRuntimeAccessPolicy implements RuntimeAccessPolicy {
    public static final String ADMIN_ROLE = "super-agent:admin";
    public static final String AUTO_APPROVED_ROLE = "super-agent:auto-approved";
    public static final String READ_ONLY_ROLE = "super-agent:read-only";
    public static final String APPROVER_ROLE = "super-agent:approver";
    public static final String RESOURCE_APPROVER_PREFIX = "super-agent:resource-approver:";
    public static final String AGENT_ROLE_PREFIX = "super-agent:agent:";

    @Override
    public String maximumAuthorizationMode(Actor actor) {
        if (!authenticated(actor)) return "read-only";
        if (isSystem(actor) || actor.roles().contains(ADMIN_ROLE)) return "auto-approved";
        if (actor.roles().contains(READ_ONLY_ROLE)) return "read-only";
        if (actor.roles().contains(AUTO_APPROVED_ROLE)) return "auto-approved";
        return "controlled";
    }

    @Override
    public boolean canEnterAgent(Actor actor, String agentId) {
        if (!authenticated(actor) || agentId == null || agentId.isBlank()) return false;
        return isSystem(actor)
                || actor.roles().contains(ADMIN_ROLE)
                || actor.roles().contains(AGENT_ROLE_PREFIX + "*")
                || actor.roles().contains(AGENT_ROLE_PREFIX + agentId);
    }

    @Override
    public PermissionEffect resourceEffect(Actor actor, String agentId, String toolName,
                                           Map<String, Object> arguments, Map<String, Object> runContext) {
        return authenticated(actor) ? PermissionEffect.ALLOW : PermissionEffect.DENY;
    }

    @Override
    public ApprovalDecision canApprove(Actor approver, Approval approval, Run run) {
        if (!authenticated(approver) || approver.userId() == null || approver.userId().isBlank()) {
            return ApprovalDecision.deny("Approver must be an authenticated user");
        }
        if (run == null || run.request() == null || !sameTenant(approver, run.request().actor())) {
            return ApprovalDecision.deny("Approval belongs to another tenant");
        }
        if (isSystem(approver) || approver.roles().contains(ADMIN_ROLE)) {
            return ApprovalDecision.allow();
        }
        boolean toolApprover = approver.roles().contains(APPROVER_ROLE)
                || approver.roles().contains("super-agent:approver:*")
                || approval != null && approver.roles().contains("super-agent:approver:" + approval.toolName());
        boolean resourceApprover = approval != null && hasResourceRole(approver, approval.resourceType(), approval.resourceId());
        if (!toolApprover) return ApprovalDecision.deny("Missing tool approval role");
        if (!resourceApprover) return ApprovalDecision.deny("Missing resource approval role");
        return ApprovalDecision.allow();
    }

    private static boolean hasResourceRole(Actor approver, String type, String id) {
        if (type == null || type.isBlank() || id == null || id.isBlank()) return false;
        Set<String> roles = approver.roles();
        return roles.contains(RESOURCE_APPROVER_PREFIX + "*")
                || roles.contains(RESOURCE_APPROVER_PREFIX + type + ":*")
                || roles.contains(RESOURCE_APPROVER_PREFIX + type + ":" + id);
    }

    private static boolean authenticated(Actor actor) {
        return actor != null && actor.tenantId() != null && !actor.tenantId().isBlank();
    }

    private static boolean sameTenant(Actor left, Actor right) {
        return authenticated(left) && right != null && left.tenantId().equals(right.tenantId());
    }

    private static boolean isSystem(Actor actor) {
        return "system".equals(actor.tenantId()) && "system".equals(actor.serviceId());
    }
}
