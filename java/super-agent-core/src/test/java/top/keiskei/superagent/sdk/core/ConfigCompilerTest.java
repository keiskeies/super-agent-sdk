package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigCompilerTest {
    @Test
    void compilesModelsAgentsAndPowers() {
        SdkConfig config = new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);

        assertThat(graph.entryAgent()).isEqualTo("supervisor");
        assertThat(graph.agents()).containsKeys("supervisor", "api-agent");
        assertThat(graph.models().get("fast").id()).isEqualTo("mock-fast");
        assertThat(graph.models().get("fast").capabilities().thinkingLevels()).containsExactly("off", "low");
        assertThat(graph.powers()).containsKeys("api-create", "case-list-create");
        assertThat(graph.configFingerprint()).startsWith("sha256:");
    }

    @Test
    void validatesPublicBaseUrlAndJsonInitializationFields() {
        assertInvalid(config -> config.getApi().setPublicBaseUrl("/relative"), "public-base-url");
        assertInvalid(config -> config.getApi().setPublicBaseUrl("https://user:password@example.test"), "public-base-url");
        assertInvalid(config -> config.getApi().setPublicBaseUrl("https://example.test?token=secret"), "public-base-url");
        assertInvalid(config -> config.getApi().setPublicBaseUrl("https://example.test:70000"), "public-base-url");

        SdkConfig config = valid();
        config.getApi().setPublicBaseUrl("https://example.test/root/");
        SdkConfig.ContextField field = new SdkConfig.ContextField();
        field.setId("options");
        field.setLabel("Options");
        field.setType("json");
        field.setPayloadKey("options");
        field.setDefaultValue(Map.of("enabled", true));
        config.getInitialization().setContext(List.of(field));
        assertThat(new ConfigCompiler().compile(config).configFingerprint()).startsWith("sha256:");
    }

    @Test
    void fingerprintIgnoresMapIterationOrder() {
        SdkConfig first = new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
        SdkConfig second = new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
        Map<String, SdkConfig.ModelConfig> models = new LinkedHashMap<>();
        models.put("fast", second.getModels().get("fast"));
        models.put("default", second.getModels().get("default"));
        second.setModels(models);

        assertThat(new ConfigCompiler().compile(second).configFingerprint())
                .isEqualTo(new ConfigCompiler().compile(first).configFingerprint());
    }

    @Test
    void rejectsMissingPowerPolicy() {
        SdkConfig config = new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
        config.getPowers().get("api-create").getPolicy().remove("compensation");
        assertThatThrownBy(() -> new ConfigCompiler().compile(config))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
    }

    @Test
    void rejectsInvalidModelDefinitions() {
        assertInvalid(config -> config.setSchemaVersion("1.0"), "schema-version");
        assertInvalid(config -> config.getModels().get("default").setSource("remote"), "models.default.source");
        assertInvalid(config -> config.getModels().get("default").setProvider("custom"), "provider-bean");
        assertInvalid(config -> {
            SdkConfig.ModelConfig model = config.getModels().get("default");
            model.setProvider("openai-compatible");
            model.setBaseUrl("file:///tmp/model");
        }, "base-url");
        assertInvalid(config -> {
            SdkConfig.ModelConfig model = config.getModels().get("default");
            model.setProvider("openai-compatible");
            model.setBaseUrl("https://user:password@example.test/v1");
        }, "base-url");
        assertInvalid(config -> config.getModelSelection().setDefaultModel("missing"), "Default model");
    }

    @Test
    void rejectsInvalidSecretReferences() {
        assertInvalid(config -> config.getModels().get("default").setApiKey(new SdkConfig.SecretRef()), "api-key.provider");
        assertInvalid(config -> {
            SdkConfig.SecretRef ref = new SdkConfig.SecretRef();
            ref.setProvider("env");
            config.getModels().get("default").setApiKey(ref);
        }, "api-key.key");
        assertInvalid(config -> {
            SdkConfig.SecretRef ref = new SdkConfig.SecretRef();
            ref.setProvider("env");
            ref.setKey("MODEL_API_KEY");
            ref.setVersion(" ");
            config.getModels().get("default").setApiKey(ref);
        }, "api-key.version");
    }

    @Test
    void rejectsInvalidSamplingAndCapabilities() {
        assertInvalid(config -> {
            Map<String, Object> sampling = new LinkedHashMap<>(config.getModels().get("default").getSampling());
            sampling.put("temperature", 2.1);
            config.getModels().get("default").setSampling(sampling);
        }, "temperature");
        assertInvalid(config -> {
            Map<String, Object> sampling = new LinkedHashMap<>(config.getModels().get("default").getSampling());
            sampling.put("top-p", "high");
            config.getModels().get("default").setSampling(sampling);
        }, "top-p");
        assertInvalid(config -> {
            Map<String, Object> sampling = new LinkedHashMap<>(config.getModels().get("default").getSampling());
            sampling.put("max-output-tokens", 0);
            config.getModels().get("default").setSampling(sampling);
        }, "max-output-tokens");
        assertInvalid(config -> {
            Map<String, Object> sampling = new LinkedHashMap<>(config.getModels().get("default").getSampling());
            sampling.put("top-k", 1.5);
            config.getModels().get("default").setSampling(sampling);
        }, "top-k");
        assertInvalid(config -> config.getModels().get("default").getCapabilities().put("tool-calling", "yes"), "tool-calling");
        assertInvalid(config -> config.getModels().get("default").getCapabilities().put("context-window", 0), "context-window");
        assertInvalid(config -> config.getModels().get("default").getCapabilities().put("thinking-levels", List.of("off", "off")), "thinking-levels");
        assertInvalid(config -> config.getModels().get("default").getCapabilities().put("thinking-levels", List.of("extreme")), "thinking-levels");
    }

    @Test
    void enforcesModelCapabilitiesForThinkingAndTools() {
        assertInvalid(config -> config.getModelSelection().setDefaultModel("fast"), "Default thinking level");
        assertInvalid(config -> {
            config.getModels().get("fast").getCapabilities().put("tool-calling", false);
            config.getSubagents().get("api-agent").setModel("fast");
        }, "does not support tool calling");
    }

    @Test
    void inheritsModelTimeoutsAndAllowsChildOverrides() {
        SdkConfig config = valid();
        config.getModels().get("default").setConnectTimeout("3s");
        config.getModels().get("default").setReadTimeout("45s");
        config.getModels().get("fast").setConnectTimeout("7s");

        CompiledAgentGraph graph = new ConfigCompiler().compile(config);

        assertThat(graph.models().get("default").connectTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(graph.models().get("default").readTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(graph.models().get("fast").connectTimeout()).isEqualTo(Duration.ofSeconds(7));
        assertThat(graph.models().get("fast").readTimeout()).isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    void rejectsInvalidPowerPoliciesAndHandlers() {
        assertInvalid(config -> config.getPowers().get("api-create").getPolicy().put("unknown", true), "Unknown power policy");
        assertInvalid(config -> config.getPowers().get("api-create").getPolicy().put("side-effect", "delete"), "side-effect");
        assertInvalid(config -> config.getPowers().get("api-create").getPolicy().put("idempotent", "yes"), "idempotent");
        assertInvalid(config -> {
            Map<String, Object> policy = config.getPowers().get("api-create").getPolicy();
            policy.put("idempotent", false);
            policy.put("retry", "on-transient");
        }, "requires an idempotent or read-only power");
        assertInvalid(config -> config.getPowers().get("api-create").getHandler().setType("http"), "handler.url");
        assertInvalid(config -> {
            SdkConfig.HandlerConfig handler = config.getPowers().get("api-create").getHandler();
            handler.setType("http");
            handler.setUrl("https://example.test/tool");
            handler.setMethod("TRACE");
        }, "handler.method");
        assertInvalid(config -> {
            SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
            auth.setType("bearer");
            config.getPowers().get("api-create").getHandler().setAuth(auth);
        }, "auth.credential");
    }

    @Test
    void rejectsInvalidJsonSchemaSubsetValues() {
        List<Map<String, Object>> invalidSchemas = new ArrayList<>();
        invalidSchemas.add(Map.of("enum", Map.of()));
        invalidSchemas.add(Map.of("enum", List.of()));
        invalidSchemas.add(Map.of("format", 1));
        invalidSchemas.add(Map.of("examples", Map.of()));
        invalidSchemas.add(Map.of("uniqueItems", "yes"));
        invalidSchemas.add(Map.of("pattern", 1));
        invalidSchemas.add(Map.of("pattern", "["));
        invalidSchemas.add(Map.of("type", List.of("string", "string")));
        invalidSchemas.add(Map.of("minLength", 5, "maxLength", 2));
        invalidSchemas.add(Map.of("minimum", "zero"));

        for (Map<String, Object> schema : invalidSchemas) {
            assertInvalid(config -> {
                Map<String, Object> input = new LinkedHashMap<>(config.getPowers().get("api-create").getInputSchema());
                input.putAll(schema);
                config.getPowers().get("api-create").setInputSchema(input);
            }, "input-schema");
        }
    }

    @Test
    void normalizesStringValuesProducedBySpringBootMapBinding() {
        SdkConfig config = valid();
        SdkConfig.ModelConfig model = config.getModels().get("default");
        model.setSampling(Map.of("temperature", "0.2", "max-output-tokens", "1024"));
        model.setCapabilities(Map.of("tool-calling", "true", "thinking-levels", "off,low,medium,high"));
        SdkConfig.PowerConfig power = config.getPowers().get("api-create");
        power.getPolicy().put("idempotent", "true");
        power.setInputSchema(Map.of("type", "object", "required", "project-id", "uniqueItems", "false"));

        CompiledAgentGraph graph = new ConfigCompiler().compile(config);

        assertThat(graph.models().get("default").sampling().get("temperature")).isEqualTo(new java.math.BigDecimal("0.2"));
        assertThat(graph.models().get("default").capabilities().thinkingLevels()).containsExactly("off", "low", "medium", "high");
        assertThat(graph.powers().get("api-create").getPolicy().get("idempotent")).isEqualTo(true);
        assertThat(graph.powers().get("api-create").getInputSchema().get("required")).isEqualTo(List.of("project-id"));
        assertThat(graph.powers().get("api-create").getInputSchema().get("uniqueItems")).isEqualTo(false);
    }

    @Test
    void validatesNetworkPolicyWithoutResolvingHostnames() {
        assertInvalid(config -> config.getSecurity().getNetwork().setAllowHosts(List.of("*")), "allow-hosts");
        assertInvalid(config -> config.getSecurity().getNetwork().setAllowHosts(List.of("api.example.test:443")), "allow-hosts");
        assertInvalid(config -> config.getSecurity().getNetwork().setAllowCidrs(List.of("example.test/24")), "allow-cidrs");
        assertInvalid(config -> config.getSecurity().getNetwork().setAllowCidrs(List.of("10.0.0.0/33")), "allow-cidrs");
        assertInvalid(config -> config.getSecurity().getNetwork().setAllowedPorts(List.of(0)), "allowed-ports");
        assertInvalid(config -> config.getSecurity().getNetwork().setAllowedPorts(List.of(443, 443)), "allowed-ports");
        assertInvalid(config -> config.getSecurity().getNetwork().setRedirects("sometimes"), "redirects");

        SdkConfig config = valid();
        config.getSecurity().getNetwork().setAllowHosts(List.of("*.example.test", "::1"));
        config.getSecurity().getNetwork().setAllowCidrs(List.of("10.0.0.0/8", "2001:db8::/32"));
        assertThat(new ConfigCompiler().compile(config).security().getNetwork().getAllowCidrs())
                .containsExactly("10.0.0.0/8", "2001:db8::/32");
    }

    @Test
    void rejectsEntryFlagsThatConflictWithDefaultEntryAgent() {
        assertInvalid(config -> {
            config.getAgents().put("second", new SdkConfig.AgentConfig());
            config.getAgents().get("second").setEntry(true);
        }, "Only default-entry-agent");
    }

    @Test
    void rejectsInvalidAuthorizationAndPermissionEffects() {
        assertInvalid(config -> config.getAuthorization().setDefaultMode("full-access"), "Unsupported authorization mode");
        assertInvalid(config -> {
            SdkConfig.AuthorizationMode mode = new SdkConfig.AuthorizationMode();
            config.getAuthorization().setModes(Map.of("unsupported", mode));
        }, "Unsupported authorization mode");
        assertInvalid(config -> config.getSecurity().getPermissions().setDefaultEffect("inherit"), "security.permissions.default");
        assertInvalid(config -> {
            SdkConfig.PermissionRule rule = new SdkConfig.PermissionRule();
            rule.setEffect("inherit");
            rule.getMatch().setTools(List.of("power:api-create"));
            config.getSecurity().getPermissions().setRules(List.of(rule));
        }, "security.permissions.rules.effect");
    }

    @Test
    void fingerprintDoesNotExposeSecretReferenceContents() {
        SdkConfig config = valid();
        SdkConfig.SecretRef ref = new SdkConfig.SecretRef();
        ref.setProvider("env");
        ref.setKey("SUPER_AGENT_PRIVATE_REFERENCE");
        ref.setVersion("private-version");
        config.getModels().get("default").setApiKey(ref);

        String fingerprint = new ConfigCompiler().compile(config).configFingerprint();

        assertThat(fingerprint).startsWith("sha256:").doesNotContain("SUPER_AGENT_PRIVATE_REFERENCE", "private-version");
    }

    @Test
    void validatesMcpPowerBindingsAndBusinessIdempotencyScope() {
        assertInvalid(config -> {
            SdkConfig.PowerConfig power = config.getPowers().get("api-create");
            power.getHandler().setType("mcp");
        }, "handler.server");
        assertInvalid(config -> {
            SdkConfig.PowerConfig power = config.getPowers().get("api-create");
            power.getHandler().setType("mcp");
            power.getHandler().setBean(null);
            power.getHandler().setServer("missing");
            power.getHandler().setTool("echo");
        }, "MCP server not found");
        assertInvalid(config -> config.getPowers().get("api-create").getPolicy()
                .put("idempotency-scope", List.of("optional")), "required input properties");

        SdkConfig config = valid();
        SdkConfig.McpConfig mcp = new SdkConfig.McpConfig();
        mcp.setTransport("in-process");
        mcp.setTrust("trusted-preinstalled");
        mcp.setAllowedTools(List.of("echo"));
        config.setMcps(Map.of("local", mcp));
        SdkConfig.PowerConfig power = config.getPowers().get("api-create");
        power.getHandler().setType("mcp");
        power.getHandler().setBean(null);
        power.getHandler().setServer("local");
        power.getHandler().setTool("echo");
        power.getPolicy().put("idempotency-scope", List.of("project-id"));
        assertThat(new ConfigCompiler().compile(config).powers().get("api-create").getPolicy())
                .containsEntry("idempotency-scope", List.of("project-id"));
    }

    @Test
    void rejectsLegacySseMcpTransportDuringCompilation() {
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = new SdkConfig.McpConfig();
            mcp.setTransport("sse");
            mcp.setTrust("remote-service");
            mcp.setUrl("https://mcp.example.test/sse");
            Map<String, SdkConfig.McpConfig> mcps = new LinkedHashMap<>();
            mcps.put("legacy", mcp);
            config.setMcps(mcps);
        }, "mcps.legacy.transport");
    }

    @Test
    void validatesMcpOAuthAndCustomAuthentication() {
        SdkConfig validOAuth = valid();
        SdkConfig.McpConfig oauth = remoteMcp("oauth2-client-credentials");
        oauth.getAuth().setTokenUrl("https://identity.example.test/oauth/token");
        oauth.getAuth().setClientId(authSecret("client-id"));
        oauth.getAuth().setClientSecret(authSecret("client-secret"));
        oauth.getAuth().setScopes(List.of("tools.read", "tools.write"));
        oauth.getAuth().setAudience("mcp-example");
        validOAuth.setMcps(Map.of("remote", oauth));
        assertThat(new ConfigCompiler().compile(validOAuth).mcps()).containsKey("remote");

        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("oauth2-client-credentials");
            config.setMcps(Map.of("remote", mcp));
        }, "auth.token-url");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("oauth2-client-credentials");
            mcp.getAuth().setTokenUrl("file:///tmp/token");
            mcp.getAuth().setClientId(authSecret("client-id"));
            mcp.getAuth().setClientSecret(authSecret("client-secret"));
            config.setMcps(Map.of("remote", mcp));
        }, "auth.token-url");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("oauth2-client-credentials");
            mcp.getAuth().setTokenUrl("https://identity.example.test/token");
            mcp.getAuth().setClientSecret(authSecret("client-secret"));
            config.setMcps(Map.of("remote", mcp));
        }, "client-id and client-secret");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("oauth2-client-credentials");
            mcp.getAuth().setTokenUrl("https://identity.example.test/token");
            mcp.getAuth().setClientId(authSecret("client-id"));
            mcp.getAuth().setClientSecret(authSecret("client-secret"));
            mcp.getAuth().setScopes(List.of(" "));
            config.setMcps(Map.of("remote", mcp));
        }, "auth.scopes");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("custom");
            config.setMcps(Map.of("remote", mcp));
        }, "auth.authenticator");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("custom");
            mcp.getAuth().setAuthenticator("invalid/name");
            config.setMcps(Map.of("remote", mcp));
        }, "auth.authenticator is invalid");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = remoteMcp("custom");
            mcp.getAuth().setAuthenticator("host-auth");
            mcp.getAuth().setCredential(authSecret("ignored"));
            config.setMcps(Map.of("remote", mcp));
        }, "auth.credential requires a built-in");
        assertInvalid(config -> {
            SdkConfig.McpConfig mcp = new SdkConfig.McpConfig();
            mcp.setTransport("in-process");
            mcp.setTrust("trusted-preinstalled");
            mcp.setAuth(remoteMcp("bearer").getAuth());
            config.setMcps(Map.of("local", mcp));
        }, "auth.type must be none for local transports");
    }

    @Test
    void validatesRetentionDefaultsDurationsIntervalsAndRelationships() {
        SdkConfig.RetentionConfig defaults = valid().getStorage().getRetention();
        assertThat(defaults.isEnabled()).isTrue();
        assertThat(defaults.getArchiveAfter()).isEqualTo("30d");
        assertThat(defaults.getPurgeAfter()).isEqualTo("7d");
        assertThat(defaults.getOutboxRetention()).isEqualTo("30d");
        assertThat(defaults.getDeliveredRetention()).isEqualTo("7d");
        assertThat(defaults.getDeadLetterRetention()).isEqualTo("30d");
        assertThat(defaults.getInboxRetention()).isEqualTo("7d");
        assertThat(defaults.getResolvedToolOutcomeRetention()).isEqualTo("7d");
        assertThat(defaults.getCleanupInterval()).isEqualTo("1h");
        assertThat(defaults.getBatchSize()).isEqualTo(500);
        assertThat(new ConfigCompiler().compile(valid()).configFingerprint()).startsWith("sha256:");

        assertInvalid(config -> config.getStorage().getRetention().setArchiveAfter("0s"), "archive-after");
        assertInvalid(config -> config.getStorage().getRetention().setPurgeAfter("-1h"), "purge-after");
        assertInvalid(config -> config.getStorage().getRetention().setOutboxRetention(" "), "outbox-retention");
        assertInvalid(config -> config.getStorage().getRetention().setDeliveredRetention("invalid"), "delivered-retention");
        assertInvalid(config -> config.getStorage().getRetention().setDeadLetterRetention("36501d"), "dead-letter-retention");
        assertInvalid(config -> config.getStorage().getRetention().setInboxRetention(null), "inbox-retention");
        assertInvalid(config -> config.getStorage().getRetention().setResolvedToolOutcomeRetention("0s"),
                "resolved-tool-outcome-retention");
        assertInvalid(config -> config.getStorage().getRetention().setCleanupInterval("1ns"), "cleanup-interval");
        assertInvalid(config -> {
            SdkConfig.RetentionConfig retention = config.getStorage().getRetention();
            retention.setArchiveAfter("1h");
            retention.setCleanupInterval("2h");
        }, "must not exceed archive-after or purge-after");
        assertInvalid(config -> {
            SdkConfig.RetentionConfig retention = config.getStorage().getRetention();
            retention.setPurgeAfter("1h");
            retention.setCleanupInterval("2h");
        }, "must not exceed archive-after or purge-after");
        assertInvalid(config -> config.getStorage().getRetention().setBatchSize(0), "batch-size");
        assertInvalid(config -> config.getStorage().getRetention().setBatchSize(10_001), "batch-size");
        assertInvalid(config -> {
            config.getStorage().getRetention().setEnabled(false);
            config.getStorage().getRetention().setArchiveAfter("0s");
        }, "archive-after");
    }

    private static SdkConfig valid() {
        return new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
    }

    private static SdkConfig.McpConfig remoteMcp(String authType) {
        SdkConfig.McpConfig mcp = new SdkConfig.McpConfig();
        mcp.setTransport("streamable-http");
        mcp.setTrust("remote-service");
        mcp.setUrl("https://mcp.example.test");
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType(authType);
        mcp.setAuth(auth);
        return mcp;
    }

    private static SdkConfig.SecretRef authSecret(String key) {
        SdkConfig.SecretRef secret = new SdkConfig.SecretRef();
        secret.setProvider("env");
        secret.setKey(key);
        return secret;
    }

    private static void assertInvalid(Consumer<SdkConfig> mutation, String message) {
        SdkConfig config = valid();
        mutation.accept(config);
        assertThatThrownBy(() -> new ConfigCompiler().compile(config))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining(message);
    }

    private static final String YAML = """
            super-agent:
              schema-version: 1.1
              name: test-agent
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: mock-default
                  capabilities:
                    thinking-levels: [off, low, medium, high]
                fast:
                  extend: default
                  id: mock-fast
                  capabilities:
                    thinking-levels: [off, low]
              model-selection:
                default: default
              thinking:
                default: medium
              authorization:
                default: controlled
                modes:
                  controlled:
                    description: controlled
              agents:
                supervisor:
                  description: supervisor
                  is-entry: true
                  prompt:
                    content: supervise
                  subagents: [api-agent]
                  powers: [case-list-create]
                  tools:
                    allow: [agent:api-agent, power:case-list-create]
              subagents:
                api-agent:
                  description: api
                  prompt:
                    content: api
                  powers: [api-create]
              powers:
                api-create:
                  description: api create
                  input-schema:
                    type: object
                    required: [project-id]
                    properties:
                      project-id:
                        type: string
                  handler:
                    type: bean
                    bean: api
                  policy:
                    side-effect: write
                    idempotent: true
                    approval: ask
                    compensation: manual
                    retry: never
                    timeout: 20s
                case-list-create:
                  description: flow create
                  input-schema:
                    type: object
                    required: [project-id]
                    properties:
                      project-id:
                        type: string
                  handler:
                    type: bean
                    bean: flow
                  policy:
                    side-effect: write
                    idempotent: true
                    approval: ask
                    compensation: manual
                    retry: never
                    timeout: 20s
            """;
}
