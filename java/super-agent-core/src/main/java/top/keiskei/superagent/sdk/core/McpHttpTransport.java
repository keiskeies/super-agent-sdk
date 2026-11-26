package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** MCP Streamable HTTP transport using the SDK's SSRF-aware outbound HTTP client. */
final class McpHttpTransport implements McpTransport {
    private static final String ACCEPT = "application/json, text/event-stream";

    private final String serverId;
    private final ObjectMapper mapper;
    private final SdkConfig.McpConfig config;
    private final OutboundHttpClient httpClient;
    private final SecretProvider secrets;
    private final Map<String, McpAuthenticator> authenticators;
    private final URI uri;
    private final Object tokenLock = new Object();
    private final AtomicReference<CachedToken> tokenCache = new AtomicReference<>();
    private final AtomicLong ids = new AtomicLong();
    private volatile boolean closed;
    private volatile McpInitializeResult initializeResult;
    private volatile boolean initialized;
    private volatile String protocolVersion;
    private volatile String sessionId;

    McpHttpTransport(String serverId, ObjectMapper mapper, SdkConfig.McpConfig config, OutboundHttpClient httpClient,
                     SecretProvider secrets) {
        this(serverId, mapper, config, httpClient, secrets, Map.of());
    }

    McpHttpTransport(String serverId, ObjectMapper mapper, SdkConfig.McpConfig config, OutboundHttpClient httpClient,
                     SecretProvider secrets, Map<String, McpAuthenticator> authenticators) {
        this.serverId = McpJsonRpc.requireText(serverId, "MCP server id");
        this.mapper = McpRegistrySupport.require(mapper, "ObjectMapper");
        this.config = McpRegistrySupport.snapshot(McpRegistrySupport.require(config, "MCP configuration"));
        this.httpClient = McpRegistrySupport.require(httpClient, "OutboundHttpClient");
        this.secrets = secrets;
        Map<String, McpAuthenticator> supplied = authenticators == null ? Map.of() : authenticators;
        supplied.forEach((name, authenticator) -> {
            McpJsonRpc.requireText(name, "MCP authenticator name");
            McpRegistrySupport.require(authenticator, "MCP authenticator");
        });
        this.authenticators = Map.copyOf(supplied);
        this.uri = McpRegistrySupport.httpUri(config.getUrl());
    }

    @Override
    public synchronized McpInitializeResult initialize(Duration timeout) {
        McpJsonRpc.timeout(timeout);
        if (closed) throw McpJsonRpc.connection("MCP HTTP transport is closed");
        if (initialized) return initializeResult;
        if (initializeResult != null) throw McpJsonRpc.connection("MCP HTTP initialization is incomplete");
        long deadline = McpJsonRpc.remaining(timeout);
        String id = nextId();
        JsonNode result = McpJsonRpc.response(mapper,
                post("initialize", Map.of(
                        "protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                        "capabilities", Map.of("tools", Map.of()),
                        "clientInfo", Map.of("name", "super-agent-java", "version", "1.1")),
                        deadline, true, id), id);
        initializeResult = McpJsonRpc.initializeResult(result);
        protocolVersion = initializeResult.protocolVersion();
        post("notifications/initialized", Map.of(), deadline, false, null);
        initialized = true;
        return initializeResult;
    }

