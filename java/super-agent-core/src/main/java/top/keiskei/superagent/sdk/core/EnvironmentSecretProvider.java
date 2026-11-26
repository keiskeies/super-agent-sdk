package top.keiskei.superagent.sdk.core;

import java.util.Map;

public class EnvironmentSecretProvider implements SecretProvider {
    private final Map<String, String> environment;

    public EnvironmentSecretProvider() { this(System.getenv()); }

    public EnvironmentSecretProvider(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    @Override
    public String resolve(SdkConfig.SecretRef ref) {
        if (ref == null || ref.getKey() == null || ref.getKey().isBlank()) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Secret reference requires a key");
        }
        if (!"env".equals(ref.getProvider())) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Secret provider not available: " + ref.getProvider());
        }
        if (ref.getVersion() != null && !ref.getVersion().isBlank()) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Environment secrets do not support versions");
        }
        String value = environment.get(ref.getKey());
        if (value == null || value.isBlank()) throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Missing environment secret: " + ref.getKey());
        return value;
    }
}
