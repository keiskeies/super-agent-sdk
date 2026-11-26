package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.CompiledAgentGraph;
import top.keiskei.superagent.sdk.core.ConfigCompiler;
import top.keiskei.superagent.sdk.core.ConfigLoader;
import top.keiskei.superagent.sdk.core.ContentScanner;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.McpProcessSandbox;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionConfigurationValidatorTest {
    private static final String YAML = """
            schema-version: 1.1
            models:
              default:
                provider: openai-compatible
                source: environment
                id: test-model
                base-url: https://models.example.test/v1
            model-selection:
              default: default
              allow-request-override: false
              options: [default]
            thinking:
              default: medium
              allow-request-override: false
            authorization:
              default: controlled
              allow-request-override: false
              modes:
                controlled: {description: controlled}
                auto-approved: {description: automatic}
            agents:
              supervisor:
                is-entry: true
                prompt: {content: test}
            security:
              permissions:
                default: deny
              network:
                allow-hosts: [models.example.test]
                allowed-ports: [443]
            storage:
              type: jdbc
              initialize-schema: false
            api:
              public-base-url: https://app.example.test/root
              diagnostics-enabled: false
              web:
                strict-csp: true
                allowed-origins: [https://host.example.test]
                artifact-signing-key:
                  provider: env
                  key: SUPER_AGENT_ARTIFACT_SIGNING_KEY
            """;

    @Test
    void acceptsACompleteProductionConfiguration() {
        assertThatCode(() -> validate(config(), environment(true), scannerProvider())).doesNotThrowAnyException();
    }

    @Test
    void developmentProfilesMayUseMockModelsAndMemoryStorage() {
        SdkConfig config = config();
        config.getModels().get("default").setProvider("mock");
        config.getModels().get("default").setSource("none");
        config.getStorage().setType("memory");
        config.getStorage().setInitializeSchema(true);
        assertThatCode(() -> validate(config, new MockEnvironment(), scannerProvider())).doesNotThrowAnyException();
    }

    @Test
    void rejectsUnsafeModelsAndRequestOverrides() {
        SdkConfig mock = config();
        mock.getModels().get("default").setProvider("mock");
        assertInvalid(mock, environment(true), scannerProvider(), "models.provider");
        SdkConfig modelOverride = config();
        modelOverride.getModelSelection().setAllowRequestOverride(true);
        assertInvalid(modelOverride, environment(true), scannerProvider(), "model-selection.allow-request-override");
        SdkConfig thinkingOverride = config();
        thinkingOverride.getThinking().setAllowRequestOverride(true);
        assertInvalid(thinkingOverride, environment(true), scannerProvider(), "thinking.allow-request-override");
        SdkConfig authorizationOverride = config();
        authorizationOverride.getAuthorization().setAllowRequestOverride(true);
        assertInvalid(authorizationOverride, environment(true), scannerProvider(), "authorization.allow-request-override");
    }

    @Test
    void requiresControlledDenyByDefaultAuthorizationAndDurableStorage() {
        SdkConfig automatic = config();
        automatic.getAuthorization().setDefaultMode("auto-approved");
        assertInvalid(automatic, environment(true), scannerProvider(), "authorization.default");
        SdkConfig permissive = config();
        permissive.getSecurity().getPermissions().setDefaultEffect("allow");
        assertInvalid(permissive, environment(true), scannerProvider(), "security.permissions.default");
        SdkConfig memory = config();
        memory.getStorage().setType("memory");
        assertInvalid(memory, environment(true), scannerProvider(), "production requires storage.type=jdbc");
        SdkConfig schema = config();
        schema.getStorage().setInitializeSchema(true);
        assertInvalid(schema, environment(true), scannerProvider(), "storage.initialize-schema=false");
        assertInvalid(config(), environment(false), scannerProvider(), "spring.flyway.enabled=true");
    }

    @Test
    void requiresExternalSigningStrictCspScannerAndSafeEndpoints() {
        SdkConfig noKey = config();
        noKey.getApi().getWeb().setArtifactSigningKey(null);
        assertInvalid(noKey, environment(true), scannerProvider(), "external api.web.artifact-signing-key");
        SdkConfig noScanner = config();
        assertInvalid(noScanner, environment(true), emptyScannerProvider(), "ContentScanner");
        SdkConfig weakCsp = config();
        weakCsp.getApi().getWeb().setStrictCsp(false);
        assertInvalid(weakCsp, environment(true), scannerProvider(), "strict-csp");
        SdkConfig insecureBase = config();
        insecureBase.getApi().setPublicBaseUrl("http://app.example.test");
        assertInvalid(insecureBase, environment(true), scannerProvider(), "HTTPS URL");
        SdkConfig invalidOrigin = config();
        invalidOrigin.getApi().getWeb().setAllowedOrigins(List.of("https://host.example.test/path"));
        assertInvalid(invalidOrigin, environment(true), scannerProvider(), "without paths or wildcards");
        SdkConfig network = config();
        network.getSecurity().getNetwork().setAllowHttp(true);
        assertInvalid(network, environment(true), scannerProvider(), "network policy");
    }

    @Test
    void requiresExplicitProductionEmbeddingOriginsAndOutboundAllowlists() {
        SdkConfig noEmbedOrigins = config();
        noEmbedOrigins.getApi().getWeb().setAllowedOrigins(List.of());
        assertInvalid(noEmbedOrigins, environment(true), scannerProvider(), "embedding origins");
        SdkConfig insecureCors = config();
        insecureCors.getApi().getCors().setAllowedOrigins(List.of("http://host.example.test"));
        assertInvalid(insecureCors, environment(true), scannerProvider(), "api.cors.allowed-origins");
        SdkConfig noHosts = config();
        noHosts.getSecurity().getNetwork().setAllowHosts(List.of());
        assertInvalid(noHosts, environment(true), scannerProvider(), "host or CIDR allowlist");
        SdkConfig noPorts = config();
        noPorts.getSecurity().getNetwork().setAllowedPorts(List.of());
        assertInvalid(noPorts, environment(true), scannerProvider(), "allowed-ports allowlist");
    }

    @Test
    void acceptsHostSecretProvidersButRejectsLiteralCredentialsInProduction() {
        SdkConfig externalKey = config();
        externalKey.getApi().getWeb().getArtifactSigningKey().setProvider(" vault ");
        assertThatCode(() -> validate(externalKey, environment(true), scannerProvider())).doesNotThrowAnyException();

        SdkConfig literalKey = config();
        literalKey.getApi().getWeb().getArtifactSigningKey().setProvider(" literal ");
        assertInvalid(literalKey, environment(true), scannerProvider(), "external api.web.artifact-signing-key");

        SdkConfig literalMcp = mcpConfig(" literal ");
        assertInvalid(literalMcp, environment(true), scannerProvider(), "must not contain literal credentials");
        SdkConfig blankMcp = mcpConfig("  ");
        assertInvalid(blankMcp, environment(true), scannerProvider(), "credential.provider is required");
        SdkConfig externalMcp = mcpConfig(" vault ");
        assertThatCode(() -> validate(externalMcp, environment(true), scannerProvider())).doesNotThrowAnyException();
    }

    @Test
    void requiresSandboxAndExplicitFileRootsForProductionStdio() {
        SdkConfig noSandbox = stdioConfig();
        assertInvalid(noSandbox, environment(true), scannerProvider(), "McpProcessSandbox");

        SdkConfig noRoots = stdioConfig();
        assertInvalid(noRoots, environment(true), scannerProvider(), sandboxProvider(), "readable-paths");

        SdkConfig packaged = stdioConfig();
        packaged.getMcps().get("test").setSource("package");
        packaged.getMcps().get("test").setReadablePaths(List.of("/srv/mcp"));
        assertInvalid(packaged, environment(true), scannerProvider(), sandboxProvider(),
                "package provenance requires name, version, digest, and path");

        SdkConfig.McpConfig mcp = packaged.getMcps().get("test");
        mcp.setReadablePaths(List.of("/srv/mcp"));
        mcp.setPackageName("@example/mcp");
        mcp.setPackagePath("/srv/mcp/package");
        mcp.setPackageVersion("1.2.3");
        mcp.setPackageDigest("a".repeat(64));
        assertThatCode(() -> validate(packaged, environment(true), scannerProvider(), sandboxProvider()))
                .doesNotThrowAnyException();
    }

    @Test
    void requiresPackageAttestationForProductionInterpreterLaunches() {
        SdkConfig interpreted = stdioConfig();
        SdkConfig.McpConfig mcp = interpreted.getMcps().get("test");
        mcp.setCommand("/usr/bin/java");
        mcp.setSource("java-runtime");
        mcp.setReadablePaths(List.of("/srv/mcp"));
        assertInvalid(interpreted, environment(true), scannerProvider(), sandboxProvider(), "package provenance");

        mcp.setPackageName("@example/mcp");
        mcp.setPackageVersion("1.2.3");
        mcp.setPackageDigest("a".repeat(64));
        mcp.setPackagePath("/srv/mcp/package");
        assertThatCode(() -> validate(interpreted, environment(true), scannerProvider(), sandboxProvider()))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsHeaderIdentityAsProductionAuthority() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("headerResolver", new HeaderActorResolver());
        assertThatThrownBy(() -> validate(config(), environment(true), scannerProvider(), emptySandboxProvider(),
                factory.getBeanProvider(ActorResolver.class)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("trusted ActorResolver");
    }

    @Test
    void rejectsLiteralOAuthClientCredentialsInProduction() {
        SdkConfig external = oauthMcpConfig("vault", "env");
        assertThatCode(() -> validate(external, environment(true), scannerProvider())).doesNotThrowAnyException();

        SdkConfig literalId = oauthMcpConfig(" literal ", "env");
        assertInvalid(literalId, environment(true), scannerProvider(), "auth.client-id must not contain literal credentials");
        SdkConfig literalSecret = oauthMcpConfig("env", "literal");
        assertInvalid(literalSecret, environment(true), scannerProvider(), "auth.client-secret must not contain literal credentials");
    }

    private static SdkConfig stdioConfig() {
        SdkConfig config = config();
        SdkConfig.McpConfig mcp = new SdkConfig.McpConfig();
        mcp.setTransport("stdio");
        mcp.setTrust("trusted-preinstalled");
        mcp.setCommand("/srv/mcp/bin/server");
        mcp.setSource("binary");
        mcp.setExecutableSha256("a".repeat(64));
        mcp.setWorkingDirectory("/srv/mcp");
        config.setMcps(Map.of("test", mcp));
        return config;
    }

    private static SdkConfig oauthMcpConfig(String clientIdProvider, String clientSecretProvider) {
        SdkConfig config = mcpConfig("env");
        SdkConfig.HandlerAuth auth = config.getMcps().get("test").getAuth();
        auth.setType("oauth2-client-credentials");
        auth.setCredential(null);
        auth.setTokenUrl("https://identity.example.test/oauth/token");
        auth.setScopes(List.of("tools.read"));
        auth.setClientId(secretRef(clientIdProvider, "MCP_CLIENT_ID"));
        auth.setClientSecret(secretRef(clientSecretProvider, "MCP_CLIENT_SECRET"));
        return config;
    }

    private static SdkConfig.SecretRef secretRef(String provider, String key) {
        SdkConfig.SecretRef secret = new SdkConfig.SecretRef();
        secret.setProvider(provider);
        secret.setKey(key);
        return secret;
    }

    private static SdkConfig mcpConfig(String provider) {
        SdkConfig config = config();
        SdkConfig.McpConfig mcp = new SdkConfig.McpConfig();
        mcp.setTransport("streamable-http");
        mcp.setTrust("remote-service");
        mcp.setUrl("https://mcp.example.test");
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("bearer");
        SdkConfig.SecretRef credential = new SdkConfig.SecretRef();
        credential.setProvider(provider);
        credential.setKey("test-reference");
        auth.setCredential(credential);
        mcp.setAuth(auth);
        config.setMcps(Map.of("test", mcp));
        return config;
    }

    private static SdkConfig config() {
        return new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
    }

    private static MockEnvironment environment(boolean flyway) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("production");
        environment.setProperty("spring.flyway.enabled", flyway);
        return environment;
    }

    private static org.springframework.beans.factory.ObjectProvider<ContentScanner> scannerProvider() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("scanner", (ContentScanner) (content, mimeType) -> { });
        return factory.getBeanProvider(ContentScanner.class);
    }

    private static org.springframework.beans.factory.ObjectProvider<ContentScanner> emptyScannerProvider() {
        return new DefaultListableBeanFactory().getBeanProvider(ContentScanner.class);
    }

    private static org.springframework.beans.factory.ObjectProvider<McpProcessSandbox> emptySandboxProvider() {
        return new DefaultListableBeanFactory().getBeanProvider(McpProcessSandbox.class);
    }

    private static org.springframework.beans.factory.ObjectProvider<McpProcessSandbox> sandboxProvider() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("sandbox", (McpProcessSandbox) launch -> { throw new AssertionError("not started"); });
        return factory.getBeanProvider(McpProcessSandbox.class);
    }

    private static void validate(SdkConfig config, MockEnvironment environment,
                                 org.springframework.beans.factory.ObjectProvider<ContentScanner> scanners) {
        validate(config, environment, scanners, emptySandboxProvider());
    }

    private static void validate(SdkConfig config, MockEnvironment environment,
                                 org.springframework.beans.factory.ObjectProvider<ContentScanner> scanners,
                                 org.springframework.beans.factory.ObjectProvider<McpProcessSandbox> sandboxes) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        ProductionConfigurationValidator.validate(graph, config, environment, scanners, sandboxes,
                new DefaultListableBeanFactory().getBeanProvider(ActorResolver.class));
    }

    private static void validate(SdkConfig config, MockEnvironment environment,
                                 org.springframework.beans.factory.ObjectProvider<ContentScanner> scanners,
                                 org.springframework.beans.factory.ObjectProvider<McpProcessSandbox> sandboxes,
                                 org.springframework.beans.factory.ObjectProvider<ActorResolver> actorResolvers) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        ProductionConfigurationValidator.validate(graph, config, environment, scanners, sandboxes, actorResolvers);
    }

    private static void assertInvalid(SdkConfig config, MockEnvironment environment,
                                      org.springframework.beans.factory.ObjectProvider<ContentScanner> scanners,
                                      String message) {
        assertInvalid(config, environment, scanners, emptySandboxProvider(), message);
    }

    private static void assertInvalid(SdkConfig config, MockEnvironment environment,
                                      org.springframework.beans.factory.ObjectProvider<ContentScanner> scanners,
                                      org.springframework.beans.factory.ObjectProvider<McpProcessSandbox> sandboxes,
                                      String message) {
        assertThatThrownBy(() -> validate(config, environment, scanners, sandboxes))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining(message)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
    }
}
