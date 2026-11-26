package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactDownloadServiceTest {
    private static final String KEY = "0123456789abcdef0123456789abcdef";
    private static final SecretProvider SECRETS = reference -> KEY;

    @Test
    void signedUrlsArePortableAcrossInstancesUsingTheSameKey() {
        SdkConfig config = config(KEY, true);
        ArtifactDownloadService first = new ArtifactDownloadService(config, SECRETS);
        ArtifactDownloadService second = new ArtifactDownloadService(config, SECRETS);
        ArtifactDownloadService.DownloadGrant grant = first.issue("artifact-1");
        URI uri = URI.create(grant.url());
        String signature = query(uri, "signature");
        long expires = Long.parseLong(query(uri, "expires"));

        assertThat(uri.getPath()).isEqualTo("/api/super-agent/v1/artifacts/artifact-1/download");
        second.verify("artifact-1", expires, signature);
        assertThatThrownBy(() -> second.verify("artifact-2", expires, signature))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
        assertThatThrownBy(() -> second.verify("artifact-1", expires, signature + "x"))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
        assertThatThrownBy(() -> second.verify("artifact-1", Instant.now().minusSeconds(1).getEpochSecond(), signature))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TOKEN_EXPIRED);
    }

    @Test
    void rejectsWeakOrEmptyConfiguredKeys() {
        assertThatThrownBy(() -> new ArtifactDownloadService(config("short", true), reference -> "short"))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        assertThatThrownBy(() -> new ArtifactDownloadService(config(KEY, true), reference -> ""))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_REFERENCE_NOT_FOUND);
    }

    @Test
    void ephemeralKeysDoNotAccidentallyShareTrustAcrossInstances() {
        ArtifactDownloadService first = new ArtifactDownloadService(config(null, false), SECRETS);
        ArtifactDownloadService second = new ArtifactDownloadService(config(null, false), SECRETS);
        URI uri = URI.create(first.issue("artifact-1").url());
        assertThatThrownBy(() -> second.verify("artifact-1", Long.parseLong(query(uri, "expires")), query(uri, "signature")))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
    }

    private static SdkConfig config(String key, boolean configured) {
        SdkConfig config = new SdkConfig();
        if (configured) {
            SdkConfig.SecretRef reference = new SdkConfig.SecretRef();
            reference.setProvider("test");
            reference.setKey(key);
            config.getApi().getWeb().setArtifactSigningKey(reference);
        }
        return config;
    }

    private static String query(URI uri, String name) {
        for (String pair : uri.getQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts[0].equals(name)) return parts[1];
        }
        throw new AssertionError("Missing query parameter " + name);
    }
}
