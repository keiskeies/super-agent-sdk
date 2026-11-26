package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ErrorCode;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;

/**
 * Issues and verifies the signed visitor cookie used by anonymous mode.
 */
final class AnonymousVisitorService {
    private static final Logger LOG = LoggerFactory.getLogger(AnonymousVisitorService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PREFIX = "v1";

    private final SuperAgentProperties properties;
    private final SecretProvider secrets;
    private volatile byte[] signingKey;

    AnonymousVisitorService(SuperAgentProperties properties, SecretProvider secrets) {
        this.properties = properties;
        this.secrets = secrets;
    }

    String resolve(HttpServletRequest request, HttpServletResponse response) {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.AnonymousConfig anonymous = config.getIntegration().getServer().getAnonymous();
        String name = anonymous.getVisitorCookie();
        String current = cookie(request, name);
        String verified = verify(current);
        if (verified != null) return verified;
        String visitorId = randomId();
        String value = sign(visitorId);
        response.addHeader("Set-Cookie", cookieHeader(name, value, anonymous, request));
        return visitorId;
    }

    String resolveWithoutResponse(HttpServletRequest request) {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.AnonymousConfig anonymous = config.getIntegration().getServer().getAnonymous();
        String verified = verify(cookie(request, anonymous.getVisitorCookie()));
        if (verified != null) return verified;
        return randomId();
    }

    private String sign(String visitorId) {
        byte[] key = key();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] signature = mac.doFinal(visitorId.getBytes(StandardCharsets.UTF_8));
            return PREFIX + "." + visitorId + "."
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        } catch (Exception error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Unable to sign anonymous visitor id");
        }
    }

    private String verify(String value) {
        if (value == null || value.isBlank()) return null;
        String[] parts = value.split("\\.", -1);
        if (parts.length != 3 || !PREFIX.equals(parts[0]) || parts[1].isBlank()) return null;
        if (!parts[1].matches("^[A-Za-z0-9_-]{16,128}$")) return null;
        String expected = sign(parts[1]);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8)) ? parts[1] : null;
    }

    private byte[] key() {
        byte[] existing = signingKey;
        if (existing != null) return existing;
        synchronized (this) {
            if (signingKey != null) return signingKey;
            SdkConfig.AnonymousConfig anonymous = properties.effectiveConfig().getIntegration()
                    .getServer().getAnonymous();
            if (anonymous.getVisitorSecret() != null) {
                signingKey = secrets.resolve(anonymous.getVisitorSecret()).getBytes(StandardCharsets.UTF_8);
            } else {
                byte[] generated = new byte[32];
                RANDOM.nextBytes(generated);
                signingKey = generated;
                LOG.warn("integration.server.anonymous.visitor-secret is not configured; "
                        + "anonymous visitor ids will not survive a restart");
            }
            return signingKey;
        }
    }

    private static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) return cookie.getValue();
        }
        return null;
    }

    private static String cookieHeader(String name, String value, SdkConfig.AnonymousConfig anonymous,
                                       HttpServletRequest request) {
        Duration ttl = Durations.parse(anonymous.getVisitorCookieTtl());
        StringBuilder header = new StringBuilder()
                .append(name).append('=').append(value)
                .append("; Path=/; Max-Age=").append(Math.max(0, ttl.toSeconds()))
                .append("; HttpOnly; SameSite=Lax");
        if (request.isSecure()) header.append("; Secure");
        return header.toString();
    }

    private static String randomId() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format("%02x", item));
        return value.toString();
    }
}