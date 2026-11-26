package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Approval;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.PermissionEffect;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RuntimeAccessPolicy;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

@Component
public class DemoResourceAccessPolicy implements RuntimeAccessPolicy {
    private static final DefaultRuntimeAccessPolicy DELEGATE = new DefaultRuntimeAccessPolicy();
    private static final Set<String> PROJECT_TOOLS = Set.of(
            "power:api-create", "power:ui-create", "power:case-list-create");

    @Override
    public String maximumAuthorizationMode(Actor actor) {
        return DELEGATE.maximumAuthorizationMode(actor);
    }

    @Override
    public boolean canEnterAgent(Actor actor, String agentId) {
        return DELEGATE.canEnterAgent(actor, agentId);
    }

    @Override
    public PermissionEffect resourceEffect(Actor actor, String agentId, String toolName,
                                           Map<String, Object> arguments, Map<String, Object> runContext) {
        PermissionEffect effect = DELEGATE.resourceEffect(actor, agentId, toolName, arguments, runContext);
        if (effect == PermissionEffect.DENY || !PROJECT_TOOLS.contains(toolName)) return effect;
        String projectId = projectId(arguments, runContext);
        if (projectId == null) return PermissionEffect.DENY;
        Set<String> roles = actor.roles();
        return roles.contains(DefaultRuntimeAccessPolicy.ADMIN_ROLE)
                || roles.contains("demo:project:*")
                || roles.contains("demo:project:" + projectId)
                ? PermissionEffect.ALLOW : PermissionEffect.DENY;
    }

    @Override
    public ApprovalDecision canApprove(Actor approver, Approval approval, Run run) {
        return DELEGATE.canApprove(approver, approval, run);
    }

    private static String projectId(Map<String, Object> arguments, Map<String, Object> runContext) {
        for (String key : new String[] {"project-id", "projectId", "project_id"}) {
            String value = text(arguments.get(key));
            if (value != null) return value;
            value = text(runContext.get(key));
            if (value != null) return value;
        }
        return null;
    }

    private static String text(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }
}
