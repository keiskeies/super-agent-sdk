package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Approval;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.Session;

public final class DefaultObjectAccessPolicy implements ObjectAccessPolicy {
    public static final String ADMIN_ROLE = "super-agent:admin";
    public static final String APPROVER_ROLE = "super-agent:approver";

    private final RuntimeAccessPolicy runtimeAccessPolicy;

    public DefaultObjectAccessPolicy() {
        this(new DefaultRuntimeAccessPolicy());
    }

    public DefaultObjectAccessPolicy(RuntimeAccessPolicy runtimeAccessPolicy) {
        this.runtimeAccessPolicy = runtimeAccessPolicy;
    }

    @Override
    public boolean canAccess(Actor actor, Session session) {
        return sameTenant(actor, session.actor()) && (hasRole(actor, ADMIN_ROLE) || isOwner(actor, session.actor()));
    }

    @Override
    public boolean canAccess(Actor actor, Run run) {
        return sameTenant(actor, run.request().actor()) && (hasRole(actor, ADMIN_ROLE) || isOwner(actor, run.request().actor()));
    }

    @Override
    public boolean canAccess(Actor actor, Approval approval, Run run) {
        return sameTenant(actor, run.request().actor())
                && (hasRole(actor, ADMIN_ROLE) || isOwner(actor, run.request().actor()) || isToolApprover(actor, approval));
    }

    @Override
    public boolean canDecide(Actor actor, Approval approval, Run run) {
        return sameTenant(actor, run.request().actor())
                && runtimeAccessPolicy.canApprove(actor, approval, run).allowed();
    }

    @Override
    public boolean canAccessDiagnostics(Actor actor) {
        return actor != null && actor.tenantId() != null && !actor.tenantId().isBlank() && hasRole(actor, ADMIN_ROLE);
    }

    private boolean sameTenant(Actor actor, Actor owner) {
        return actor != null && owner != null && actor.tenantId() != null && !actor.tenantId().isBlank()
                && actor.tenantId().equals(owner.tenantId());
    }

    private boolean isOwner(Actor actor, Actor owner) {
        if (actor.userId() != null || owner.userId() != null) {
            return actor.userId() != null && actor.userId().equals(owner.userId());
        }
        return actor.serviceId() != null && actor.serviceId().equals(owner.serviceId());
    }

    private boolean isToolApprover(Actor actor, Approval approval) {
        return actor.roles().contains(APPROVER_ROLE)
                || actor.roles().contains("super-agent:approver:*")
                || approval != null && actor.roles().contains("super-agent:approver:" + approval.toolName());
    }

    private boolean hasRole(Actor actor, String role) {
        return actor.roles().contains(role);
    }
}
