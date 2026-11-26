package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

public class HeaderActorResolver implements ActorResolver {
    @Override
    public Actor resolve(HttpServletRequest request) {
        String tenant = request.getHeader("X-Tenant-Id");
        String user = request.getHeader("X-User-Id");
        Set<String> roles = Arrays.stream(request.getHeader("X-Roles") == null ? new String[0] : request.getHeader("X-Roles").split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).collect(Collectors.toSet());
        return new Actor(tenant == null ? "demo" : tenant, user == null ? "demo-user" : user, roles, "http");
    }
}
