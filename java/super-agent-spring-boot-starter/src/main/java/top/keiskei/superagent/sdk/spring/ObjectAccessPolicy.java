package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Approval;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.Session;

public interface ObjectAccessPolicy {
    boolean canAccess(Actor actor, Session session);

    boolean canAccess(Actor actor, Run run);

    boolean canAccess(Actor actor, Approval approval, Run run);

    boolean canDecide(Actor actor, Approval approval, Run run);

    boolean canAccessDiagnostics(Actor actor);
}
