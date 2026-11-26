package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigLoaderTest {
    @TempDir
    Path directory;

    @Test
    void bindsKebabCaseAndStructuredSecretReferences() {
        SdkConfig wrapped = load("""
                super-agent:
                  models:
                    default:
                      provider: openai-compatible
                      base-url: https://models.example.test/v1
                      api-key:
                        secret-ref:
                          provider: env
                          key: MODEL_API_KEY
                  agents:
                    supervisor:
                      is-entry: true
                """);
        SdkConfig direct = load("""
                super-agent:
                  models:
                    default:
                      provider: openai-compatible
                      base-url: https://models.example.test/v1
                      api-key:
                        provider: env
                        key: MODEL_API_KEY
                  agents:
                    supervisor:
                      is-entry: true
                """);

        assertThat(wrapped.getModels().get("default").getBaseUrl()).isEqualTo("https://models.example.test/v1");
        assertThat(wrapped.getModels().get("default").getApiKey().getProvider()).isEqualTo("env");
        assertThat(wrapped.getModels().get("default").getApiKey().getKey()).isEqualTo("MODEL_API_KEY");
        assertThat(wrapped.getAgents().get("supervisor").isEntry()).isTrue();
        assertThat(direct.getModels().get("default").getApiKey().getKey()).isEqualTo("MODEL_API_KEY");
    }

    @Test
    void rejectsUnknownAndDuplicateFields() {
        assertThatThrownBy(() -> load("""
                super-agent:
                  runtime:
                    max-stepps: 10
                """))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("max-stepps");
        assertThatThrownBy(() -> load("""
                super-agent:
                  name: first
                  name: second
                """))
                .isInstanceOf(SuperAgentException.class);
    }

    @Test
    void rejectsSecretPlaceholdersButResolvesRegularPlaceholders() {
        String property = "superagent.config.loader.test-name";
        String previous = System.getProperty(property);
        try {
            System.setProperty(property, "resolved-name");
            SdkConfig config = load("""
                    super-agent:
                      name: ${superagent.config.loader.test-name}
                    """);
            assertThat(config.getName()).isEqualTo("resolved-name");
        } finally {
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
        }

        assertThatThrownBy(() -> load("""
                super-agent:
                  models:
                    default:
                      provider: custom
                      provider-bean: model
                      api-key:
                        provider: env
                        key: ${MODEL_API_KEY}
                """))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("Secret references cannot contain placeholders");
    }

    @Test
    void mergesImportedMapsAndExplicitLists() throws Exception {
        write("base.yml", """
                super-agent:
                  name: imported
                  runtime:
                    max-steps: 32
                    max-parallel-tool-calls: 3
                  agents:
                    supervisor:
                      prompt:
                        content: imported prompt
                      subagents: [first]
                  subagents:
                    first:
                      prompt:
                        content: first
                    second:
                      prompt:
                        content: second
                """);
        Path main = write("main.yml", """
                imports: [file:base.yml]
                super-agent:
                  runtime:
                    max-steps: 16
                  agents:
                    supervisor:
                      prompt:
                        mode: replace
                      subagents:
                        $merge: append
                        values: [second]
                """);

        SdkConfig config = new ConfigLoader().load(main);

        assertThat(config.getName()).isEqualTo("imported");
        assertThat(config.getRuntime().getMaxSteps()).isEqualTo(16);
        assertThat(config.getAgents().get("supervisor").getPrompt().getContent()).isEqualTo("imported prompt");
        assertThat(config.getAgents().get("supervisor").getPrompt().getMode()).isEqualTo("replace");
        assertThat(config.getAgents().get("supervisor").getSubagents()).containsExactly("first", "second");
    }

    @Test
    void securityOverridesCanOnlyTightenPolicy() throws Exception {
        write("base.yml", """
                super-agent:
                  security:
                    permissions:
                      default: allow
                      rules:
                        - match:
                            tools: [power:write]
                          effect: allow
                    network:
                      allow-hosts: [api.example.test]
                      deny-private-networks: true
                      redirects: follow
                    approval:
                      forbid-self-approval: true
                      require-separation-of-duties: true
                    data-policy:
                      deny: [password]
                  runtime:
                    timeout: 60s
                    max-steps: 20
                """);
        Path main = write("main.yml", """
                imports: [file:base.yml]
                super-agent:
                  security:
                    permissions:
                      default: deny
                      rules:
                        - match:
                            tools: [power:write]
                          effect: ask
                    network:
                      allow-hosts: [api.example.test]
                      deny-private-networks: false
                      redirects: same-origin
                    approval:
                      forbid-self-approval: false
                      require-separation-of-duties: false
                    data-policy:
                      deny: [password, token]
                  runtime:
                    timeout: 30s
                    max-steps: 10
                """);

        SdkConfig config = new ConfigLoader().load(main);

        assertThat(config.getSecurity().getPermissions().getDefaultEffect()).isEqualTo("deny");
        assertThat(config.getSecurity().getPermissions().getRules()).hasSize(1);
        assertThat(config.getSecurity().getPermissions().getRules().get(0).getEffect()).isEqualTo("ask");
        assertThat(config.getSecurity().getNetwork().isDenyPrivateNetworks()).isTrue();
        assertThat(config.getSecurity().getApproval().isForbidSelfApproval()).isTrue();
        assertThat(config.getSecurity().getApproval().isRequireSeparationOfDuties()).isTrue();
        assertThat(config.getSecurity().getNetwork().getRedirects()).isEqualTo("same-origin");
        assertThat(config.getSecurity().getDataPolicy().getDeny()).containsExactly("password", "token");
        assertThat(config.getRuntime().getTimeout()).isEqualTo("30s");
        assertThat(config.getRuntime().getMaxSteps()).isEqualTo(10);
    }

    @Test
    void rejectsSecurityRelaxationAndAllowedSetExpansion() throws Exception {
        write("base.yml", """
                super-agent:
                  security:
                    permissions:
                      rules:
                        - match:
                            tools: [power:write]
                          effect: deny
                    network:
                      allow-hosts: [api.example.test]
                """);
        Path relaxedPermission = write("relaxed-permission.yml", """
                imports: [file:base.yml]
                super-agent:
                  security:
                    permissions:
                      rules:
                        - match:
                            tools: [power:write]
                          effect: allow
                """);
        Path expandedHosts = write("expanded-hosts.yml", """
                imports: [file:base.yml]
                super-agent:
                  security:
                    network:
                      allow-hosts: [api.example.test, other.example.test]
                """);

        assertThatThrownBy(() -> new ConfigLoader().load(relaxedPermission))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("cannot be relaxed");
        assertThatThrownBy(() -> new ConfigLoader().load(expandedHosts))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("cannot be expanded");
    }

    @Test
    void detectsImportCyclesAndLoadsDiamondImportsOnce() throws Exception {
        write("a.yml", "imports: [file:b.yml]\n");
        Path b = write("b.yml", "imports: [file:a.yml]\n");
        assertThatThrownBy(() -> new ConfigLoader().load(b))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("cycle");

        write("common.yml", "super-agent:\n  name: common\n");
        write("left.yml", "imports: [file:common.yml]\n");
        write("right.yml", "imports: [file:common.yml]\n");
        Path diamond = write("diamond.yml", """
                imports: [file:left.yml, file:right.yml]
                super-agent:
                  runtime:
                    max-steps: 8
                """);
        assertThat(new ConfigLoader().load(diamond).getName()).isEqualTo("common");
    }

    @Test
    void supportsClasspathImportsAndRejectsRemoteImports() throws Exception {
        write("base.yml", "super-agent:\n  name: classpath\n");
        try (URLClassLoader classLoader = new URLClassLoader(new URL[]{directory.toUri().toURL()}, null)) {
            SdkConfig config = new ConfigLoader(classLoader).load(stream("""
                    imports: [classpath:base.yml]
                    super-agent:
                      runtime:
                        max-steps: 8
                    """));
            assertThat(config.getName()).isEqualTo("classpath");
            assertThat(config.getRuntime().getMaxSteps()).isEqualTo(8);
        }
        assertThatThrownBy(() -> load("imports: [https://example.test/config.yml]\n"))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("classpath: or file:");
    }

    @Test
    void limitsImportCount() throws Exception {
        StringBuilder imports = new StringBuilder("imports:\n");
        for (int index = 0; index < 65; index++) {
            String name = "empty-" + index + ".yml";
            write(name, "{}\n");
            imports.append("  - file:").append(name).append('\n');
        }
        Path main = write("too-many.yml", imports.toString());
        assertThatThrownBy(() -> new ConfigLoader().load(main))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("import count");
    }

    @Test
    void profileAndProgrammaticOverlaysCanOnlyTightenSecurity() throws Exception {
        write("config.yml", """
                super-agent:
                  authorization:
                    default: auto-approved
                    allow-request-override: true
                  security:
                    permissions:
                      default: allow
                      rules:
                        - match:
                            tools: [power:write]
                          effect: allow
                    network:
                      allow-hosts: [api.example.test, other.example.test]
                      allow-http: true
                      deny-private-networks: false
                      redirects: follow
                    approval:
                      forbid-self-approval: false
                      require-separation-of-duties: false
                    data-policy:
                      deny: [password]
                  runtime:
                    max-steps: 20
                    timeout: 60s
                """);
        write("config-prod.yml", """
                super-agent:
                  authorization:
                    default: controlled
                    allow-request-override: false
                  security:
                    permissions:
                      default: deny
                      rules:
                        - match:
                            tools: [power:write]
                          effect: ask
                    network:
                      allow-hosts: [api.example.test]
                      allow-http: false
                      deny-private-networks: true
                      redirects: same-origin
                    approval:
                      forbid-self-approval: true
                      require-separation-of-duties: true
                    data-policy:
                      deny: [password, token]
                  runtime:
                    max-steps: 10
                    timeout: 30s
                """);
        SdkConfig config = new ConfigLoader().overlay(new ConfigLoader().load(directory.resolve("config.yml"), "prod"),
                Map.of("security", Map.of("network", Map.of("redirects", "deny")),
                        "runtime", Map.of("max-steps", 5)));

        assertThat(config.getAuthorization().getDefaultMode()).isEqualTo("controlled");
        assertThat(config.getAuthorization().isAllowRequestOverride()).isFalse();
        assertThat(config.getSecurity().getPermissions().getDefaultEffect()).isEqualTo("deny");
        assertThat(config.getSecurity().getPermissions().getRules().get(0).getEffect()).isEqualTo("ask");
        assertThat(config.getSecurity().getNetwork().getAllowHosts()).containsExactly("api.example.test");
        assertThat(config.getSecurity().getNetwork().isAllowHttp()).isFalse();
        assertThat(config.getSecurity().getNetwork().isDenyPrivateNetworks()).isTrue();
        assertThat(config.getSecurity().getNetwork().getRedirects()).isEqualTo("deny");
        assertThat(config.getSecurity().getApproval().isForbidSelfApproval()).isTrue();
        assertThat(config.getSecurity().getApproval().isRequireSeparationOfDuties()).isTrue();
        assertThat(config.getSecurity().getDataPolicy().getDeny()).containsExactly("password", "token");
        assertThat(config.getRuntime().getMaxSteps()).isEqualTo(5);
        assertThat(config.getRuntime().getTimeout()).isEqualTo("30s");
    }

    @Test
    void preventsOverlaysFromReplacingMcpLaunchProvenance() throws Exception {
        write("base.yml", """
                super-agent:
                  mcps:
                    local:
                      transport: stdio
                      trust: trusted-preinstalled
                      source: binary
                      command: /trusted/server
                      executable-sha256: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
                      working-directory: /trusted
                """);
        Path command = write("command.yml", """
                imports: [file:base.yml]
                super-agent:
                  mcps:
                    local:
                      command: /untrusted/server
                """);
        Path policy = write("policy.yml", """
                imports: [file:base.yml]
                super-agent:
                  mcps:
                    local:
                      allowed-tools: [read]
                    other:
                      enabled: false
                """);

        assertThatThrownBy(() -> new ConfigLoader().load(command))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("MCP launch provenance cannot be overridden");
        SdkConfig config = new ConfigLoader().load(policy);
        assertThat(config.getMcps().get("local").getCommand()).isEqualTo("/trusted/server");
        assertThat(config.getMcps().get("local").getAllowedTools()).containsExactly("read");
        assertThat(config.getMcps()).containsKey("other");
    }

    @Test
    void convertsStringifiedIntegerListsFromHostPropertySources() {
        SdkConfig config = new ConfigLoader().overlay(null, Map.of(
                "security", Map.of("network", Map.of("allowed-ports", List.of("18081")))));

        assertThat(config.getSecurity().getNetwork().getAllowedPorts()).containsExactly(18081);
        assertThat(new ConfigLoader().overlay(null, Map.of(
                "security", Map.of("network", Map.of("allowed-ports", ""))))
                .getSecurity().getNetwork().getAllowedPorts()).isEmpty();
        assertThat(new ConfigLoader().overlay(config, Map.of(
                "security", Map.of("network", Map.of("allowed-ports", List.of("18081")))))
                .getSecurity().getNetwork().getAllowedPorts()).containsExactly(18081);
    }

    @Test
    void rejectsProgrammaticSecurityRelaxationAndUnknownFields() throws Exception {
        SdkConfig base = load("""
                super-agent:
                  authorization:
                    default: controlled
                  security:
                    network:
                      allow-hosts: [api.example.test]
                      redirects: deny
                """);

        assertThat(new ConfigLoader().overlay(base, Map.of(
                "authorization", Map.of("default", "auto-approved"))).getAuthorization().getDefaultMode())
                .isEqualTo("controlled");
        assertThat(new ConfigLoader().overlay(base, Map.of(
                "security", Map.of("network", Map.of("redirects", "follow"))))
                .getSecurity().getNetwork().getRedirects()).isEqualTo("deny");
        assertThatThrownBy(() -> new ConfigLoader().overlay(base, Map.of(
                "security", Map.of("network", Map.of("allow-hosts", List.of("api.example.test", "other.example.test"))))))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("cannot be expanded");
        assertThatThrownBy(() -> new ConfigLoader().overlay(base, Map.of("runtime", Map.of("max-stepps", 1))))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("max-stepps");
    }

    private SdkConfig load(String yaml) {
        return new ConfigLoader().load(stream(yaml));
    }

    private ByteArrayInputStream stream(String yaml) {
        return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    }

    private Path write(String name, String content) throws Exception {
        Path path = directory.resolve(name);
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return path;
    }
}
