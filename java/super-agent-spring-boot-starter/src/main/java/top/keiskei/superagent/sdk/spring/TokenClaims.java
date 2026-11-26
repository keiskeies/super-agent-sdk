package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class TokenClaims {
    private TokenClaims() { }

    static Actor actor(Map<String, Object> claims, SdkConfig.ClaimsMapping mapping, List<String> defaultRoles,
                       String source) {
        String userId = string(claims, mapping == null ? "sub" : mapping.getUserId());
        String tenantId = string(claims, mapping == null ? "tenant_id" : mapping.getTenantId());
        if (userId == null || userId.isBlank()) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Token does not contain a user id claim");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Token does not contain a tenant id claim");
        }
        Set<String> roles = new LinkedHashSet<>(defaultRoles == null ? List.of() : defaultRoles);
        roles.addAll(roles(value(claims, mapping == null ? "roles" : mapping.getRoles())));
        return new Actor(tenantId, userId, roles, source);
    }

    static Object value(Map<String, Object> claims, String path) {
        if (claims == null || path == null || path.isBlank()) return null;
        Object current = claims;
        for (String segment : path.split("\\.")) {
            if (segment.isBlank() || "__proto__".equals(segment) || "prototype".equals(segment)
                    || "constructor".equals(segment)) return null;
            if (!(current instanceof Map<?, ?> map)) return null;
            current = map.get(segment);
        }
        return current;
    }

    static String string(Map<String, Object> claims, String path) {
        Object value = value(claims, path);
        if (value == null) return null;
        if (value instanceof Collection<?> collection) {
            return collection.isEmpty() ? null : String.valueOf(collection.iterator().next());
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    static Set<String> roles(Object value) {
        Set<String> roles = new LinkedHashSet<>();
        if (value == null) return roles;
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                if (item != null && !String.valueOf(item).isBlank()) roles.add(String.valueOf(item).trim());
            }
            return roles;
        }
        String text = String.valueOf(value);
        for (String item : text.split("[,\\s]+")) {
            if (!item.isBlank()) roles.add(item.trim());
        }
        return roles;
    }
}