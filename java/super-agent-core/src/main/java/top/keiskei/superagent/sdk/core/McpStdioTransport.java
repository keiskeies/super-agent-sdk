package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** MCP stdio transport. Commands are never shell-expanded and stdout/stderr are bounded. */
final class McpStdioTransport implements McpTransport {
    private static final int BUFFER_BYTES = 8192;

    private final String serverId;
    private final ObjectMapper mapper;
    private final McpProcessSandbox.Launch launchPlan;
    private final McpProcessSandbox processSandbox;
    private final AtomicLong ids = new AtomicLong();
    private final Object lifecycleLock = new Object();
    private final ReentrantLock requestLock = new ReentrantLock();
    private final Object terminationLock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mcp-stdio-json-rpc");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService writeExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mcp-stdio-writer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean closed;
    private volatile Process process;
    private volatile OutputStream stdin;
    private volatile BufferedInputStream stdout;
    private volatile InputStream stderr;
    private volatile McpInitializeResult initializeResult;
    private volatile boolean initialized;

    McpStdioTransport(String serverId, ObjectMapper mapper, SdkConfig.McpConfig config) {
        this(serverId, mapper, config, null, new SdkConfig.NetworkConfig());
    }

    McpStdioTransport(String serverId, ObjectMapper mapper, SdkConfig.McpConfig config,
                      McpProcessSandbox processSandbox, SdkConfig.NetworkConfig network) {
        this(serverId, mapper, McpRegistrySupport.stdioLaunch(serverId, config, network), processSandbox);
    }

    McpStdioTransport(String serverId, ObjectMapper mapper, McpProcessSandbox.Launch launchPlan,
                      McpProcessSandbox processSandbox) {
        this.serverId = McpJsonRpc.requireText(serverId, "MCP server id");
        this.mapper = McpRegistrySupport.require(mapper, "ObjectMapper");
        this.launchPlan = McpRegistrySupport.require(launchPlan, "MCP stdio launch plan");
        this.processSandbox = processSandbox;
    }

    @Override
    public McpInitializeResult initialize(Duration timeout) {
        McpJsonRpc.timeout(timeout);
        synchronized (lifecycleLock) {
            if (closed) throw McpJsonRpc.connection("MCP stdio transport is closed");
            if (initialized) return initializeResult;
            if (initializeResult != null) throw McpJsonRpc.connection("MCP stdio initialization is incomplete");
            long deadline = McpJsonRpc.remaining(timeout);
            startProcess();
            try {
                JsonNode result = request("initialize", Map.of(
                        "protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                        "capabilities", Map.of("tools", Map.of()),
                        "clientInfo", Map.of("name", "super-agent-java", "version", "1.1")), deadline);
                initializeResult = McpJsonRpc.initializeResult(result);
                notifyInitialized(deadline);
                initialized = true;
                return initializeResult;
            } catch (SuperAgentException error) {
                abort();
                throw error;
            }
        }
    }

    @Override
    public List<McpToolDefinition> listTools(Duration timeout) {
        McpJsonRpc.timeout(timeout);
        requireInitialized();
        long deadline = McpJsonRpc.remaining(timeout);
        acquireRequestLock(deadline, null);
        try {
            List<McpToolDefinition> tools = new ArrayList<>();
            Set<String> cursors = new HashSet<>();
            String cursor = null;
            int pages = 0;
            do {
                if (++pages > 100) throw McpJsonRpc.protocol("MCP tools/list pagination exceeds the page limit");
                JsonNode result = request("tools/list", cursor == null ? Map.of() : Map.of("cursor", cursor), deadline);
                if (result == null || !result.isObject()) throw McpJsonRpc.protocol("MCP tools/list result must be an object");
                tools.addAll(McpJsonRpc.tools(result, serverId, mapper));
                if (tools.size() > 10_000) throw McpJsonRpc.protocol("MCP tools/list exceeds the tool limit");
                cursor = McpJsonRpc.nextCursor(result);
                if (cursor != null && !cursors.add(cursor)) {
                    throw McpJsonRpc.protocol("MCP tools/list cursor does not advance");
                }
            } while (cursor != null);
            return List.copyOf(tools);
        } finally {
            requestLock.unlock();
        }
    }

