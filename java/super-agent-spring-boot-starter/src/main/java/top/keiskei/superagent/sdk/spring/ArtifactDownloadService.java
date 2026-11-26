package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

public final class ArtifactDownloadService {
    private final byte[] key;
    private final String basePath;
    private final long ttlSeconds;

    public ArtifactDownloadService(SdkConfig config, SecretProvider secrets) {
        SdkConfig.WebConfig web = config.getApi().getWeb();
        this.basePath = config.getApi().getBasePath().replaceAll("/+$", "");
        this.ttlSeconds = Durations.parse(web.getArtifactUrlTtl()).toSeconds();
        String resolved = web.getArtifactSigningKey() == null ? null : secrets.resolve(web.getArtifactSigningKey());
        if (web.getArtifactSigningKey() != null && (resolved == null || resolved.isBlank())) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                    "api.web.artifact-signing-key resolved to an empty value");
        }
        if (resolved != null && resolved.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                    "api.web.artifact-signing-key must contain at least 32 bytes");
        }
        if (resolved == null) {
            this.key = new byte[32];
            new SecureRandom().nextBytes(this.key);
        } else {
            this.key = resolved.getBytes(StandardCharsets.UTF_8);
        }
    }

    public DownloadGrant issue(String artifactId) {
        if (artifactId == null || !artifactId.matches("[A-Za-z0-9_-]{1,255}")) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Invalid artifact id");
        }
        long expires = Instant.now().plusSeconds(ttlSeconds).getEpochSecond();
        String signature = sign(artifactId + "\n" + expires);
        String url = basePath + "/v1/artifacts/" + artifactId + "/download?expires=" + expires
                + "&signature=" + signature;
        return new DownloadGrant(url, Instant.ofEpochSecond(expires));
    }

    public void verify(String artifactId, long expires, String signature) {
        if (expires <= Instant.now().getEpochSecond()) {
            throw new SuperAgentException(ErrorCode.TOKEN_EXPIRED, "Artifact download URL has expired");
        }
        if (signature == null || signature.length() > 128) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid artifact download signature");
        }
        String expected = sign(artifactId + "\n" + expires);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII))) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid artifact download signature");
        }
    }

    private String sign(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    public record DownloadGrant(String url, Instant expiresAt) { }
}
