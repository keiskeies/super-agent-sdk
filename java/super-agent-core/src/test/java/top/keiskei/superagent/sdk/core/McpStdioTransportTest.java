package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpStdioTransportTest {
    private static final String SERVER_CLASS = "top.keiskei.superagent.sdk.core.McpStdioTransportTest$McpServer";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void initializesDiscoversAndCallsWithSeparatedArgumentsAndMinimalEnvironment() {
        McpStdioTransport transport = new McpStdioTransport("local", mapper, config("normal",
                "two words", "$literal", "semi;colon"));

        McpInitializeResult initialized = transport.initialize(Duration.ofSeconds(5));
        List<McpToolDefinition> tools = transport.listTools(Duration.ofSeconds(5));
        Map<String, Object> result = transport.callTool("echo", Map.of("message", "hello"), Duration.ofSeconds(5));
        transport.close();

        assertThat(initialized).isEqualTo(new McpInitializeResult("2025-03-26", "stdio-fake", "1.0"));
        assertThat(tools).singleElement().satisfies(tool -> {
            assertThat(tool.serverId()).isEqualTo("local");
            assertThat(tool.name()).isEqualTo("echo");
            assertThat(tool.inputSchema()).containsEntry("type", "object");
        });
        JsonNode structured = mapper.valueToTree(result).get("structuredContent");
        assertThat(structured.get("arguments").get("message").asText()).isEqualTo("hello");
        assertThat(structured.get("processArguments")).hasSize(3);
        Map<String, String> environment = mapper.convertValue(structured.get("environment"),
                new TypeReference<Map<String, String>>() { });
        assertThat(environment).containsEntry("MCP_TEST_VALUE", "configured");
        assertThat(environment.keySet()).allMatch(key -> key.equals("PATH") || key.equals("MCP_TEST_VALUE")
                || System.getProperty("os.name").toLowerCase().contains("win") && key.equals("SystemRoot"));
    }

    @Test
    void startupDeadlineDestroysAHungProcess() {
        McpStdioTransport transport = new McpStdioTransport("hung", mapper, config("hang"));

        assertThatThrownBy(() -> transport.initialize(Duration.ofMillis(400)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("timed out")
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.TRANSPORT_ERROR);
        transport.close();
    }

    @Test
    void rejectsOversizedStdoutLines() {
        McpStdioTransport transport = new McpStdioTransport("oversized", mapper, config("oversized"));

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(5)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("size limit")
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
        transport.close();
    }

    @Test
    void cancellationIsRequestScopedAndDoesNotAbortTheSharedChild(@TempDir Path directory) throws Exception {
        Path started = directory.resolve("started");
        SdkConfig.McpConfig config = config("hang-call", started.toString());
        McpClientRegistry registry = new McpClientRegistry(
            mapper, Map.of("local", config), null, null, Map.of());
        registry.start();
        assertThat(registry.serverStatus()).containsEntry("local", "connected");
        CancellationToken activeCancellation = new CancellationToken();
        CancellationToken queuedCancellation = new CancellationToken();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> active = executor.submit(
                () -> registry.callTool("local", "echo", Map.of(), activeCancellation));
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!Files.exists(started) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(started).exists();
            CountDownLatch queuedStarted = new CountDownLatch(1);
            Future<Map<String, Object>> queued = executor.submit(() -> {
                queuedStarted.countDown();
                return registry.callTool("local", "echo", Map.of(), queuedCancellation);
            });
            assertThat(queuedStarted.await(5, TimeUnit.SECONDS)).isTrue();
            queuedCancellation.cancel();
            assertThatThrownBy(() -> queued.get(5, TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class)
                .cause().isInstanceOf(SuperAgentException.class)
                .extracting(cause -> ((SuperAgentException) cause).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
            assertThat(registry.serverStatus()).containsEntry("local", "connected");

            activeCancellation.cancel();
            assertThatThrownBy(() -> active.get(5, TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class)
                .cause().isInstanceOf(SuperAgentException.class)
                .extracting(cause -> ((SuperAgentException) cause).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
            assertThat(registry.serverStatus()).containsEntry("local", "connected");
            assertThat(registry.findTool("local", "echo")).isPresent();
            assertThat(registry.callTool("local", "echo", Map.of("message", "after-cancel"), new CancellationToken()))
                .containsKey("structuredContent");
        } finally {
            activeCancellation.cancel();
            queuedCancellation.cancel();
            executor.shutdownNow();
            registry.close();
        }
    }

    @Test
    void untrustedStdioUsesTheSuppliedSandboxLaunchPlan() {
        SdkConfig.McpConfig config = config("normal");
        config.setTrust("untrusted");
        AtomicReference<McpProcessSandbox.Launch> observed = new AtomicReference<>();
        McpProcessSandbox sandbox = launch -> {
            observed.set(launch);
            return startDirect(launch);
        };
        McpClientRegistry registry = new McpClientRegistry(mapper, Map.of("local", config), null, null,
                Map.of(), Map.of(), sandbox);
        try {
            registry.start();
            assertThat(registry.serverStatus()).containsEntry("local", "connected");
            assertThat(observed.get().trust()).isEqualTo("untrusted");
            assertThat(observed.get().source()).isEqualTo("java-runtime");
            assertThat(observed.get().executableSha256()).isEqualTo(config.getExecutableSha256());
            assertThat(observed.get().readableRoots()).contains(observed.get().workingDirectory(),
                    observed.get().executable().getParent());
            assertThat(observed.get().environment()).containsEntry("MCP_TEST_VALUE", "configured");
        } finally {
            registry.close();
        }
    }

    @Test
    void rejectsExecutableReplacementAfterLaunchPlanning(@TempDir Path directory) throws Exception {
        Path work = Files.createDirectory(directory.resolve("work"));
        Path executable = Files.writeString(directory.resolve("server.bin"), "original");
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("stdio");
        config.setTrust("trusted-preinstalled");
        config.setCommand(executable.toString());
        config.setSource("binary");
        config.setExecutableSha256(sha256(executable));
        config.setWorkingDirectory(work.toString());
        McpProcessSandbox.Launch plan = McpRegistrySupport.stdioLaunch("local", config, new SdkConfig.NetworkConfig());
        Files.writeString(executable, "replacement");
        McpStdioTransport transport = new McpStdioTransport("local", mapper, plan, null);

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(1)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("digest does not match")
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        transport.close();
    }

    @Test
    void verifiesPackageTreeIntegrityAgainAtLaunch(@TempDir Path directory) throws Exception {
        Path packageRoot = Files.createDirectory(directory.resolve("package"));
        Path payload = Files.writeString(packageRoot.resolve("server.txt"), "abc");
        SdkConfig.McpConfig config = config("normal");
        config.setSource("package");
        config.setPackageName("@example/mcp");
        config.setPackageVersion("1.2.3");
        config.setPackagePath(packageRoot.toString());
        config.setPackageDigest(treeDigest(packageRoot, payload));
        McpStdioTransport transport = new McpStdioTransport("local", mapper, config);
        Files.writeString(payload, "tampered");

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(1)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("package digest does not match")
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        transport.close();
    }

    @Test
    void rejectsMissingProvenanceAndWorkingDirectory() {
        SdkConfig.McpConfig missingSource = config("normal");
        missingSource.setSource(null);
        SdkConfig.McpConfig missingDigest = config("normal");
        missingDigest.setExecutableSha256(null);
        SdkConfig.McpConfig missingDirectory = config("normal");
        missingDirectory.setWorkingDirectory(null);

        for (SdkConfig.McpConfig invalid : List.of(missingSource, missingDigest, missingDirectory)) {
            assertThatThrownBy(() -> new McpStdioTransport("invalid", mapper, invalid))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        }
    }

    @Test
    void rejectsDigestMismatchPackageRunnersSecretsAndRelativeWorkingDirectory() {
        SdkConfig.McpConfig mismatch = config("normal");
        mismatch.setExecutableSha256("0".repeat(64));
        SdkConfig.McpConfig runner = config("normal");
        runner.setCommand("npx");
        SdkConfig.McpConfig secret = config("normal");
        secret.setEnv(Map.of("MCP_API_KEY", "not-allowed"));
        SdkConfig.McpConfig relative = config("normal");
        relative.setWorkingDirectory("relative");
        SdkConfig.McpConfig unpinned = config("normal");
        unpinned.setSource("package");

        for (SdkConfig.McpConfig invalid : List.of(mismatch, runner, secret, relative, unpinned)) {
            assertThatThrownBy(() -> new McpStdioTransport("invalid", mapper, invalid))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        }
    }

    @Test
    void rejectsMutablePackagesExecutionOverridesAndWindowsRunners() {
        SdkConfig.McpConfig mutable = config("normal");
        mutable.setSource("package");
        mutable.setPackageName("@example/mcp");
        mutable.setPackageVersion("latest");
        mutable.setPackageDigest("0".repeat(64));
        mutable.setPackagePath(System.getProperty("java.home"));
        SdkConfig.McpConfig execution = config("normal");
        execution.setEnv(Map.of("NODE_OPTIONS", "--require=/tmp/untrusted.js"));
        SdkConfig.McpConfig windowsRunner = config("normal");
        windowsRunner.setCommand("npx.cmd");

        for (SdkConfig.McpConfig invalid : List.of(mutable, execution, windowsRunner)) {
            assertThatThrownBy(() -> new McpStdioTransport("invalid", mapper, invalid))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        }
    }

    private SdkConfig.McpConfig config(String mode, String... arguments) {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("stdio");
        config.setTrust("trusted-preinstalled");
        config.setCommand(executable);
        config.setSource("java-runtime");
        config.setExecutableSha256(sha256(Path.of(executable)));
        config.setWorkingDirectory(Path.of(System.getProperty("java.home")).toAbsolutePath().toString());
        List<String> args = new java.util.ArrayList<>();
        args.add("--class-path");
        args.add(classpath);
        args.add(SERVER_CLASS);
        args.add(mode);
        args.addAll(List.of(arguments));
        config.setArgs(args);
        config.setEnv(Map.of("MCP_TEST_VALUE", "configured"));
        config.setStartupTimeout("5s");
        config.setRequestTimeout("5s");
        return config;
    }

    private static Process startDirect(McpProcessSandbox.Launch launch) throws java.io.IOException {
        List<String> command = new java.util.ArrayList<>();
        command.add(launch.executable().toString());
        command.addAll(launch.arguments());
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(launch.workingDirectory().toFile());
        builder.redirectErrorStream(false);
        builder.environment().clear();
        System.getenv().forEach((key, value) -> {
            if (key.equalsIgnoreCase("PATH")) builder.environment().put(key, value);
        });
        builder.environment().putAll(launch.environment());
        return builder.start();
    }

    private static String treeDigest(Path root, Path payload) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String relative = root.relativize(payload).toString().replace('\\', '/');
        frame(digest, "D");
        frame(digest, "");
        frame(digest, "F");
        frame(digest, relative);
        frame(digest, Long.toString(Files.size(payload)));
        sha256(payload, digest);
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private static void frame(MessageDigest digest, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        byte[] length = new byte[]{(byte) (bytes.length >>> 24), (byte) (bytes.length >>> 16),
                (byte) (bytes.length >>> 8), (byte) bytes.length};
        digest.update(length);
        digest.update(bytes);
    }

    private static void sha256(Path path, MessageDigest digest) throws Exception {
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
    }

    private static String sha256(Path path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (Exception error) {
            throw new IllegalStateException("Cannot hash test executable", error);
        }
    }

    /** Test fixture launched as a real child JVM, without a shell or generated files. */
    public static final class McpServer {
        public static void main(String[] args) throws Exception {
            ObjectMapper mapper = new ObjectMapper();
            String mode = args[0];
            OutputStream output = System.out;
            if (mode.equals("oversized")) {
                byte[] oversized = new byte[McpJsonRpc.MAX_RESPONSE_BYTES + 1];
                java.util.Arrays.fill(oversized, (byte) 'x');
                output.write(oversized);
                output.flush();
                System.in.read();
                return;
            }
            byte[] stderr = new byte[128 * 1024];
            System.err.write(stderr);
            System.err.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            boolean[] cancellationHandled = {false};
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode request = mapper.readTree(line);
                String method = request.get("method").asText();
                if (method.equals("notifications/initialized")) continue;
                if (mode.equals("hang")) {
                    System.in.read();
                    return;
                }
                if (method.equals("notifications/cancelled") && mode.equals("hang-call")) {
                    cancellationHandled[0] = true;
                    ObjectNode cancelled = mapper.createObjectNode();
                    cancelled.put("jsonrpc", "2.0");
                    cancelled.set("id", request.get("params").get("requestId"));
                    cancelled.putObject("error").put("code", -32800).put("message", "Cancelled");
                    output.write(mapper.writeValueAsBytes(cancelled));
                    output.write('\n');
                    output.flush();
                    continue;
                }
                String id = request.get("id").asText();
                ObjectNode response = mapper.createObjectNode();
                response.put("jsonrpc", "2.0");
                response.put("id", id);
                ObjectNode result = response.putObject("result");
                switch (method) {
                    case "initialize" -> {
                        result.put("protocolVersion", "2025-03-26");
                        result.putObject("serverInfo").put("name", "stdio-fake").put("serverVersion", "1.0");
                        result.putObject("capabilities").putObject("tools");
                    }
                    case "tools/list" -> {
                        var tool = result.putArray("tools").addObject();
                        tool.put("name", "echo");
                        tool.put("description", "Echo");
                        tool.putObject("inputSchema").put("type", "object");
                        tool.putObject("annotations").put("readOnlyHint", true);
                    }
                    case "tools/call" -> {
                        if (mode.equals("hang-call") && !cancellationHandled[0]) {
                            Files.writeString(Path.of(args[1]), "started");
                            continue;
                        }
                        result.putArray("content").addObject().put("type", "text").put("text", "ok");
                        ObjectNode structured = result.putObject("structuredContent");
                        structured.set("arguments", request.get("params").get("arguments"));
                        structured.set("processArguments", mapper.valueToTree(List.of(args).subList(1, args.length)));
                        structured.set("environment", mapper.valueToTree(System.getenv()));
                    }
                    default -> {
                        response.remove("result");
                        response.putObject("error").put("code", -32601).put("message", "Method not found");
                    }
                }
                output.write(mapper.writeValueAsBytes(response));
                output.write('\n');
                output.flush();
            }
        }
    }
}
