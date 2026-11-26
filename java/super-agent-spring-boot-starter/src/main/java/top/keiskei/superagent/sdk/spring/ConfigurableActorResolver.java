package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.OutboundHttpClient;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Method;
import java.security.Principal;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Actor resolution driven by {@code super-agent.integration.server.auth}.
 *
 * <p>This resolver is fail-closed: when no trusted authentication is configured
 * and anonymous mode is disabled, requests are rejected instead of falling back
 * to client-supplied identity headers.</p>
 */
final class ConfigurableActorResolver implements ActorResolver {
    private final SuperAgentProperties properties;
    private final EmbedSessionService embedSessions;
    private final AnonymousVisitorService visitors;
    private final ApplicationContext context;
    private final ObjectMapper mapper;
    private final ObjectProvider<OutboundHttpClient> http;
    private final SecretProvider secrets;
    private volatile JwtVerifier jwtVerifier;
    private volatile IntrospectionVerifier introspectionVerifier;

    ConfigurableActorResolver(SuperAgentProperties properties, EmbedSessionService embedSessions,
                              AnonymousVisitorService visitors, ApplicationContext context,
                              ObjectMapper mapper, ObjectProvider<OutboundHttpClient> http, SecretProvider secrets) {
        this.properties = properties;
        this.embedSessions = embedSessions;
        this.visitors = visitors;
        this.context = context;
        this.mapper = mapper;
        this.http = http;
        this.secrets = secrets;
    }

    @Override
    public Actor resolve(HttpServletRequest request) {
        SdkConfig config = properties.effectiveConfig();
        if (!HostIntegrationSupport.enabled(config)) {
            throw authFailed("Host integration is disabled; configure a trusted ActorResolver");
        }
        SdkConfig.ServerAuthConfig auth = config.getIntegration().getServer().getAuth();
        String type = lower(auth.getVerify().getType());
        return switch (type) {
            case "none" -> anonymousOrThrow(request, config);
            case "session" -> session(request, config, auth);
            case "embed" -> embed(request, auth);
            case "custom" -> custom(request, auth);
            case "jwt" -> jwt(request, config, auth);
            case "introspection" -> introspection(request, config, auth);
            default -> throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                    "Unsupported integration.server.auth.verify.type: " + auth.getVerify().getType());
        };
    }

    private Actor embed(HttpServletRequest request, SdkConfig.ServerAuthConfig auth) {
        String token = extractToken(request, auth.getToken());
        if (token == null || token.isBlank()) {
            throw authFailed("Embed authentication requires a bearer token");
        }
        EmbedSessionService.Authentication authentication = embedSessions.authenticate(token);
        if (authentication == null) throw authFailed("Invalid embed access token");
        return authentication.actor();
    }

    private Actor session(HttpServletRequest request, SdkConfig config, SdkConfig.ServerAuthConfig auth) {
        Principal principal = request.getUserPrincipal();
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            return anonymousOrThrow(request, config);
        }
        Set<String> roles = new LinkedHashSet<>(auth.getDefaultRoles());
        if (auth.getSession().isUseAuthorities()) roles.addAll(authorities(principal));
        String tenant = auth.getSession().getTenantId();
        if (tenant == null || tenant.isBlank()) tenant = "default";
        return new Actor(tenant, principal.getName(), roles, "session");
    }

    private Actor jwt(HttpServletRequest request, SdkConfig config, SdkConfig.ServerAuthConfig auth) {
        String token = extractToken(request, auth.getToken());
        if (token == null || token.isBlank()) return anonymousOrThrow(request, config);
        JwtVerifier verifier = jwtVerifier;
        if (verifier == null) {
            synchronized (this) {
                if (jwtVerifier == null) {
                    jwtVerifier = new JwtVerifier(auth.getVerify(), auth.getClaims(), auth.getDefaultRoles(), http.getObject());
                }
                verifier = jwtVerifier;
            }
        }
        return verifier.verify(token);
    }

    private Actor introspection(HttpServletRequest request, SdkConfig config, SdkConfig.ServerAuthConfig auth) {
        String token = extractToken(request, auth.getToken());
        if (token == null || token.isBlank()) return anonymousOrThrow(request, config);
        IntrospectionVerifier verifier = introspectionVerifier;
        if (verifier == null) {
            synchronized (this) {
                if (introspectionVerifier == null) {
                    introspectionVerifier = new IntrospectionVerifier(auth.getVerify(), auth.getClaims(),
                            auth.getDefaultRoles(), mapper, http.getObject(), secrets);
                }
                verifier = introspectionVerifier;
            }
        }
        return verifier.verify(token);
    }

    private Actor custom(HttpServletRequest request, SdkConfig.ServerAuthConfig auth) {
        String beanName = auth.getVerify().getBean();
        if (beanName == null || beanName.isBlank()) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                    "integration.server.auth.verify.bean is required for custom verification");
        }
        ActorResolver delegate;
        try {
            delegate = context.getBean(beanName, ActorResolver.class);
        } catch (RuntimeException error) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                    "ActorResolver bean not found: " + beanName);
        }
        if (delegate == this) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                    "integration.server.auth.verify.bean must not reference the default resolver");
        }
        return delegate.resolve(request);
    }

    private Actor anonymousOrThrow(HttpServletRequest request, SdkConfig config) {
        SdkConfig.AnonymousConfig anonymous = config.getIntegration().getServer().getAnonymous();
        if (!anonymous.isEnabled()) {
            throw authFailed("Authentication is required");
        }
        Object attribute = request.getAttribute(HostIntegrationSupport.VISITOR_ATTRIBUTE);
        String visitorId = attribute instanceof String value && !value.isBlank()
                ? value : visitors.resolveWithoutResponse(request);
        return HostIntegrationSupport.anonymousActor(visitorId, anonymous);
    }

    static String extractToken(HttpServletRequest request, SdkConfig.TokenExtraction extraction) {
        if (extraction == null) return null;
        String location = lower(extraction.getIn());
        String name = extraction.getName();
        if (name == null || name.isBlank()) return null;
        String value = switch (location) {
            case "header" -> request.getHeader(name);
            case "query" -> request.getParameter(name);
            case "cookie" -> cookie(request, name);
            default -> null;
        };
        if (value == null || value.isBlank()) return null;
        String prefix = extraction.getPrefix();
        if (prefix != null && !prefix.isEmpty()) {
            if (!value.regionMatches(true, 0, prefix, 0, prefix.length())) return null;
            value = value.substring(prefix.length()).trim();
        }
        return value.isBlank() ? null : value;
    }

    private static Set<String> authorities(Principal principal) {
        Set<String> roles = new LinkedHashSet<>();
        try {
            Method method = principal.getClass().getMethod("getAuthorities");
            Object result = method.invoke(principal);
            if (result instanceof Collection<?> collection) {
                for (Object item : collection) {
                    if (item == null) continue;
                    try {
                        Method authority = item.getClass().getMethod("getAuthority");
                        Object value = authority.invoke(item);
                        if (value != null && !String.valueOf(value).isBlank()) roles.add(String.valueOf(value));
                    } catch (ReflectiveOperationException ignored) {
                        roles.add(String.valueOf(item));
                    }
                }
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return roles;
    }

    private static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) return cookie.getValue();
        }
        return null;
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static SuperAgentException authFailed(String message) {
        return new SuperAgentException(ErrorCode.AUTH_FAILED, message);
    }
}