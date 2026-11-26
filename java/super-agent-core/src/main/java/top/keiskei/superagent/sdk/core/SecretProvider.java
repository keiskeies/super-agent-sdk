package top.keiskei.superagent.sdk.core;

public interface SecretProvider {
    String resolve(SdkConfig.SecretRef ref);
}
