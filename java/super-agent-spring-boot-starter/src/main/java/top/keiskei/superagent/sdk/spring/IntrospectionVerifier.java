package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.OutboundHttpClient;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Validates opaque access tokens by calling the host's introspection endpoint.
 */
final class IntrospectionVerifier {
    private static final int CLEANUP_THRESHOLD = 10_000;

    private final SdkConfig.VerifyConfig config;
    private final SdkConfig.ClaimsMapping claims;
    private final List<String> defaultRoles;
    private final ObjectMapper mapper;
    private final OutboundHttpClient http;
    private final SecretProvider secrets;
    private final Duration cacheTtl;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    IntrospectionVerifier(SdkConfig.VerifyConfig config, SdkConfig.ClaimsMapping claims, List<String> defaultRoles,
                          ObjectMapper mapper, OutboundHttpClient http, SecretProvider secrets) {
        this.config = config;
        this.claims = claims;
        this.defaultRoles = defaultRoles == null ? List.of() : List.copyOf(defaultRoles);
        this.mapper = mapper;
        this.http = http;
        this.secrets = secrets;
        this.cacheTtl = Durations.parse(config.getIntrospectionCacheTtl());
    }

    Actor verify(String token) {
        String key = hash(token);
        long now = System.nanoTime();
        Cached cached = cache.get(key);
        if (cached != null && cached.expiresAtNanos > now) return cached.actor;
        Actor actor = introspect(token);
        long ttl = Math.max(Duration.ofSeconds(1).toNanos(), cacheTtl.toNanos());
        cache.put(key, new Cached(actor, now + ttl));
        if (cache.size() > CLEANUP_THRESHOLD) {
            long cutoff = now;
            cache.entrySet().removeIf(entry -> entry.getValue().expiresAtNanos <= cutoff);
        }
        return actor;
    }

    private Actor introspect(String token) {
        try {
            String form = "token=" + URLEncoder.encode(token, StandardCharsets.UTF_8)
                    + "&token_type_hint=access_token";
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            headers.put("Accept", "application/json");
            headers.put("Content-Type", "application/x-www-form-urlencoded");
            String authorization = basicAuthorization();
            if (authorization != null) headers.put("Authorization", authorization);
            OutboundHttpClient.OutboundResponse response = http.send(new OutboundHttpClient.OutboundRequest(
                    URI.create(config.getIntrospectionUri()), "POST", headers,
                    form.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(10),
                    "application/x-www-form-urlencoded"));
            if (response.statusCode() != 200) throw failed("Token introspection failed");
            Map<String, Object> body;
            try (InputStream stream = response.body()) {
                body = mapper.readValue(stream, new TypeReference<Map<String, Object>>() { });
            }
            Object active = body.get("active");
            if (!(active instanceof Boolean value) || !value) throw failed("Token is not active");
            return TokenClaims.actor(body, claims, defaultRoles, "introspection");
        } catch (SuperAgentException error) {
            throw error;
        } catch (Exception error) {
            throw failed("Token introspection failed");
        }
    }

    private String basicAuthorization() {
        SdkConfig.SecretRef id = config.getIntrospectionClientId();
        SdkConfig.SecretRef secret = config.getIntrospectionClientSecret();
        if (id == null && secret == null) return null;
        if (id == null || secret == null) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                    "introspection client id and secret must be configured together");
        }
        String credential = secrets.resolve(id) + ":" + secrets.resolve(secret);
        return "Basic " + Base64.getEncoder().encodeToString(credential.getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw failed("Unable to hash token");
        }
    }

    private static SuperAgentException failed(String message) {
        return new SuperAgentException(ErrorCode.AUTH_FAILED, message);
    }

    private record Cached(Actor actor, long expiresAtNanos) { }
}