    @Override
    public Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout) {
        return callTool(name, arguments, timeout, null);
    }

    @Override
    public Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout,
                                        CancellationToken cancellation) {
        McpJsonRpc.timeout(timeout);
        if (cancellation != null) cancellation.throwIfCancelled();
        requireInitialized();
        String toolName = McpJsonRpc.requireText(name, "MCP tool name");
        long deadline = McpJsonRpc.remaining(timeout);
        acquireRequestLock(deadline, cancellation);
        try {
            if (cancellation != null) cancellation.throwIfCancelled();
            String id = "mcp-call-" + ids.incrementAndGet();
            Runnable unregister = cancellation == null ? () -> { } : cancellation.onCancel(
                    () -> notifyCancelled(id, toolName));
            try {
                JsonNode result = request("tools/call", Map.of("name", toolName,
                        "arguments", arguments == null ? Map.of() : arguments), deadline, id);
                if (cancellation != null) cancellation.throwIfCancelled();
                return McpJsonRpc.toolResult(result);
            } catch (SuperAgentException error) {
                if (cancellation != null) cancellation.throwIfCancelled();
                throw error;
            } finally {
                unregister.run();
            }
        } finally {
            requestLock.unlock();
        }
    }

    @Override
    public boolean reusableAfterCancellation() {
        return !closed;
    }

    @Override
    public void close() {
        terminate(true);
    }

    private void requireInitialized() {
        if (closed || !initialized || initializeResult == null) throw McpJsonRpc.connection("MCP stdio transport is not initialized");
    }

    private void startProcess() {
        if (process != null) return;
        McpRegistrySupport.verifyLaunch(launchPlan);
        try {
            Process started;
            if (processSandbox == null) {
                List<String> command = new ArrayList<>();
                command.add(launchPlan.executable().toString());
                command.addAll(launchPlan.arguments());
                ProcessBuilder builder = new ProcessBuilder(command);
                builder.directory(launchPlan.workingDirectory().toFile());
                builder.redirectErrorStream(false);
                Map<String, String> environment = builder.environment();
                environment.clear();
                System.getenv().forEach((key, value) -> {
                    if ("PATH".equalsIgnoreCase(key)) environment.put("PATH", value);
                });
                environment.putAll(launchPlan.environment());
                started = builder.start();
            } else {
                started = processSandbox.start(launchPlan);
                if (started == null) throw new IOException("MCP sandbox returned no process");
            }
            process = started;
            stdin = started.getOutputStream();
            stdout = new BufferedInputStream(started.getInputStream(), BUFFER_BYTES);
            stderr = started.getErrorStream();
            startStderrDrain(stderr);
            if (closed) {
                abort();
                throw McpJsonRpc.connection("MCP stdio transport was closed during startup");
            }
        } catch (IOException error) {
            abort();
            throw McpJsonRpc.connection("MCP stdio process could not be started");
        } catch (RuntimeException error) {
            abort();
            throw McpJsonRpc.connection("MCP stdio process could not be started");
        }
    }

    private void startStderrDrain(InputStream stream) {
        Thread thread = new Thread(() -> drainStderr(stream), "mcp-stdio-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    private void drainStderr(InputStream stream) {
        byte[] buffer = new byte[BUFFER_BYTES];
        try {
            while (stream.read(buffer) >= 0) {
                // Drain without retaining stderr, keeping memory bounded and preventing pipe deadlock.
            }
        } catch (IOException ignored) {
            // Process termination closes the stream; stderr contents are deliberately never exposed.
        }
    }

    private JsonNode request(String method, Map<String, Object> params, long deadline) {
        return request(method, params, deadline, "mcp-" + ids.incrementAndGet());
    }

    private JsonNode request(String method, Map<String, Object> params, long deadline, String id) {
        write(McpJsonRpc.request(mapper, id, method, params), deadline);
        try {
            while (true) {
                byte[] line = readLine(deadline);
                if (line == null) throw McpJsonRpc.connection("MCP stdio process closed its output");
                if (line.length == 0) continue;
                JsonNode node = McpJsonRpc.parse(mapper, line);
                McpJsonRpc.requireEnvelope(node);
                if (McpJsonRpc.isNotification(node)) continue;
                if (McpJsonRpc.isServerRequest(node)) {
                    ObjectNode error = mapper.createObjectNode();
                    error.put("jsonrpc", "2.0");
                    error.set("id", node.get("id"));
                    error.putObject("error").put("code", -32601).put("message", "Method not found");
                    write(error, deadline);
                    continue;
                }
                return McpJsonRpc.validateResponse(node, id);
            }
        } catch (SuperAgentException error) {
            if (error.getCode() == ErrorCode.PROTOCOL_VALIDATION_FAILED) abort();
            throw error;
        }
    }

    private void notifyInitialized(long deadline) {
        write(McpJsonRpc.notification(mapper, "notifications/initialized", Map.of()), deadline);
    }

    private void acquireRequestLock(long deadline, CancellationToken cancellation) {
        while (true) {
            if (cancellation != null) cancellation.throwIfCancelled();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw McpJsonRpc.transport("MCP stdio request timed out");
            try {
                if (requestLock.tryLock(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(10)), TimeUnit.NANOSECONDS)) return;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw McpJsonRpc.connection("MCP stdio request was interrupted");
            }
        }
    }

    private void notifyCancelled(String requestId, String toolName) {
        if (closed) return;
        try {
            write(McpJsonRpc.notification(mapper, "notifications/cancelled", Map.of(
                    "requestId", requestId, "reason", toolName)), System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
        } catch (SuperAgentException ignored) {
            // Cancellation remains effective even when the peer cannot receive a cancellation notice.
        }
    }

    private byte[] readLine(long deadline) {
        Future<byte[]> future = executor.submit(() -> readBoundedLine());
        try {
            byte[] line = future.get(McpJsonRpc.durationUntil(deadline).toNanos(), TimeUnit.NANOSECONDS);
            if (line == null) throw McpJsonRpc.connection("MCP stdio process closed its output");
            return line;
        } catch (TimeoutException error) {
            future.cancel(true);
            abort();
            throw McpJsonRpc.transport("MCP stdio request timed out");
        } catch (InterruptedException error) {
            future.cancel(true);
            abort();
            Thread.currentThread().interrupt();
            throw McpJsonRpc.connection("MCP stdio request was interrupted");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof SuperAgentException exception) {
                abort();
                throw exception;
            }
            abort();
            throw McpJsonRpc.connection("MCP stdio output could not be read");
        }
    }

    private byte[] readBoundedLine() throws IOException {
        InputStream input = stdout;
        if (input == null) throw new IOException("stdout is closed");
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int value = input.read();
            if (value < 0) return line.size() == 0 ? null : line.toByteArray();
            if (value == '\n') return line.toByteArray();
            if (value == '\r') {
                input.mark(1);
                int next = input.read();
                if (next != '\n') input.reset();
                return line.toByteArray();
            }
            if (line.size() >= McpJsonRpc.MAX_RESPONSE_BYTES) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                        "MCP stdio line exceeds the size limit");
            }
            line.write(value);
        }
    }

    private void write(Object message, long deadline) {
        if (closed) throw McpJsonRpc.connection("MCP stdio transport is closed");
        byte[] json = McpJsonRpc.serialize(mapper, message);
        byte[] framed = new byte[json.length + 1];
        System.arraycopy(json, 0, framed, 0, json.length);
        framed[json.length] = '\n';
        Future<Void> future = writeExecutor.submit(() -> {
            OutputStream output = stdin;
            if (output == null) throw new IOException("stdin is closed");
            output.write(framed);
            output.flush();
            return null;
        });
        try {
            future.get(McpJsonRpc.durationUntil(deadline).toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            abort();
            throw McpJsonRpc.transport("MCP stdio request timed out");
        } catch (InterruptedException error) {
            future.cancel(true);
            abort();
            Thread.currentThread().interrupt();
            throw McpJsonRpc.connection("MCP stdio request was interrupted");
        } catch (ExecutionException error) {
            abort();
            throw McpJsonRpc.connection("MCP stdio process input could not be written");
        }
    }

    private void abort() {
        terminate(false);
    }

    private void terminate(boolean graceful) {
        synchronized (terminationLock) {
            closed = true;
            initialized = false;
            initializeResult = null;
            OutputStream input = stdin;
            BufferedInputStream output = stdout;
            InputStream error = stderr;
            stdin = null;
            stdout = null;
            stderr = null;
            closeQuietly(input);
            closeQuietly(output);
            closeQuietly(error);
            Process current = process;
            process = null;
            if (current != null) {
                current.destroy();
                if (graceful) {
                    try {
                        if (!current.waitFor(500, TimeUnit.MILLISECONDS)) current.destroyForcibly();
                    } catch (InterruptedException interrupted) {
                        current.destroyForcibly();
                        Thread.currentThread().interrupt();
                    }
                } else {
                    current.destroyForcibly();
                }
            }
            executor.shutdownNow();
            writeExecutor.shutdownNow();
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort process cleanup.
        }
    }
}
