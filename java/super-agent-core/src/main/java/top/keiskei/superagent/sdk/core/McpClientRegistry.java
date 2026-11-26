package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Standalone lifecycle, discovery, and invocation registry for configured MCP servers.
 * Connection failures are isolated to the affected server and exposed through {@link #serverStatus()}.
 */
public class McpClientRegistry {
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final Set<String> SIDE_EFFECTS = Set.of("read", "external", "write");

    private final ObjectMapper mapper;
    private final Map<String, SdkConfig.McpConfig> configs;
    private final OutboundHttpClient httpClient;
    private final SecretProvider secrets;
    private final Map<String, McpTransport> inProcessTransports;
    private final Map<String, McpAuthenticator> authenticators;
    private final McpProcessSandbox processSandbox;
    private final SdkConfig.NetworkConfig network;
    private final Map<String, ServerEntry> servers = new LinkedHashMap<>();
    private final Object lifecycleLock = new Object();
    private volatile boolean closed;

    public McpClientRegistry(ObjectMapper mapper, Map<String, SdkConfig.McpConfig> configs,
                             OutboundHttpClient httpClient, SecretProvider secrets,
                             Map<String, McpTransport> inProcessTransports) {
        this(mapper, configs, httpClient, secrets, inProcessTransports, Map.of());
    }

    public McpClientRegistry(ObjectMapper mapper, Map<String, SdkConfig.McpConfig> configs,
                             OutboundHttpClient httpClient, SecretProvider secrets,
                             Map<String, McpTransport> inProcessTransports,
                             Map<String, McpAuthenticator> authenticators) {
        this(mapper, configs, httpClient, secrets, inProcessTransports, authenticators, null);
    }

    public McpClientRegistry(ObjectMapper mapper, Map<String, SdkConfig.McpConfig> configs,
                             OutboundHttpClient httpClient, SecretProvider secrets,
                             Map<String, McpTransport> inProcessTransports,
                             Map<String, McpAuthenticator> authenticators, McpProcessSandbox processSandbox) {
        this(mapper, configs, httpClient, secrets, inProcessTransports, authenticators, processSandbox,
                new SdkConfig.NetworkConfig());
    }

    public McpClientRegistry(ObjectMapper mapper, Map<String, SdkConfig.McpConfig> configs,
                             OutboundHttpClient httpClient, SecretProvider secrets,
                             Map<String, McpTransport> inProcessTransports,
                             Map<String, McpAuthenticator> authenticators, McpProcessSandbox processSandbox,
                             SdkConfig.NetworkConfig network) {
        this.mapper = McpRegistrySupport.require(mapper, "ObjectMapper");
        Map<String, SdkConfig.McpConfig> configured = configs == null ? Map.of() : configs;
        configured.forEach((id, config) -> {
            McpJsonRpc.requireText(id, "MCP server id");
            McpRegistrySupport.require(config, "MCP server configuration");
        });
        Map<String, SdkConfig.McpConfig> snapshots = new LinkedHashMap<>();
        configured.forEach((id, config) -> snapshots.put(id, McpRegistrySupport.snapshot(config)));
        this.configs = McpRegistrySupport.copy(snapshots);
        this.httpClient = httpClient;
        this.secrets = secrets;
        Map<String, McpTransport> supplied = inProcessTransports == null ? Map.of() : inProcessTransports;
        supplied.forEach((id, transport) -> McpJsonRpc.requireText(id, "In-process MCP server id"));
        this.inProcessTransports = Map.copyOf(supplied);
        Map<String, McpAuthenticator> suppliedAuthenticators = authenticators == null ? Map.of() : authenticators;
        suppliedAuthenticators.forEach((id, authenticator) -> {
            McpJsonRpc.requireText(id, "MCP authenticator name");
            McpRegistrySupport.require(authenticator, "MCP authenticator");
        });
        this.authenticators = Map.copyOf(suppliedAuthenticators);
        this.processSandbox = processSandbox;
        this.network = snapshot(network == null ? new SdkConfig.NetworkConfig() : network);
        snapshots.forEach((id, config) -> servers.put(id, new ServerEntry(id, config)));
    }

    /** Starts all enabled servers. Disabled servers are not validated, initialized, or opened. */
    public void start() {
        synchronized (lifecycleLock) {
            if (closed) throw McpJsonRpc.connection("MCP client registry is closed");
            validateEnabledServers();
            for (ServerEntry server : servers.values()) {
                if (!server.config.isEnabled() || "ready".equals(server.status)) continue;
                server.status = "starting";
                server.tools = List.of();
                McpTransport transport = null;
                try {
                    transport = createTransport(server);
                    McpInitializeResult initialized = transport.initialize(server.startupTimeout);
                    McpRegistrySupport.require(initialized, "MCP initialize result");
                    List<McpToolDefinition> discovered = transport.listTools(server.requestTimeout);
                    if (discovered == null) throw McpJsonRpc.protocol("MCP tools/list returned no result");
                    server.tools = normalizeTools(server, discovered);
                    server.initializeResult = initialized;
                    server.transport = transport;
                    server.status = "ready";
                } catch (SuperAgentException error) {
                    closeQuietly(transport);
                    fail(server, error);
                } catch (RuntimeException error) {
                    closeQuietly(transport);
                    fail(server, new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                            "MCP server startup failed", false));
                }
            }
        }
    }

    /** Returns the immutable, policy-filtered tool snapshot discovered at startup. */
    public List<McpToolDefinition> listTools(String serverId) {
        ServerEntry server = requireServer(serverId);
        if (closed || !"ready".equals(server.status)) {
            throw McpJsonRpc.connection("MCP server is not running");
        }
        return server.tools;
    }

    public Optional<McpToolDefinition> findTool(String serverId, String toolName) {
        ServerEntry server = servers.get(serverId);
        if (server == null || closed || !"ready".equals(server.status)) return Optional.empty();
        return server.tools.stream().filter(tool -> tool.name().equals(toolName)).findFirst();
    }

    public Map<String, Object> callTool(String serverId, String name, Map<String, Object> arguments) {
        return callTool(serverId, name, arguments, new CancellationToken());
    }

    public Map<String, Object> callTool(String serverId, String name, Map<String, Object> arguments,
                                        CancellationToken cancellation) {
        if (cancellation != null) cancellation.throwIfCancelled();
        ServerEntry server = requireServer(serverId);
        if (closed || !"ready".equals(server.status) || server.transport == null) {
            throw McpJsonRpc.connection("MCP server is not running");
        }
        McpToolDefinition tool = findTool(serverId, name)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "MCP tool not found"));
        Map<String, Object> input;
        try {
            input = McpJsonRpc.immutableMap(arguments == null ? Map.of() : arguments);
        } catch (SuperAgentException error) {
            throw new SuperAgentException(ErrorCode.TOOL_ARGUMENT_INVALID, "MCP tool arguments are not valid JSON");
        }
        try {
            Map<String, Object> result = server.transport.callTool(tool.name(), input, server.requestTimeout, cancellation);
            if (result == null) throw McpJsonRpc.protocol("MCP tools/call returned no result");
            return McpJsonRpc.immutableMap(result);
        } catch (SuperAgentException error) {
            boolean cancelledTransportClosed = cancellation != null && cancellation.isCancelled()
                    && !server.transport.reusableAfterCancellation();
            if (isConnectionFailure(error) || cancelledTransportClosed) {
                server.status = "failed:MCP_CONNECTION_FAILED";
                server.tools = List.of();
            }
            throw error;
        } catch (RuntimeException error) {
            server.status = "failed:TRANSPORT_ERROR";
            server.tools = List.of();
            throw McpJsonRpc.transport("MCP tool call failed");
        }
    }

    public String capabilityId(String serverId, String toolName) {
        ServerEntry server = requireServer(serverId);
        if (closed || !"ready".equals(server.status) || server.initializeResult == null) {
            throw McpJsonRpc.connection("MCP server is not running");
        }
        McpToolDefinition tool = findTool(serverId, toolName)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "MCP tool not found"));
        McpInitializeResult initialized = server.initializeResult;
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("transport", McpRegistrySupport.transport(server.config));
        identity.put("serverId", server.id);
        identity.put("protocolVersion", initialized.protocolVersion());
        identity.put("serverName", initialized.serverName());
        identity.put("serverVersion", initialized.serverVersion());
        identity.put("toolName", tool.name());
        identity.put("schemaHash", tool.schemaHash());
        return "mcp:" + McpJsonRpc.fingerprint(mapper, identity);
    }

    /** Safe lifecycle diagnostics. Raw server messages, URLs, and credentials are never included. */
    public Map<String, String> serverStatus() {
        Map<String, String> statuses = new TreeMap<>();
        synchronized (lifecycleLock) {
            servers.forEach((id, server) -> statuses.put(id,
                    "ready".equals(server.status) ? "connected" : server.status));
        }
        return Collections.unmodifiableMap(statuses);
    }

    public void close() {
        synchronized (lifecycleLock) {
            if (closed) return;
            closed = true;
            for (ServerEntry server : servers.values()) {
                closeQuietly(server.transport);
                server.transport = null;
                server.initializeResult = null;
                server.tools = List.of();
                if (!"disabled".equals(server.status)) server.status = "closed";
            }
        }
    }

    private void validateEnabledServers() {
        for (ServerEntry server : servers.values()) {
            if (!server.config.isEnabled()) {
                server.status = "disabled";
                continue;
            }
            server.startupTimeout = McpJsonRpc.configTimeout(server.config.getStartupTimeout());
            server.requestTimeout = McpJsonRpc.configTimeout(server.config.getRequestTimeout());
            String transport = McpRegistrySupport.transport(server.config);
            if ("stdio".equals(transport)) {
                if (!"trusted-preinstalled".equals(trust(server.config)) && processSandbox == null) {
                    throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                            "MCP untrusted stdio requires an explicitly supplied OS/container sandbox");
                }
                server.launchPlan = McpRegistrySupport.stdioLaunch(server.id, server.config, network);
            } else if ("in-process".equals(transport)) {
                if (!"trusted-preinstalled".equals(trust(server.config))) {
                    throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                            "MCP in-process transport requires trusted-preinstalled trust");
                }
                if (!inProcessTransports.containsKey(server.id) || inProcessTransports.get(server.id) == null) {
                    throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                            "MCP in-process transport was not explicitly supplied");
                }
            } else {
                McpRegistrySupport.httpUri(server.config.getUrl());
            }
        }
    }

    private McpTransport createTransport(ServerEntry server) {
        return switch (McpRegistrySupport.transport(server.config)) {
            case "stdio" -> new McpStdioTransport(server.id, mapper, server.launchPlan, processSandbox);
            case "streamable-http", "http" -> new McpHttpTransport(server.id, mapper, server.config,
                    httpClient, secrets, authenticators);
            case "in-process" -> inProcessTransports.get(server.id);
            default -> throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "MCP transport is not supported");
        };
    }

    private List<McpToolDefinition> normalizeTools(ServerEntry server, List<McpToolDefinition> discovered) {
        List<McpToolDefinition> normalized = new ArrayList<>();
        Set<String> names = new java.util.HashSet<>();
        Set<String> allowed = Set.copyOf(server.config.getAllowedTools() == null
                ? List.of() : server.config.getAllowedTools());
        for (McpToolDefinition definition : discovered) {
            McpRegistrySupport.require(definition, "MCP tool definition");
            String name = McpJsonRpc.requireText(definition.name(), "MCP tool name");
            if (!TOOL_NAME.matcher(name).matches() || !names.add(name)) {
                throw McpJsonRpc.protocol("MCP tool name is invalid or duplicated");
            }
            Map<String, Object> input;
            Map<String, Object> output;
            try {
                input = McpJsonRpc.schema(mapper.valueToTree(definition.inputSchema()), true);
                output = McpJsonRpc.schema(mapper.valueToTree(definition.outputSchema()), false);
            } catch (RuntimeException error) {
                if (error instanceof SuperAgentException exception) throw exception;
                throw McpJsonRpc.protocol("MCP tool schema is invalid");
            }
            String sideEffect = definition.sideEffect() == null ? "write" : definition.sideEffect();
            if (!SIDE_EFFECTS.contains(sideEffect)) throw McpJsonRpc.protocol("MCP tool side effect is invalid");
            boolean idempotent = definition.idempotent();
            Map<String, Object> policy = server.config.getToolPolicies() == null
                    ? Map.of() : server.config.getToolPolicies().get(name);
            if (policy != null) {
                Object configuredEffect = policy.get("side-effect");
                if (configuredEffect != null) {
                    if (!(configuredEffect instanceof String effect) || !SIDE_EFFECTS.contains(effect)) {
                        throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                                "MCP tool policy side effect is invalid");
                    }
                    if (sideEffectRank(effect) > sideEffectRank(sideEffect)) sideEffect = effect;
                }
                Object configuredIdempotent = policy.get("idempotent");
                if (configuredIdempotent != null) {
                    if (!(configuredIdempotent instanceof Boolean value)) {
                        throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                                "MCP tool policy idempotent must be boolean");
                    }
                    idempotent = idempotent && value;
                }
            }
            if (!allowed.isEmpty() && !allowed.contains(name)) continue;
            normalized.add(new McpToolDefinition(server.id, name, definition.description(), input, output,
                    sideEffect, idempotent, McpJsonRpc.schemaHash(mapper, input, output)));
        }
        return List.copyOf(normalized);
    }

    private ServerEntry requireServer(String serverId) {
        ServerEntry server = servers.get(serverId);
        if (server == null) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "MCP server not found");
        }
        return server;
    }

    private void fail(ServerEntry server, SuperAgentException error) {
        server.transport = null;
        server.initializeResult = null;
        server.tools = List.of();
        server.status = "failed:" + (error.getCode() == null ? ErrorCode.INTERNAL_ERROR.name() : error.getCode().name());
    }

    private static boolean isConnectionFailure(SuperAgentException error) {
        return error.getCode() == ErrorCode.TRANSPORT_ERROR || error.getCode() == ErrorCode.MCP_CONNECTION_FAILED
                || error.getCode() == ErrorCode.AUTH_FAILED || error.getCode() == ErrorCode.TOKEN_EXPIRED;
    }

    private static int sideEffectRank(String effect) {
        return switch (effect) {
            case "read" -> 0;
            case "external" -> 1;
            case "write" -> 2;
            default -> throw new IllegalArgumentException();
        };
    }

    private static String trust(SdkConfig.McpConfig config) {
        return config.getTrust() == null ? "" : config.getTrust().trim().toLowerCase(Locale.ROOT);
    }

    private static SdkConfig.NetworkConfig snapshot(SdkConfig.NetworkConfig source) {
        SdkConfig.NetworkConfig copy = new SdkConfig.NetworkConfig();
        copy.setAllowHosts(source.getAllowHosts());
        copy.setAllowCidrs(source.getAllowCidrs());
        copy.setAllowedPorts(source.getAllowedPorts());
        copy.setDenyPrivateNetworks(source.isDenyPrivateNetworks());
        copy.setAllowHttp(source.isAllowHttp());
        copy.setRedirects(source.getRedirects());
        return copy;
    }

    private static void closeQuietly(McpTransport transport) {
        if (transport == null) return;
        try {
            transport.close();
        } catch (RuntimeException ignored) {
            // One server must not prevent cleanup of the others.
        }
    }

    private static final class ServerEntry {
        private final String id;
        private final SdkConfig.McpConfig config;
        private volatile String status;
        private volatile Duration startupTimeout;
        private volatile Duration requestTimeout;
        private volatile McpTransport transport;
        private volatile McpProcessSandbox.Launch launchPlan;
        private volatile McpInitializeResult initializeResult;
        private volatile List<McpToolDefinition> tools = List.of();

        private ServerEntry(String id, SdkConfig.McpConfig config) {
            this.id = id;
            this.config = config;
            this.status = config.isEnabled() ? "not_started" : "disabled";
        }
    }
}
