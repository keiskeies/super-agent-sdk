package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class EmbedSessionService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SuperAgentProperties properties;
    private final EmbedCredentialStore store;

    public EmbedSessionService(SuperAgentProperties properties, EmbedCredentialStore store) {
        this.properties = properties;
        this.store = store;
    }

    public EmbedSession issue(Actor actor, String origin, String entryAgent, Map<String, Object> context,
                              String sessionId, String chatUrl) {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.WebConfig web = config.getApi().getWeb();
        if (!web.isEnabled()) throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Web Chat is disabled");
        if (actor == null || actor.tenantId() == null || actor.tenantId().isBlank()
                || actor.userId() == null || actor.userId().isBlank()) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "A trusted actor is required");
        }
        if (entryAgent == null || entryAgent.isBlank() || entryAgent.length() > 255
                || context == null || context.size() > 64
                || (sessionId != null && (sessionId.isBlank() || sessionId.length() > 255))
                || context.entrySet().stream().anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Invalid embed binding");
        }
        Map<String, Object> boundContext = immutableContext(context, 0);
        String parentOrigin = normalizeOrigin(origin);
        String resolvedChatUrl = normalizeChatUrl(chatUrl);
        if (!normalizeOrigins(web.getAllowedOrigins()).contains(parentOrigin)) {
            throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Embed origin is not allowed");
        }
        String token = randomToken("sae_");
        Instant expiresAt = Instant.now().plus(Durations.parse(web.getEmbedTokenTtl()));
        store.save(new EmbedCredentialStore.EmbedCredential(hash(token),
                EmbedCredentialStore.EmbedCredential.Kind.EXCHANGE, actor, parentOrigin, entryAgent, boundContext, sessionId, expiresAt));
        return new EmbedSession(token, expiresAt, resolvedChatUrl, parentOrigin);
    }

    public EmbedAccess exchange(String token, HttpServletRequest request) {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.WebConfig web = config.getApi().getWeb();
        SdkConfig.CorsConfig cors = config.getApi().getCors();
        if (!validToken(token, "sae_")) throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid embed token");
        String requestOrigin = normalizeOrigin(request.getHeader("Origin"));
        Set<String> apiOrigins = new LinkedHashSet<>(normalizeOrigins(cors.getAllowedOrigins()));
        apiOrigins.addAll(normalizeOrigins(web.getAllowedOrigins()));
        if (!apiOrigins.contains(requestOrigin) && !requestOrigin.equals(requestOrigin(request))) {
            throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Exchange origin is not allowed");
        }
        EmbedCredentialStore.EmbedCredential credential = store.consumeExchangeToken(hash(token))
                .orElseThrow(() -> new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid or expired embed token"));
        String accessToken = randomToken("saa_");
        Instant expiresAt = Instant.now().plus(Durations.parse(web.getAccessTokenTtl()));
        store.save(new EmbedCredentialStore.EmbedCredential(hash(accessToken),
                EmbedCredentialStore.EmbedCredential.Kind.ACCESS, credential.actor(), credential.parentOrigin(),
                credential.entryAgent(), credential.context(), credential.sessionId(), expiresAt));
        return new EmbedAccess(accessToken, "Bearer", expiresAt,
                List.of(credential.parentOrigin()), credential.entryAgent(), credential.context(), credential.sessionId());
    }

    public Authentication authenticate(String token) {
        if (token == null) return null;
        if (!validToken(token, "saa_")) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid access token");
        }
        return store.findAccessToken(hash(token))
                .map(credential -> new Authentication(credential.actor(), credential.parentOrigin(),
                        credential.entryAgent(), credential.context(), credential.sessionId()))
                .orElseThrow(() -> new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid or expired access token"));
    }

    public void deleteExpired() {
        store.deleteExpired();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> immutableContext(Map<String, Object> context, int depth) {
        if (depth > 16) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context is too deep");
        Map<String, Object> copy = new java.util.LinkedHashMap<>();
        context.forEach((key, value) -> {
            if (key == null || key.isBlank() || key.length() > 255 || value == null) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Invalid embed context");
            }
            copy.put(key, immutableContextValue(value, depth + 1));
        });
        return java.util.Collections.unmodifiableMap(copy);
    }

    private static Object immutableContextValue(Object value, int depth) {
        if (depth > 16) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context is too deep");
        if (value instanceof Map<?, ?> map) {
            if (map.size() > 64) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context is too large");
            Map<String, Object> copy = new java.util.LinkedHashMap<>();
            map.forEach((key, item) -> {
                if (!(key instanceof String name) || name.isBlank() || name.length() > 255 || item == null) {
                    throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Invalid embed context");
                }
                copy.put(name, immutableContextValue(item, depth + 1));
            });
            return java.util.Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            if (list.size() > 64) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context is too large");
            return java.util.Collections.unmodifiableList(list.stream()
                    .map(item -> immutableContextValue(item, depth + 1)).toList());
        }
        if (value instanceof String text) {
            if (text.length() > 8192) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context value is too large");
            return text;
        }
        if (value instanceof Number number) {
            if (value instanceof Double doubleValue && !Double.isFinite(doubleValue)
                    || value instanceof Float floatValue && !Float.isFinite(floatValue)) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Invalid embed context number");
            }
            return number;
        }
        if (value instanceof Boolean) return value;
        throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context must contain JSON values");
    }

    private static String normalizeChatUrl(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!Set.of("http", "https").contains(scheme) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || uri.getPath() == null || uri.getPath().isEmpty()) {
                throw new IllegalArgumentException();
            }
            return uri.normalize().toString();
        } catch (Exception error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Chat URL must be an absolute HTTP(S) URL");
        }
    }

    public static String normalizeOrigin(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!Set.of("http", "https").contains(scheme) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
                throw new IllegalArgumentException();
            }
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            String authority = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            int port = uri.getPort();
            if (port != -1 && !((port == 80 && "http".equals(scheme))
                    || (port == 443 && "https".equals(scheme)))) {
                authority += ":" + port;
            }
            return scheme + "://" + authority;
        } catch (Exception error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Origin must be an exact HTTP(S) origin");
        }
    }

    private static Set<String> normalizeOrigins(List<String> origins) {
        return origins.stream().map(EmbedSessionService::normalizeOrigin)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        String host = request.getServerName();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }

    private static boolean validToken(String token, String prefix) {
        return token != null && token.startsWith(prefix) && token.length() <= 128
                && token.matches("^[A-Za-z0-9_-]+$");
    }

    private static String randomToken(String prefix) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    public record EmbedSession(String token, Instant expiresAt, String chatUrl, String allowedParentOrigin) { }

    public record EmbedAccess(String accessToken, String tokenType, Instant expiresAt,
                              List<String> allowedParentOrigins, String entryAgent,
                              Map<String, Object> context, String activeSessionId) { }

    public record Authentication(Actor actor, String parentOrigin, String entryAgent,
                                 Map<String, Object> context, String sessionId) { }
}