    @Override
    public List<McpToolDefinition> listTools(Duration timeout) {
        McpJsonRpc.timeout(timeout);
        requireInitialized();
        long deadline = McpJsonRpc.remaining(timeout);
        List<McpToolDefinition> tools = new ArrayList<>();
        Set<String> cursors = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            if (++pages > 100) throw McpJsonRpc.protocol("MCP tools/list pagination exceeds the page limit");
            Map<String, Object> params = cursor == null ? Map.of() : Map.of("cursor", cursor);
            String id = nextId();
            JsonNode result = McpJsonRpc.response(mapper, post("tools/list", params, deadline, true, id), id);
            if (result == null || !result.isObject()) throw McpJsonRpc.protocol("MCP tools/list result must be an object");
            tools.addAll(McpJsonRpc.tools(result, serverId, mapper));
            if (tools.size() > 10_000) throw McpJsonRpc.protocol("MCP tools/list exceeds the tool limit");
            cursor = McpJsonRpc.nextCursor(result);
            if (cursor != null && !cursors.add(cursor)) {
                throw McpJsonRpc.protocol("MCP tools/list cursor does not advance");
            }
        } while (cursor != null);
        return List.copyOf(tools);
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
        String id = nextId();
        JsonNode result = McpJsonRpc.response(mapper,
                post("tools/call", Map.of("name", toolName, "arguments", arguments == null ? Map.of() : arguments),
                        McpJsonRpc.remaining(timeout), true, id, cancellation), id);
        if (cancellation != null) cancellation.throwIfCancelled();
        return McpJsonRpc.toolResult(result);
    }

    @Override
    public void close() {
        closed = true;
        initialized = false;
        sessionId = null;
        tokenCache.set(null);
    }

    private void requireInitialized() {
        if (closed || !initialized || initializeResult == null) throw McpJsonRpc.connection("MCP HTTP transport is not initialized");
    }

    private String nextId() {
        return "mcp-" + ids.incrementAndGet();
    }

    private byte[] post(String method, Map<String, Object> params, long deadline, boolean expectResponse, String id) {
        return post(method, params, deadline, expectResponse, id, null);
    }

    private byte[] post(String method, Map<String, Object> params, long deadline, boolean expectResponse, String id,
                        CancellationToken cancellation) {
        if (closed) throw McpJsonRpc.connection("MCP HTTP transport is closed");
        if (cancellation != null) cancellation.throwIfCancelled();
        Object message = expectResponse
                ? McpJsonRpc.request(mapper, id, method, params)
                : McpJsonRpc.notification(mapper, method, params);
        byte[] payload = McpJsonRpc.serialize(mapper, message);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (cancellation != null) cancellation.throwIfCancelled();
                Map<String, String> headers = new LinkedHashMap<>();
                headers.putAll(authenticationHeaders(deadline, cancellation));
                headers.put("Content-Type", "application/json");
                headers.put("Accept", ACCEPT);
                if (protocolVersion != null) headers.put("MCP-Protocol-Version", protocolVersion);
                if (sessionId != null) headers.put("Mcp-Session-Id", sessionId);
                OutboundHttpClient.OutboundRequest request = new OutboundHttpClient.OutboundRequest(uri, "POST", headers,
                        payload, McpJsonRpc.durationUntil(deadline));
                var response = httpClient.send(request, cancellation);
                Runnable unregister = cancellation == null ? () -> { } : cancellation.onCancel(() -> {
                    try { response.body().close(); } catch (IOException ignored) { }
                });
                try (var body = response.body()) {
                    if (cancellation != null) cancellation.throwIfCancelled();
                    if (response.statusCode() == 401 && attempt == 0 && invalidatePresentedOAuthToken(headers)) {
                        continue;
                    }
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw httpStatus(response.statusCode());
                    }
                    String responseSession = header(response.headers(), "Mcp-Session-Id");
                    if (responseSession != null) sessionId = responseSession;
                    String mediaType = mediaType(header(response.headers(), "Content-Type"));
                    if (expectResponse && "text/event-stream".equals(mediaType)) {
                        return extractResponse(body, id, deadline, cancellation);
                    }
                    if (!mediaType.isEmpty() && !"application/json".equals(mediaType)
                            && !"text/event-stream".equals(mediaType)) {
                        throw McpJsonRpc.protocol("MCP HTTP response has an unsupported content type");
                    }
                    byte[] bytes = body.readNBytes(McpJsonRpc.MAX_RESPONSE_BYTES + 1);
                    if (bytes.length > McpJsonRpc.MAX_RESPONSE_BYTES) {
                        throw McpJsonRpc.protocol("MCP message exceeds the size limit");
                    }
                    if (!expectResponse) return bytes;
                    if (bytes.length == 0) throw McpJsonRpc.protocol("MCP HTTP response is empty");
                    return bytes;
                } finally {
                    unregister.run();
                }
            }
            throw McpJsonRpc.transport("MCP HTTP authentication retry limit exceeded");
        } catch (SuperAgentException error) {
            throw error;
        } catch (SocketTimeoutException error) {
            throw McpJsonRpc.transport("MCP HTTP request timed out");
        } catch (IOException error) {
            if (cancellation != null) cancellation.throwIfCancelled();
            throw McpJsonRpc.transport("MCP HTTP transport failed");
        } catch (RuntimeException error) {
            if (cancellation != null) cancellation.throwIfCancelled();
            throw McpJsonRpc.transport("MCP HTTP request failed");
        }
    }

    private byte[] extractResponse(InputStream body, String expectedId, long deadline, CancellationToken cancellation)
            throws IOException {
        BufferedInputStream input = new BufferedInputStream(body);
        StringBuilder data = new StringBuilder();
        int events = 0;
        while (true) {
            if (cancellation != null) cancellation.throwIfCancelled();
            if (System.nanoTime() >= deadline) throw McpJsonRpc.transport("MCP HTTP request timed out");
            byte[] bytes = readSseLine(input);
            if (bytes == null) break;
            String line = new String(bytes, StandardCharsets.UTF_8);
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    if (++events > McpJsonRpc.MAX_SSE_EVENTS) {
                        throw McpJsonRpc.protocol("MCP SSE response exceeds the event limit");
                    }
                    byte[] response = dispatchSseEvent(data, expectedId);
                    if (response != null) return response;
                }
                continue;
            }
            if (line.startsWith(":")) continue;
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            if (!"data".equals(field)) continue;
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) value = value.substring(1);
            if (data.length() + value.length() + 1 > McpJsonRpc.MAX_RESPONSE_BYTES) {
                throw McpJsonRpc.protocol("MCP SSE event exceeds the size limit");
            }
            if (!data.isEmpty()) data.append('\n');
            data.append(value);
        }
        if (data.length() > 0) {
            if (++events > McpJsonRpc.MAX_SSE_EVENTS) {
                throw McpJsonRpc.protocol("MCP SSE response exceeds the event limit");
            }
            byte[] response = dispatchSseEvent(data, expectedId);
            if (response != null) return response;
        }
        throw McpJsonRpc.protocol("MCP SSE response did not contain a matching JSON-RPC response");
    }

    private static byte[] readSseLine(InputStream input) throws IOException {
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
                        "MCP SSE line exceeds the size limit");
            }
            line.write(value);
        }
    }

    private static String mediaType(String contentType) {
        return contentType == null ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    }

    private byte[] dispatchSseEvent(StringBuilder data, String expectedId) {
        JsonNode event = McpJsonRpc.parse(mapper, data.toString().getBytes(StandardCharsets.UTF_8));
        data.setLength(0);
        McpJsonRpc.requireEnvelope(event);
        if (McpJsonRpc.isNotification(event)) return null;
        if (McpJsonRpc.isServerRequest(event)) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                    "This standalone MCP client does not accept server requests");
        }
        McpJsonRpc.validateResponse(event, expectedId);
        return McpJsonRpc.serialize(mapper, event);
    }

    private Map<String, String> authenticationHeaders(long deadline, CancellationToken cancellation) {
        SdkConfig.HandlerAuth auth = config.getAuth();
        if (auth == null) return Map.of();
        String type = auth.getType() == null ? "" : auth.getType().trim().toLowerCase(Locale.ROOT);
        if ("none".equals(type)) return Map.of();
        if ("oauth2-client-credentials".equals(type)) return Map.of("Authorization", "Bearer " + accessToken(deadline, cancellation));
        if ("custom".equals(type)) return customHeaders(auth.getAuthenticator());
        if (!Set.of("bearer", "basic").contains(type)) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                    "MCP HTTP authentication type is not supported");
        }
        String credential = credential(auth.getCredential());
        if (type.equals("bearer")) {
            if (credential.chars().anyMatch(Character::isWhitespace)) {
                throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP bearer credential is invalid");
            }
            return Map.of("Authorization", "Bearer " + credential);
        }
        int separator = credential.indexOf(':');
        if (separator <= 0 || credential.indexOf('\r') >= 0 || credential.indexOf('\n') >= 0) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP basic credential must be username:password");
        }
        return Map.of("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString(credential.getBytes(StandardCharsets.UTF_8)));
    }

    private Map<String, String> customHeaders(String name) {
        McpAuthenticator authenticator = authenticators.get(name);
        if (authenticator == null) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                    "MCP authenticator was not explicitly supplied");
        }
        Map<String, String> headers;
        try {
            headers = authenticator.headers(new McpAuthenticator.McpAuthenticationRequest(serverId, uri, protocolVersion));
        } catch (RuntimeException error) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP authentication failed");
        }
        if (headers == null) return Map.of();
        Map<String, String> validated = new LinkedHashMap<>();
        headers.forEach((header, value) -> {
            if (header == null || !header.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
                    || value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                    || Set.of("content-type", "accept", "host", "content-length", "connection",
                    "mcp-protocol-version", "mcp-session-id").contains(header.toLowerCase(Locale.ROOT))) {
                throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP authenticator returned invalid headers");
            }
            validated.put(header, value);
        });
        return Map.copyOf(validated);
    }

    private String accessToken(long deadline, CancellationToken cancellation) {
        CachedToken cached = tokenCache.get();
        if (cached != null && cached.expiresAt.isAfter(Instant.now())) return cached.value;
        synchronized (tokenLock) {
            cached = tokenCache.get();
            if (cached != null && cached.expiresAt.isAfter(Instant.now())) return cached.value;
            SdkConfig.HandlerAuth auth = config.getAuth();
            String clientId = credential(auth.getClientId());
            String clientSecret = credential(auth.getClientSecret());
            StringBuilder form = new StringBuilder();
            appendForm(form, "grant_type", "client_credentials");
            appendForm(form, "client_id", clientId);
            appendForm(form, "client_secret", clientSecret);
            for (String scope : auth.getScopes()) appendForm(form, "scope", scope);
            if (auth.getAudience() != null) appendForm(form, "audience", auth.getAudience());
            URI tokenUri = McpRegistrySupport.httpUri(auth.getTokenUrl());
            try {
                var response = httpClient.send(new OutboundHttpClient.OutboundRequest(tokenUri, "POST",
                        Map.of("Accept", "application/json"), form.toString().getBytes(StandardCharsets.UTF_8),
                        McpJsonRpc.durationUntil(deadline), "application/x-www-form-urlencoded"), cancellation);
                try (var body = response.body()) {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) throw tokenHttpStatus(response.statusCode());
                    byte[] bytes = body.readNBytes(McpJsonRpc.MAX_RESPONSE_BYTES + 1);
                    if (bytes.length == 0 || bytes.length > McpJsonRpc.MAX_RESPONSE_BYTES) {
                        throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP OAuth token response is invalid");
                    }
                    JsonNode token = McpJsonRpc.parse(mapper, bytes);
                    String value = token.path("access_token").asText("");
                    String tokenType = token.path("token_type").asText("Bearer");
                    JsonNode expiry = token.path("expires_in");
                    if (value.isBlank() || value.chars().anyMatch(Character::isWhitespace)
                            || !"bearer".equalsIgnoreCase(tokenType) || !expiry.isIntegralNumber()
                            || expiry.longValue() <= 0 || expiry.longValue() > 31_536_000) {
                        throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP OAuth token response is invalid");
                    }
                    Instant expiresAt = Instant.now().plusSeconds(Math.max(1, expiry.longValue() - 30));
                    CachedToken refreshed = new CachedToken(value, expiresAt);
                    tokenCache.set(refreshed);
                    return value;
                }
            } catch (SuperAgentException error) {
                throw error;
            } catch (IOException error) {
                if (cancellation != null) cancellation.throwIfCancelled();
                throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP OAuth token request failed");
            } catch (RuntimeException error) {
                if (cancellation != null) cancellation.throwIfCancelled();
                throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP OAuth token response is invalid");
            }
        }
    }

    private static void appendForm(StringBuilder form, String name, String value) {
        if (!form.isEmpty()) form.append('&');
        form.append(URLEncoder.encode(name, StandardCharsets.UTF_8))
                .append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    private static SuperAgentException tokenHttpStatus(int status) {
        if (status == 401 || status == 403) return new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP OAuth authentication failed");
        if (status == 429) return new SuperAgentException(ErrorCode.BACKPRESSURE, "MCP OAuth endpoint rate limit exceeded", true);
        if (status >= 500) return new SuperAgentException(ErrorCode.TRANSPORT_ERROR, "MCP OAuth endpoint is unavailable");
        return new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP OAuth token request was rejected");
    }

    private boolean invalidatePresentedOAuthToken(Map<String, String> headers) {
        SdkConfig.HandlerAuth auth = config.getAuth();
        if (auth == null || !"oauth2-client-credentials".equals(
                auth.getType() == null ? "" : auth.getType().trim().toLowerCase(Locale.ROOT))) return false;
        String authorization = headers.get("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) return false;
        CachedToken cached = tokenCache.get();
        if (cached == null || !cached.value.equals(authorization.substring("Bearer ".length()))) return false;
        tokenCache.compareAndSet(cached, null);
        return true;
    }

    private String credential(SdkConfig.SecretRef ref) {
        if (ref == null) throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP authentication credential is required");
        String value;
        if (ref.getProvider() != null && "literal".equalsIgnoreCase(ref.getProvider().trim())) {
            value = ref.getKey();
        } else {
            try {
                value = secrets.resolve(ref);
            } catch (RuntimeException error) {
                throw new SuperAgentException(ErrorCode.AUTH_FAILED,
                        "MCP authentication credential could not be resolved");
            }
        }
        if (value == null || value.isBlank()) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP authentication credential is empty");
        }
        return value;
    }

    private static SuperAgentException httpStatus(int status) {
        if (status == 401 || status == 403) {
            return new SuperAgentException(ErrorCode.AUTH_FAILED, "MCP HTTP authentication failed");
        }
        if (status == 429) return new SuperAgentException(ErrorCode.BACKPRESSURE, "MCP HTTP rate limit exceeded", true);
        if (status >= 500) return McpJsonRpc.transport("MCP HTTP server is unavailable");
        return new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, "MCP HTTP request was rejected");
    }

    private record CachedToken(String value, Instant expiresAt) { }

    private static String header(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (!entry.getKey().equalsIgnoreCase(name)) continue;
            for (String value : entry.getValue()) {
                if (value != null && !value.isBlank()) return value.trim();
            }
        }
        return null;
    }
}
