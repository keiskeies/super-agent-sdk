package top.keiskei.superagent.sdk.core;

import java.util.Set;

public record Actor(String tenantId, String userId, Set<String> roles, String serviceId) {
    public Actor {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public static Actor system() {
        return new Actor("system", "system", Set.of("admin"), "system");
    }
}
