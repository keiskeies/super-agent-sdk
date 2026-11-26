package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;

public interface ActorResolver {
    Actor resolve(jakarta.servlet.http.HttpServletRequest request);
}
