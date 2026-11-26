package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpClientRegistryTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void startsOnlyEnabledServersAndAppliesAllowedToolsAndTighteningPolicies() {
        SdkConfig.McpConfig alpha = inProcess("alpha");
        alpha.setStartupTimeout("3s");
        alpha.setRequestTimeout("7s");
        alpha.setAllowedTools(List.of("echo"));
        alpha.setToolPolicies(Map.of("echo", Map.of("side-effect", "write", "idempotent", false)));
        SdkConfig.McpConfig disabled = stdio("disabled");
        disabled.setEnabled(false);
        disabled.setTrust("untrusted");
        FakeTransport transport = new FakeTransport();
        transport.tools = List.of(tool("alpha", "echo", "read", true), tool("alpha", "hidden", "read", true));
        transport.callResult = Map.of("content", List.of(Map.of("type", "text", "text", "ok")));

        McpClientRegistry registry = registry(Map.of("alpha", alpha, "disabled", disabled), Map.of("alpha", transport));
        registry.start();

        assertThat(registry.serverStatus()).containsEntry("alpha", "connected").containsEntry("disabled", "disabled");
        assertThat(transport.initializeCalls).isEqualTo(1);
        assertThat(transport.initializeTimeout).isEqualTo(Duration.ofSeconds(3));
        assertThat(transport.listTimeout).isEqualTo(Duration.ofSeconds(7));
        assertThat(registry.listTools("alpha")).singleElement().satisfies(tool -> {
            assertThat(tool.serverId()).isEqualTo("alpha");
            assertThat(tool.name()).isEqualTo("echo");
            assertThat(tool.sideEffect()).isEqualTo("write");
            assertThat(tool.idempotent()).isFalse();
            assertThat(tool.schemaHash()).hasSize(64);
        });
        assertThat(registry.findTool("alpha", "hidden")).isEmpty();
        assertThat(registry.findTool("missing", "echo")).isEmpty();

        Map<String, Object> arguments = Map.of("message", "hello");
        assertThat(registry.callTool("alpha", "echo", arguments)).containsEntry("content", transport.callResult.get("content"));
        assertThat(transport.callName).isEqualTo("echo");
        assertThat(transport.callArguments).isEqualTo(arguments);
        assertThat(transport.callTimeout).isEqualTo(Duration.ofSeconds(7));
        String capabilityId = registry.capabilityId("alpha", "echo");
        assertThat(capabilityId).matches("mcp:[0-9a-f]{64}");
        assertThat(registry.capabilityId("alpha", "echo")).isEqualTo(capabilityId);
        registry.close();
    }

    @Test
    void acceptsFiniteJsonNumbersAndRejectsNonFiniteArguments() {
        FakeTransport transport = new FakeTransport();
        transport.tools = List.of(tool("local", "echo", "read", true));
        McpClientRegistry registry = registry(Map.of("local", inProcess("local")), Map.of("local", transport));
        registry.start();

        Map<String, Object> arguments = Map.of("float", 1.25F, "double", 2.5D, "integer", 3);
        registry.callTool("local", "echo", arguments);

        assertThat(transport.callArguments).containsExactlyInAnyOrderEntriesOf(arguments);
        assertThatThrownBy(() -> registry.callTool("local", "echo", Map.of("invalid", Double.NaN)))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID);
        registry.close();
    }

    @Test
    void startupIsIdempotentUntilClosed() {
        FakeTransport transport = new FakeTransport();
        McpClientRegistry registry = registry(Map.of("local", inProcess("local")), Map.of("local", transport));

        registry.start();
        registry.start();

        assertThat(transport.initializeCalls).isEqualTo(1);
        assertThat(transport.listCalls).isEqualTo(1);
        registry.close();
        registry.close();
        assertThat(transport.closeCalls).isEqualTo(1);
        assertThat(registry.serverStatus()).containsEntry("local", "closed");
        assertThatThrownBy(registry::start).isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.MCP_CONNECTION_FAILED);
    }

    @Test
    void isolatesStartupFailuresAndNeverPutsRawFailureMessagesInStatus() {
        FakeTransport failed = new FakeTransport();
        failed.initializeFailure = new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED,
                "credential super-secret-token");
        FakeTransport healthy = new FakeTransport();
        McpClientRegistry registry = registry(Map.of("failed", inProcess("failed"), "healthy", inProcess("healthy")),
                Map.of("failed", failed, "healthy", healthy));

        registry.start();

        assertThat(registry.serverStatus()).containsEntry("failed", "failed:MCP_CONNECTION_FAILED")
                .containsEntry("healthy", "connected");
        assertThat(registry.serverStatus().toString()).doesNotContain("super-secret-token");
        assertThat(failed.closeCalls).isEqualTo(1);
        assertThatThrownBy(() -> registry.listTools("failed")).isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.MCP_CONNECTION_FAILED);
        assertThat(registry.listTools("healthy")).isEmpty();
        registry.close();
    }

    @Test
    void rejectsUntrustedStdioBeforeStartingAnyServer() {
        FakeTransport trusted = new FakeTransport();
        SdkConfig.McpConfig local = inProcess("local");
        SdkConfig.McpConfig child = stdio("child");
        child.setCommand("definitely-not-an-installed-mcp");
        child.setTrust("untrusted");
        Map<String, SdkConfig.McpConfig> configs = new LinkedHashMap<>();
        configs.put("local", local);
        configs.put("child", child);
        McpClientRegistry registry = registry(configs, Map.of("local", trusted));

        assertThatThrownBy(registry::start).isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("OS/container sandbox")
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        assertThat(trusted.initializeCalls).isZero();
        registry.close();
    }

    @Test
    void snapshotsMutableConfigurationAtConstruction() {
        SdkConfig.McpConfig config = inProcess("local");
        Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
        policies.put("echo", Map.of("side-effect", "read"));
        config.setToolPolicies(policies);
        Map<String, SdkConfig.McpConfig> configs = new LinkedHashMap<>();
        configs.put("local", config);
        FakeTransport transport = new FakeTransport();
        transport.tools = List.of(tool("local", "echo", "read", true));
        McpClientRegistry registry = registry(configs, Map.of("local", transport));

        config.setTrust("untrusted");
        policies.put("echo", Map.of("side-effect", "write"));
        configs.clear();
        registry.start();

        assertThat(registry.serverStatus()).containsEntry("local", "connected");
        assertThat(registry.listTools("local")).singleElement().extracting(McpToolDefinition::sideEffect)
                .isEqualTo("read");
        registry.close();
    }

    @Test
    void isolatesAndSanitizesSandboxStartupFailures() throws Exception {
        Path executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(executable)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("stdio");
        config.setTrust("untrusted");
        config.setCommand(executable.toString());
        config.setSource("java-runtime");
        config.setExecutableSha256(java.util.HexFormat.of().formatHex(digest.digest()));
        config.setWorkingDirectory(System.getProperty("java.home"));
        McpProcessSandbox sandbox = launch -> {
            throw new IOException("/trusted/sandbox/credential");
        };
        McpClientRegistry registry = new McpClientRegistry(mapper, Map.of("child", config), null, null,
                Map.of(), Map.of(), sandbox);

        registry.start();

        assertThat(registry.serverStatus()).containsEntry("child", "failed:MCP_CONNECTION_FAILED");
        assertThat(registry.serverStatus().toString()).doesNotContain("/trusted/sandbox/credential");
        registry.close();
    }

    @Test
    void requiresExplicitTrustedInProcessTransport() {
        SdkConfig.McpConfig missing = inProcess("missing");
        McpClientRegistry registry = registry(Map.of("missing", missing), Map.of());
        assertThatThrownBy(registry::start).isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_REFERENCE_NOT_FOUND);

        SdkConfig.McpConfig untrusted = inProcess("untrusted");
        untrusted.setTrust("untrusted");
        McpClientRegistry rejected = registry(Map.of("untrusted", untrusted), Map.of("untrusted", new FakeTransport()));
        assertThatThrownBy(rejected::start).isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
    }

    @Test
    void rejectsDuplicateDiscoveredToolsWithoutBlockingOtherServers() {
        SdkConfig.McpConfig duplicate = inProcess("duplicate");
        FakeTransport invalid = new FakeTransport();
        invalid.tools = List.of(tool("duplicate", "echo", "read", false), tool("duplicate", "echo", "write", false));
        FakeTransport healthy = new FakeTransport();
        McpClientRegistry registry = registry(Map.of("duplicate", duplicate, "healthy", inProcess("healthy")),
                Map.of("duplicate", invalid, "healthy", healthy));

        registry.start();

        assertThat(registry.serverStatus()).containsEntry("duplicate", "failed:PROTOCOL_VALIDATION_FAILED")
                .containsEntry("healthy", "connected");
        registry.close();
    }

    @Test
    void callConnectionFailureIsVisibleInStatus() {
        FakeTransport transport = new FakeTransport();
        transport.tools = List.of(tool("local", "echo", "read", true));
        transport.callFailure = new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, "super-secret-token");
        McpClientRegistry registry = registry(Map.of("local", inProcess("local")), Map.of("local", transport));
        registry.start();

        assertThatThrownBy(() -> registry.callTool("local", "echo", Map.of()))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.MCP_CONNECTION_FAILED);

        assertThat(registry.serverStatus()).containsEntry("local", "failed:MCP_CONNECTION_FAILED");
        assertThat(registry.serverStatus().toString()).doesNotContain("super-secret-token");
        assertThat(registry.findTool("local", "echo")).isEmpty();
        registry.close();
    }

    @Test
    void disabledTransportIsNeverInitializedOrClosed() {
        SdkConfig.McpConfig disabled = inProcess("disabled");
        disabled.setEnabled(false);
        FakeTransport transport = new FakeTransport();
        McpClientRegistry registry = registry(Map.of("disabled", disabled), Map.of("disabled", transport));

        registry.start();
        registry.close();

        assertThat(transport.initializeCalls).isZero();
        assertThat(transport.closeCalls).isZero();
        assertThat(registry.serverStatus()).containsEntry("disabled", "disabled");
    }

    @Test
    void capabilityIdentityIncludesNegotiatedServerVersionAndCallCancellationIsPropagated() {
        FakeTransport first = new FakeTransport();
        first.serverVersion = "1.0";
        first.tools = List.of(tool("local", "echo", "read", true));
        McpClientRegistry firstRegistry = registry(Map.of("local", inProcess("local")), Map.of("local", first));
        firstRegistry.start();
        String firstId = firstRegistry.capabilityId("local", "echo");

        FakeTransport second = new FakeTransport();
        second.serverVersion = "2.0";
        second.tools = first.tools;
        McpClientRegistry secondRegistry = registry(Map.of("local", inProcess("local")), Map.of("local", second));
        secondRegistry.start();
        assertThat(secondRegistry.capabilityId("local", "echo")).isNotEqualTo(firstId);

        CancellationToken token = new CancellationToken();
        firstRegistry.callTool("local", "echo", Map.of(), token);
        assertThat(first.callCancellation).isSameAs(token);
        token.cancel();
        assertThatThrownBy(() -> firstRegistry.callTool("local", "echo", Map.of(), token))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        firstRegistry.close();
        secondRegistry.close();
    }

    private McpClientRegistry registry(Map<String, SdkConfig.McpConfig> configs, Map<String, McpTransport> transports) {
        return new McpClientRegistry(mapper, configs, null, null, transports);
    }

    private static SdkConfig.McpConfig inProcess(String id) {
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("in-process");
        config.setTrust("trusted-preinstalled");
        return config;
    }

    private static SdkConfig.McpConfig stdio(String id) {
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("stdio");
        config.setCommand("mcp-server");
        config.setTrust("trusted-preinstalled");
        return config;
    }

    private static McpToolDefinition tool(String serverId, String name, String sideEffect, boolean idempotent) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of("message", Map.of("type", "string")));
        return new McpToolDefinition(serverId, name, name + " tool", schema, Map.of(), sideEffect, idempotent, "server-hash");
    }

    private static final class FakeTransport implements McpTransport {
        private List<McpToolDefinition> tools = new ArrayList<>();
        private Map<String, Object> callResult = Map.of("content", List.of());
        private SuperAgentException initializeFailure;
        private SuperAgentException callFailure;
        private int initializeCalls;
        private int listCalls;
        private int closeCalls;
        private Duration initializeTimeout;
        private Duration listTimeout;
        private Duration callTimeout;
        private String callName;
        private Map<String, Object> callArguments;
        private CancellationToken callCancellation;
        private String serverVersion = "1.0";

        @Override
        public McpInitializeResult initialize(Duration timeout) {
            initializeCalls++;
            initializeTimeout = timeout;
            if (initializeFailure != null) throw initializeFailure;
            return new McpInitializeResult(McpJsonRpc.REQUESTED_PROTOCOL_VERSION, "fake-" + initializeCalls, serverVersion);
        }

        @Override
        public List<McpToolDefinition> listTools(Duration timeout) {
            listCalls++;
            listTimeout = timeout;
            return tools;
        }

        @Override
        public Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout) {
            callName = name;
            callArguments = arguments;
            callTimeout = timeout;
            if (callFailure != null) throw callFailure;
            return callResult;
        }

        @Override
        public Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout,
                                            CancellationToken cancellation) {
            callCancellation = cancellation;
            return callTool(name, arguments, timeout);
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }
}
