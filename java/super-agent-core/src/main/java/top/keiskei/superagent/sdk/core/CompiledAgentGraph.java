package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record CompiledAgentGraph(
        String name,
        String entryAgent,
        String configFingerprint,
        Map<String, CompiledAgent> agents,
        Map<String, CompiledModel> models,
        Map<String, SdkConfig.PowerConfig> powers,
        Map<String, SdkConfig.AuthorizationMode> authorizationModes,
        String defaultModel,
        String defaultThinking,
        String defaultAuthorizationMode,
        boolean allowAuthorizationOverride,
        SdkConfig.RuntimeConfig runtime,
        SdkConfig.SecurityConfig security,
        Map<String, SdkConfig.SkillConfig> skills,
        Map<String, SdkConfig.McpConfig> mcps,
        SdkConfig.FailoverConfig failover
) {
    public CompiledAgentGraph {
        agents = Map.copyOf(agents);
        models = Map.copyOf(models);
        powers = Map.copyOf(powers);
        authorizationModes = authorizationModes == null ? Map.of() : Map.copyOf(authorizationModes);
        skills = skills == null ? Map.of() : Map.copyOf(skills);
        mcps = mcps == null ? Map.of() : Map.copyOf(mcps);
        failover = failover == null ? new SdkConfig.FailoverConfig() : failover;
    }

    public CompiledAgentGraph(String name, String entryAgent, String configFingerprint,
                              Map<String, CompiledAgent> agents, Map<String, CompiledModel> models,
                              Map<String, SdkConfig.PowerConfig> powers,
                              Map<String, SdkConfig.AuthorizationMode> authorizationModes,
                              String defaultModel, String defaultThinking, String defaultAuthorizationMode,
                              boolean allowAuthorizationOverride, SdkConfig.RuntimeConfig runtime,
                              SdkConfig.SecurityConfig security) {
        this(name, entryAgent, configFingerprint, agents, models, powers, authorizationModes,
                defaultModel, defaultThinking, defaultAuthorizationMode, allowAuthorizationOverride,
                runtime, security, Map.of(), Map.of(), new SdkConfig.FailoverConfig());
    }
}
