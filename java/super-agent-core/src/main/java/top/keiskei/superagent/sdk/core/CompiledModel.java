package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.util.Map;

public record CompiledModel(
        String alias,
        String provider,
        String source,
        String id,
        String baseUrl,
        SdkConfig.SecretRef apiKey,
        String providerBean,
        Map<String, Object> sampling,
        ModelCapabilities capabilities,
        Duration connectTimeout,
        Duration readTimeout
) {
    public CompiledModel(String alias, String provider, String source, String id, String baseUrl,
                         SdkConfig.SecretRef apiKey, String providerBean, Map<String, Object> sampling,
                         ModelCapabilities capabilities) {
        this(alias, provider, source, id, baseUrl, apiKey, providerBean, sampling, capabilities,
                Duration.ofSeconds(10), Duration.ofSeconds(120));
    }
}
