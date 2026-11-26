package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.CompiledAgentGraph;
import top.keiskei.superagent.sdk.core.ContentScanner;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.McpProcessSandbox;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class ProductionConfigurationValidator {
    private ProductionConfigurationValidator() { }

    static void validate(CompiledAgentGraph graph, SdkConfig config, Environment environment,
                         ObjectProvider<ContentScanner> scanners, ObjectProvider<McpProcessSandbox> processSandboxes,
                         ObjectProvider<ActorResolver> actorResolvers) {
        if (!environment.acceptsProfiles(org.springframework.core.env.Profiles.of("production"))) return;
        require(config.getApi() != null && config.getApi().getWeb() != null,
                "production requires api.web configuration");
        require(config.getStorage() != null && config.getSecurity() != null
                        && config.getSecurity().getPermissions() != null
                        && config.getSecurity().getNetwork() != null,
                "production requires storage and security configuration");
        require(graph.models().values().stream().noneMatch(model -> "mock".equals(model.provider())),
                "models.provider must not be mock in production");
        require(config.getModelSelection() != null && !config.getModelSelection().isAllowRequestOverride(),
                "model-selection.allow-request-override must be false in production");
        require(config.getThinking() != null && !config.getThinking().isAllowRequestOverride(),
                "thinking.allow-request-override must be false in production");
        require(config.getAuthorization() != null && !config.getAuthorization().isAllowRequestOverride(),
                "authorization.allow-request-override must be false in production");
        require("controlled".equals(config.getAuthorization().getDefaultMode()),
                "authorization.default must be controlled in production");
        require("deny".equalsIgnoreCase(config.getSecurity().getPermissions().getDefaultEffect()),
                "security.permissions.default must be deny in production");
        require("jdbc".equals(config.getStorage().getType()) && !config.getStorage().isInitializeSchema(),
                "production requires storage.type=jdbc and storage.initialize-schema=false");
        require(environment.getProperty("spring.flyway.enabled", Boolean.class, false),
                "production requires spring.flyway.enabled=true");
        require(!config.getApi().isDiagnosticsEnabled(), "api.diagnostics-enabled must be false in production");
        require(config.getApi().getWeb().isStrictCsp(), "api.web.strict-csp must be true in production");
        requireExternalArtifactKey(config);
        requirePublicBaseUrl(config);
        validateIntegration(config);
        require(!config.getApi().getWeb().getAllowedOrigins().isEmpty(),
                "api.web.allowed-origins must explicitly configure production embedding origins");
        validateOrigins(config.getApi().getWeb().getAllowedOrigins(), "api.web.allowed-origins");
        validateOrigins(config.getApi().getCors().getAllowedOrigins(), "api.cors.allowed-origins");
        require(!config.getSecurity().getNetwork().isAllowHttp()
                        && "deny".equals(config.getSecurity().getNetwork().getRedirects())
                        && config.getSecurity().getNetwork().isDenyPrivateNetworks(),
                "production network policy must deny HTTP, redirects, and private networks");
        SdkConfig.NetworkConfig network = config.getSecurity().getNetwork();
        require(!network.getAllowHosts().isEmpty() || !network.getAllowCidrs().isEmpty(),
                "production requires an explicit security.network host or CIDR allowlist");
        require(!network.getAllowedPorts().isEmpty(),
                "production requires an explicit security.network.allowed-ports allowlist");
        require(scanners.getIfAvailable() != null, "production requires a ContentScanner bean");
        ActorResolver actorResolver = actorResolvers.getIfAvailable();
        require(actorResolver == null || !(actorResolver instanceof HeaderActorResolver),
                "production requires a trusted ActorResolver, not HeaderActorResolver");
        boolean stdioConfigured = graph.mcps().values().stream()
                .anyMatch(mcp -> mcp.isEnabled() && "stdio".equals(mcp.getTransport()));
        require(!stdioConfigured || processSandboxes.getIfAvailable() != null,
                "production stdio MCP requires an OS/container McpProcessSandbox bean");
        for (var entry : graph.mcps().entrySet()) {
            SdkConfig.McpConfig mcp = entry.getValue();
            if (mcp.isEnabled() && "stdio".equals(mcp.getTransport())) {
                require(!mcp.getReadablePaths().isEmpty(),
                        "mcps." + entry.getKey() + ".readable-paths must explicitly confine production stdio access");
                if ("package".equals(mcp.getSource() == null ? "" : mcp.getSource().trim())
                        || interpreterCommand(mcp.getCommand())) {
                    require(mcp.getPackageName() != null && !mcp.getPackageName().isBlank()
                                    && mcp.getPackageVersion() != null && !mcp.getPackageVersion().isBlank()
                                    && mcp.getPackageDigest() != null && !mcp.getPackageDigest().isBlank()
                                    && mcp.getPackagePath() != null && !mcp.getPackagePath().isBlank(),
                            "mcps." + entry.getKey() + " package provenance requires name, version, digest, and path");
                }
            }
            if (mcp.getAuth() == null) continue;
            requireExternalSecret(mcp.getAuth().getCredential(), "mcps." + entry.getKey() + ".auth.credential");
            requireExternalSecret(mcp.getAuth().getClientId(), "mcps." + entry.getKey() + ".auth.client-id");
            requireExternalSecret(mcp.getAuth().getClientSecret(), "mcps." + entry.getKey() + ".auth.client-secret");
        }
    }

    private static boolean interpreterCommand(String command) {
        if (command == null) return false;
        String name = command.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        for (String extension : List.of(".exe", ".cmd", ".bat", ".com")) {
            if (name.endsWith(extension)) {
                name = name.substring(0, name.length() - extension.length());
                break;
            }
        }
        return Set.of("java", "node", "python", "python3", "pypy", "pypy3", "deno", "bun").contains(name);
    }

    private static void requireExternalSecret(SdkConfig.SecretRef credential, String path) {
        if (credential == null) return;
        String provider = credential.getProvider() == null ? "" : credential.getProvider().trim().toLowerCase(Locale.ROOT);
        require(!provider.isEmpty() && !"literal".equals(provider),
                path + " must not contain literal credentials in production");
    }

    private static void requireExternalArtifactKey(SdkConfig config) {
        SdkConfig.SecretRef key = config.getApi().getWeb().getArtifactSigningKey();
        String provider = key == null || key.getProvider() == null ? "" : key.getProvider().trim().toLowerCase(Locale.ROOT);
        require(!provider.isEmpty() && !"literal".equals(provider) && key.getKey() != null && !key.getKey().isBlank(),
                "production requires an external api.web.artifact-signing-key");
    }

    private static void requirePublicBaseUrl(SdkConfig config) {
        String value = config.getApi().getPublicBaseUrl();
        require(value != null && httpsOrigin(value), "api.public-base-url must be an absolute HTTPS URL in production");
    }

    private static void validateIntegration(SdkConfig config) {
        SdkConfig.IntegrationConfig integration = config.getIntegration();
        if (integration == null || !integration.isEnabled()) return;
        SdkConfig.ServerAuthConfig auth = integration.getServer().getAuth();
        String verify = auth.getVerify().getType() == null ? "" : auth.getVerify().getType().trim().toLowerCase(Locale.ROOT);
        require(!"none".equals(verify) || auth.getVerify().isAllowInsecure(),
                "production integration requires a verified identity or verify.allow-insecure=true");
        if ("jwt".equals(verify)) {
            require(httpsUrl(auth.getVerify().getJwkSetUri()),
                    "production integration jwt verification requires an HTTPS jwk-set-uri");
        }
        if ("introspection".equals(verify)) {
            require(httpsUrl(auth.getVerify().getIntrospectionUri()),
                    "production integration introspection requires an HTTPS introspection-uri");
        }
        if ("embed".equals(verify)) {
            require(config.getApi().getWeb().isEnabled(),
                    "production integration embed verification requires api.web.enabled=true");
        }
        SdkConfig.AnonymousConfig anonymous = integration.getServer().getAnonymous();
        if (anonymous.isEnabled()) {
            require(!anonymous.getRateLimit().isBlank(),
                    "production anonymous mode requires an explicit rate-limit");
        }
        SdkConfig.ClientConfigEndpoint clientConfig = integration.getServer().getClientConfig();
        if (clientConfig.isEnabled()) {
            require(!clientConfig.getAllowOrigins().isEmpty(),
                    "production client-config requires an explicit allow-origins list");
            validateOrigins(clientConfig.getAllowOrigins(), "integration.server.client-config.allow-origins");
        }
        if ("session".equals(integration.getClient().getAuth().getMode())) {
            require(integration.getClient().getRequest().getCsrf().isEnabled(),
                    "production cookie authentication requires request.csrf.enabled=true");
        }
    }

    private static void validateOrigins(List<String> origins, String path) {
        for (String origin : origins) {
            require(origin != null && httpsUrl(origin) && isRootPath(URI.create(origin)),
                    path + " entries must be exact HTTPS origins");
        }
    }

    private static boolean httpsOrigin(String value) {
        return httpsUrl(value);
    }

    private static boolean httpsUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && (uri.getPort() < 0 || uri.getPort() <= 65535)
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static boolean isRootPath(URI uri) {
        return uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, message);
    }
}
