package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.OutboundHttpClient;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verifies signed JWTs against a remote JWK set and maps claims to an Actor.
 */
final class JwtVerifier {
    interface JwkFetcher {
        JWKSet fetch(URI uri) throws Exception;
    }

    private static final Set<String> SUPPORTED_ALGORITHMS = Set.of("RS256", "RS384", "RS512", "ES256", "ES384",
            "ES512", "PS256", "PS384", "PS512", "HS256", "HS384", "HS512");

    private final SdkConfig.VerifyConfig config;
    private final SdkConfig.ClaimsMapping claims;
    private final List<String> defaultRoles;
    private final JwkFetcher fetcher;
    private final Set<String> algorithms;
    private final Duration clockSkew;
    private final Duration cacheTtl;

    private volatile JWKSet jwkSet;
    private volatile long fetchedAtNanos;
    private volatile long lastRefreshNanos;

    JwtVerifier(SdkConfig.VerifyConfig config, SdkConfig.ClaimsMapping claims, List<String> defaultRoles,
                OutboundHttpClient http) {
        this(config, claims, defaultRoles, remoteFetcher(http));
    }

    JwtVerifier(SdkConfig.VerifyConfig config, SdkConfig.ClaimsMapping claims, List<String> defaultRoles,
                JwkFetcher fetcher) {
        this.config = config;
        this.claims = claims;
        this.defaultRoles = defaultRoles == null ? List.of() : List.copyOf(defaultRoles);
        this.fetcher = fetcher;
        this.algorithms = new LinkedHashSet<>(config.getAlgorithms());
        if (algorithms.isEmpty()) algorithms.add("RS256");
        for (String algorithm : algorithms) {
            if (!SUPPORTED_ALGORITHMS.contains(algorithm)) {
                throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                        "Unsupported JWT algorithm: " + algorithm);
            }
        }
        this.clockSkew = Durations.parse(config.getClockSkew());
        this.cacheTtl = Durations.parse(config.getJwksCacheTtl());
    }

    Actor verify(String token) {
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(token);
        } catch (Exception error) {
            throw failed("Token is not a valid signed JWT");
        }
        String algorithm = jwt.getHeader().getAlgorithm() == null ? "" : jwt.getHeader().getAlgorithm().getName();
        if (!algorithms.contains(algorithm)) throw failed("JWT algorithm is not allowed: " + algorithm);
        if (!verifySignature(jwt, algorithm)) throw failed("JWT signature verification failed");
        JWTClaimsSet claimsSet;
        try {
            claimsSet = jwt.getJWTClaimsSet();
        } catch (Exception error) {
            throw failed("JWT claims cannot be parsed");
        }
        validateTimes(claimsSet);
        validateIssuer(claimsSet);
        validateAudience(claimsSet);
        Map<String, Object> values = claimsSet.getClaims();
        return TokenClaims.actor(values, claims, defaultRoles, "jwt");
    }

    private boolean verifySignature(SignedJWT jwt, String algorithm) {
        String keyId = jwt.getHeader().getKeyID();
        List<JWK> candidates = candidates(keyId);
        for (JWK candidate : candidates) {
            if (!algorithmCompatible(algorithm, candidate)) continue;
            try {
                JWSVerifier verifier = verifier(candidate);
                if (jwt.verify(verifier)) return true;
            } catch (Exception ignored) {
            }
        }
        if (keyId != null) {
            candidates = candidatesAfterRefresh(keyId);
            for (JWK candidate : candidates) {
                if (!algorithmCompatible(algorithm, candidate)) continue;
                try {
                    if (jwt.verify(verifier(candidate))) return true;
                } catch (Exception ignored) {
                }
            }
        }
        return false;
    }

    private List<JWK> candidates(String keyId) {
        JWKSet set = jwks();
        if (keyId != null) {
            JWK key = set.getKeyByKeyId(keyId);
            return key == null ? List.of() : List.of(key);
        }
        return new ArrayList<>(set.getKeys());
    }

    private List<JWK> candidatesAfterRefresh(String keyId) {
        long now = System.nanoTime();
        if (now - lastRefreshNanos < Duration.ofSeconds(30).toNanos()) return List.of();
        synchronized (this) {
            if (now - lastRefreshNanos < Duration.ofSeconds(30).toNanos()) return List.of();
            lastRefreshNanos = now;
            jwkSet = null;
        }
        JWK key = jwks().getKeyByKeyId(keyId);
        return key == null ? List.of() : List.of(key);
    }

    private JWKSet jwks() {
        JWKSet current = jwkSet;
        long now = System.nanoTime();
        if (current != null && now - fetchedAtNanos < cacheTtl.toNanos()) return current;
        synchronized (this) {
            if (jwkSet != null && System.nanoTime() - fetchedAtNanos < cacheTtl.toNanos()) return jwkSet;
            try {
                jwkSet = fetcher.fetch(URI.create(config.getJwkSetUri()));
                fetchedAtNanos = System.nanoTime();
                return jwkSet;
            } catch (Exception error) {
                if (current != null) return current;
                throw failed("Unable to load JWK set");
            }
        }
    }

    private static JWSVerifier verifier(JWK key) throws Exception {
        if (key instanceof RSAKey rsa) return new RSASSAVerifier(rsa.toRSAPublicKey());
        if (key instanceof ECKey ec) return new ECDSAVerifier(ec.toECPublicKey());
        if (key instanceof OctetSequenceKey oct) return new MACVerifier(oct.toSecretKey());
        throw new IllegalArgumentException("Unsupported JWK type");
    }

    private static boolean algorithmCompatible(String algorithm, JWK key) {
        return switch (algorithm.substring(0, 2)) {
            case "RS", "PS" -> key instanceof RSAKey;
            case "ES" -> key instanceof ECKey;
            case "HS" -> key instanceof OctetSequenceKey;
            default -> false;
        };
    }

    private void validateTimes(JWTClaimsSet claimsSet) {
        Instant now = Instant.now();
        Date expiration = claimsSet.getExpirationTime();
        if (expiration == null) throw failed("JWT is missing exp");
        if (expiration.toInstant().plus(clockSkew).isBefore(now)) throw failed("JWT is expired");
        Date notBefore = claimsSet.getNotBeforeTime();
        if (notBefore != null && notBefore.toInstant().minus(clockSkew).isAfter(now)) {
            throw failed("JWT is not valid yet");
        }
        Date issuedAt = claimsSet.getIssueTime();
        if (issuedAt != null && issuedAt.toInstant().minus(clockSkew).isAfter(now)) {
            throw failed("JWT issue time is in the future");
        }
    }

    private void validateIssuer(JWTClaimsSet claimsSet) {
        String expected = config.getIssuer();
        if (expected == null || expected.isBlank()) return;
        if (!expected.equals(claimsSet.getIssuer())) throw failed("JWT issuer is not allowed");
    }

    private void validateAudience(JWTClaimsSet claimsSet) {
        String expected = config.getAudience();
        if (expected == null || expected.isBlank()) return;
        List<String> audience = claimsSet.getAudience();
        if (audience == null || !audience.contains(expected)) throw failed("JWT audience is not allowed");
    }

    private static JwkFetcher remoteFetcher(OutboundHttpClient http) {
        return uri -> {
            OutboundHttpClient.OutboundResponse response = http.send(new OutboundHttpClient.OutboundRequest(
                    uri, "GET", Map.of("Accept", "application/json"), new byte[0], Duration.ofSeconds(10)));
            if (response.statusCode() != 200) {
                throw new SuperAgentException(ErrorCode.AUTH_FAILED, "JWK set endpoint returned an error");
            }
            try (InputStream body = response.body()) {
                return JWKSet.parse(new String(body.readAllBytes(), StandardCharsets.UTF_8));
            }
        };
    }

    private static SuperAgentException failed(String message) {
        return new SuperAgentException(ErrorCode.AUTH_FAILED, message);
    }
}