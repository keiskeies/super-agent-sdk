package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class McpHttpTransportTest {
    private static final String SECRET = "bearer-secret-that-must-not-leak";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<RequestRecord> requests = Collections.synchronizedList(new ArrayList<>());
    private final List<TokenRequest> tokenRequests = Collections.synchronizedList(new ArrayList<>());
    private HttpServer server;
    private OutboundHttpClient httpClient;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        SdkConfig.NetworkConfig network = new SdkConfig.NetworkConfig();
        network.setAllowHosts(List.of("127.0.0.1"));
        network.setAllowedPorts(List.of(server.getAddress().getPort()));
        network.setAllowHttp(true);
        network.setDenyPrivateNetworks(false);
        httpClient = new OutboundHttpClient(new OutboundNetworkPolicy(network));
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void negotiatesInitializesPaginatesAndCallsOverJsonAndSse() throws Exception {
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            switch (request.method()) {
                case "initialize" -> {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "session-123");
                    respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                            Map.of("protocolVersion", "2025-03-26",
                                    "serverInfo", Map.of("name", "fake-mcp", "serverVersion", "2.0"),
                                    "capabilities", Map.of("tools", Map.of())))));
                }
                case "notifications/initialized" -> respond(exchange, 202, null, new byte[0]);
                case "tools/list" -> {
                    if (request.params().has("cursor")) {
                        respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                                Map.of("tools", List.of()))));
                    } else {
                        String json = mapper.writeValueAsString(rpcResult(request.id(), Map.of(
                                "nextCursor", "next-page",
                                "tools", List.of(Map.of(
                                        "name", "echo",
                                        "description", "Echo input",
                                        "inputSchema", Map.of("type", "object", "properties",
                                                Map.of("message", Map.of("type", "string"))),
                                        "annotations", Map.of("readOnlyHint", true, "idempotentHint", true))))));
                        int split = json.indexOf("\"tools\"");
                        String sse = ": keepalive\n\n"
                                + "event: message\n"
                                + "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{}}\n\n"
                                + "data: " + json.substring(0, split) + "\n"
                                + "data: " + json.substring(split) + "\n\n";
                        respond(exchange, 200, "text/event-stream; charset=utf-8", sse.getBytes(StandardCharsets.UTF_8));
                    }
                }
                case "tools/call" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                        Map.of("content", List.of(Map.of("type", "text", "text", "hello")),
                                "structuredContent", request.params().get("arguments"), "isError", false))));
                default -> respond(exchange, 500, "application/json", new byte[0]);
            }
        });
        SdkConfig.McpConfig config = config();
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("bearer");
        SdkConfig.SecretRef ref = new SdkConfig.SecretRef();
        ref.setProvider("env");
        ref.setKey("MCP_TOKEN");
        auth.setCredential(ref);
        config.setAuth(auth);
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config, httpClient, ignored -> SECRET);

        McpInitializeResult initialized = transport.initialize(Duration.ofSeconds(3));
        List<McpToolDefinition> tools = transport.listTools(Duration.ofSeconds(3));
        Map<String, Object> result = transport.callTool("echo", Map.of("message", "hello"), Duration.ofSeconds(3));
        transport.close();

        assertThat(initialized).isEqualTo(new McpInitializeResult("2025-03-26", "fake-mcp", "2.0"));
        assertThat(tools).singleElement().satisfies(tool -> {
            assertThat(tool.serverId()).isEqualTo("remote");
            assertThat(tool.name()).isEqualTo("echo");
            assertThat(tool.sideEffect()).isEqualTo("read");
            assertThat(tool.idempotent()).isTrue();
            assertThat(tool.schemaHash()).hasSize(64);
        });
        assertThat(result).containsEntry("isError", false);
        assertThat(requests).extracting(RequestRecord::method).containsExactly(
                "initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call");
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.accept()).isEqualTo("application/json, text/event-stream");
            assertThat(request.contentType()).startsWith("application/json");
            assertThat(request.authorization()).isEqualTo("Bearer " + SECRET);
        });
        assertThat(requests.get(0).protocol()).isNull();
        assertThat(requests.get(0).session()).isNull();
        assertThat(requests.subList(1, requests.size())).allSatisfy(request -> {
            assertThat(request.protocol()).isEqualTo("2025-03-26");
            assertThat(request.session()).isEqualTo("session-123");
        });
        assertThat(requests.get(1).id()).isNull();
        transport.close();
    }

    @Test
    void cancellationAbortsAnInFlightHttpToolCall() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            switch (request.method()) {
                case "initialize" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                        Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                "serverInfo", Map.of("name", "slow", "serverVersion", "1"),
                                "capabilities", Map.of("tools", Map.of())))));
                case "notifications/initialized" -> respond(exchange, 202, null, new byte[0]);
                case "tools/list" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                        Map.of("tools", List.of(Map.of("name", "echo", "inputSchema", Map.of("type", "object")))))));
                case "tools/call" -> {
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                    respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                            Map.of("content", List.of()))));
                }
                default -> respond(exchange, 500, "application/json", new byte[0]);
            }
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config(), httpClient, null);
        transport.initialize(Duration.ofSeconds(3));
        CancellationToken token = new CancellationToken();
        CompletableFuture<Map<String, Object>> call = CompletableFuture.supplyAsync(() ->
                transport.callTool("echo", Map.of(), Duration.ofSeconds(10), token));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            token.cancel();
            Throwable failure = catchThrowable(() -> call.get(2, TimeUnit.SECONDS));
            assertThat(failure).isInstanceOf(java.util.concurrent.ExecutionException.class);
            assertThat(failure.getCause()).isInstanceOf(SuperAgentException.class);
            assertThat(((SuperAgentException) failure.getCause()).getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        } finally {
            release.countDown();
            transport.close();
        }
    }

    @Test
    void returnsFromSseBeforeTheServerClosesTheStream() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch sendResponse = new CountDownLatch(1);
        CountDownLatch closeResponse = new CountDownLatch(1);
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            switch (request.method()) {
                case "initialize" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                        Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                "serverInfo", Map.of("name", "streaming", "serverVersion", "1"),
                                "capabilities", Map.of("tools", Map.of())))));
                case "notifications/initialized" -> respond(exchange, 202, null, new byte[0]);
                case "tools/call" -> {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    var output = exchange.getResponseBody();
                    output.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    entered.countDown();
                    try {
                        sendResponse.await(5, TimeUnit.SECONDS);
                        String json = mapper.writeValueAsString(rpcResult(request.id(), Map.of(
                                "content", List.of(Map.of("type", "text", "text", "streamed")), "isError", false)));
                        output.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        closeResponse.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                }
                default -> respond(exchange, 500, "application/json", new byte[0]);
            }
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config(), httpClient, null);
        transport.initialize(Duration.ofSeconds(3));
        CompletableFuture<Map<String, Object>> call = CompletableFuture.supplyAsync(() ->
                transport.callTool("echo", Map.of(), Duration.ofSeconds(5)));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            sendResponse.countDown();
            assertThat(call.get(2, TimeUnit.SECONDS)).containsEntry("isError", false);
        } finally {
            sendResponse.countDown();
            closeResponse.countDown();
            transport.close();
        }
    }

    @Test
    void oauthTokenRequestsAreFormEncodedCachedAndAttachedToMcpRequests() throws Exception {
        server.createContext("/token", exchange -> {
            tokenRequests.add(new TokenRequest(exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(Map.of(
                    "access_token", "oauth-token", "token_type", "Bearer", "expires_in", 120)));
        });
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            switch (request.method()) {
                case "initialize" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                        Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                "serverInfo", Map.of("name", "oauth", "serverVersion", "1"),
                                "capabilities", Map.of("tools", Map.of())))));
                case "notifications/initialized" -> respond(exchange, 202, null, new byte[0]);
                case "tools/list" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(
                        rpcResult(request.id(), Map.of("tools", List.of()))));
                default -> respond(exchange, 500, null, new byte[0]);
            }
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, oauthConfig(), httpClient, null);

        transport.initialize(Duration.ofSeconds(3));
        transport.listTools(Duration.ofSeconds(3));

        assertThat(tokenRequests).singleElement().satisfies(token -> {
            assertThat(token.contentType()).startsWith("application/x-www-form-urlencoded");
            assertThat(token.body()).isEqualTo("grant_type=client_credentials&client_id=client+id"
                    + "&client_secret=client%26secret&scope=read+write&scope=admin"
                    + "&audience=https%3A%2F%2Faudience.example.test%2F");
        });
        assertThat(requests).hasSize(3).allSatisfy(request ->
                assertThat(request.authorization()).isEqualTo("Bearer oauth-token"));
        transport.close();
    }

    @Test
    void oauthRefreshesOnceAfterRejectionWithoutReplayingIndefinitely() throws Exception {
        AtomicInteger issued = new AtomicInteger();
        AtomicInteger lists = new AtomicInteger();
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int number = issued.incrementAndGet();
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(Map.of(
                    "access_token", "token-" + number, "token_type", "Bearer", "expires_in", 120)));
        });
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            switch (request.method()) {
                case "initialize" -> {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "session-ok");
                    respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                            Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                    "serverInfo", Map.of("name", "oauth", "serverVersion", "1"),
                                    "capabilities", Map.of("tools", Map.of())))));
                }
                case "notifications/initialized" -> respond(exchange, 202, null, new byte[0]);
                case "tools/list" -> {
                    int number = lists.incrementAndGet();
                    if (number == 1 || number >= 3) {
                        exchange.getResponseHeaders().set("Mcp-Session-Id", "forged-session");
                        respond(exchange, 401, "application/json", SECRET.getBytes(StandardCharsets.UTF_8));
                    } else {
                        respond(exchange, 200, "application/json", mapper.writeValueAsBytes(
                                rpcResult(request.id(), Map.of("tools", List.of()))));
                    }
                }
                default -> respond(exchange, 500, null, new byte[0]);
            }
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, oauthConfig(), httpClient, null);

        transport.initialize(Duration.ofSeconds(3));
        assertThat(transport.listTools(Duration.ofSeconds(3))).isEmpty();
        assertThatThrownBy(() -> transport.listTools(Duration.ofSeconds(3)))
                .isInstanceOfSatisfying(SuperAgentException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.AUTH_FAILED);
                    assertThat(error.getMessage()).doesNotContain(SECRET);
                });

        assertThat(issued).hasValue(3);
        assertThat(requests).extracting(RequestRecord::authorization).containsExactly(
                "Bearer token-1", "Bearer token-1", "Bearer token-1", "Bearer token-2", "Bearer token-2", "Bearer token-3");
        assertThat(requests.subList(1, requests.size())).allSatisfy(request ->
                assertThat(request.session()).isEqualTo("session-ok"));
        transport.close();
    }

    @Test
    void oauthTokensRefreshAfterTheExpirySkew() throws Exception {
        AtomicInteger issued = new AtomicInteger();
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int number = issued.incrementAndGet();
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(Map.of(
                    "access_token", "token-" + number, "token_type", "Bearer", "expires_in", 30)));
        });
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                    request.method().equals("initialize")
                            ? Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                    "serverInfo", Map.of("name", "oauth", "serverVersion", "1"),
                                    "capabilities", Map.of("tools", Map.of()))
                            : Map.of("tools", List.of()))));
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, oauthConfig(), httpClient, null);

        transport.initialize(Duration.ofSeconds(3));
        transport.listTools(Duration.ofSeconds(3));
        Thread.sleep(1_100);
        transport.listTools(Duration.ofSeconds(3));

        assertThat(issued).hasValue(2);
        assertThat(requests).extracting(RequestRecord::authorization).containsExactly(
                "Bearer token-1", "Bearer token-1", "Bearer token-1", "Bearer token-2");
        transport.close();
    }

    @Test
    void oauthTokenRequestsUseTheOutboundNetworkPolicy() {
        SdkConfig.McpConfig config = oauthConfig();
        config.getAuth().setTokenUrl("http://localhost:" + server.getAddress().getPort() + "/token");
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config, httpClient, null);

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(3)))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.NETWORK_POLICY_DENIED);
        assertThat(tokenRequests).isEmpty();
        assertThat(requests).isEmpty();
        transport.close();
    }

    @Test
    void oauthTokenRefreshHonorsCancellation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger issued = new AtomicInteger();
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (issued.incrementAndGet() == 1) {
                respond(exchange, 200, "application/json", mapper.writeValueAsBytes(Map.of(
                        "access_token", "initial", "token_type", "Bearer", "expires_in", 1)));
                return;
            }
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(Map.of(
                    "access_token", "unused", "token_type", "Bearer", "expires_in", 60)));
        });
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            switch (request.method()) {
                case "initialize" -> respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                        Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                "serverInfo", Map.of("name", "oauth", "serverVersion", "1"),
                                "capabilities", Map.of("tools", Map.of())))));
                case "notifications/initialized" -> respond(exchange, 202, null, new byte[0]);
                default -> respond(exchange, 500, null, new byte[0]);
            }
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, oauthConfig(), httpClient, null);
        transport.initialize(Duration.ofSeconds(3));
        Thread.sleep(1_100);
        CancellationToken cancellation = new CancellationToken();
        CompletableFuture<Map<String, Object>> call = CompletableFuture.supplyAsync(() ->
                transport.callTool("echo", Map.of(), Duration.ofSeconds(10), cancellation));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            cancellation.cancel();
            Throwable failure = catchThrowable(() -> call.get(2, TimeUnit.SECONDS));
            assertThat(failure).isInstanceOf(java.util.concurrent.ExecutionException.class);
            assertThat(failure.getCause()).isInstanceOfSatisfying(SuperAgentException.class, error ->
                    assertThat(error.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT));
            assertThat(requests).extracting(RequestRecord::method).containsExactly("initialize", "notifications/initialized");
        } finally {
            release.countDown();
            transport.close();
        }
    }

    @Test
    void rejectsInvalidOAuthTokenResponsesWithoutLeakingCredentials() throws Exception {
        AtomicInteger variant = new AtomicInteger();
        server.createContext("/token", exchange -> {
            tokenRequests.add(new TokenRequest(exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] response = switch (variant.getAndIncrement()) {
                case 0 -> ("not-json-" + SECRET).getBytes(StandardCharsets.UTF_8);
                case 1 -> mapper.writeValueAsBytes(Map.of("token_type", "Bearer", "expires_in", 60));
                case 2 -> mapper.writeValueAsBytes(Map.of("access_token", "bad token", "expires_in", 60));
                case 3 -> mapper.writeValueAsBytes(Map.of("access_token", SECRET, "token_type", "MAC", "expires_in", 60));
                case 4 -> mapper.writeValueAsBytes(Map.of("access_token", SECRET, "expires_in", 0));
                case 5 -> mapper.writeValueAsBytes(Map.of("access_token", SECRET, "expires_in", "60"));
                default -> mapper.writeValueAsBytes(Map.of("access_token", SECRET, "expires_in", 31_536_001));
            };
            respond(exchange, 200, "application/json", response);
        });

        for (int attempt = 0; attempt < 7; attempt++) {
            McpHttpTransport transport = new McpHttpTransport("remote", mapper, oauthConfig(), httpClient, null);
            assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(3)))
                    .isInstanceOfSatisfying(SuperAgentException.class, error -> {
                        assertThat(error.getMessage()).doesNotContain(SECRET);
                        assertThat(error.getDetails().toString()).doesNotContain(SECRET);
                    });
            transport.close();
        }
        assertThat(tokenRequests).hasSize(7);
        assertThat(requests).isEmpty();
    }

    @Test
    void mapsOAuthAuthenticationStatusWithoutLeakingTheResponse() throws Exception {
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 401, "application/json", SECRET.getBytes(StandardCharsets.UTF_8));
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, oauthConfig(), httpClient, null);

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(3)))
                .isInstanceOfSatisfying(SuperAgentException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.AUTH_FAILED);
                    assertThat(error.getMessage()).doesNotContain(SECRET);
                    assertThat(error.getDetails().toString()).doesNotContain(SECRET);
                });
        assertThat(requests).isEmpty();
        transport.close();
    }

    @Test
    void suppliesCustomAuthenticatorHeadersAndRequestMetadata() throws Exception {
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                    request.method().equals("initialize")
                            ? Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                                    "serverInfo", Map.of("name", "custom", "serverVersion", "1"),
                                    "capabilities", Map.of("tools", Map.of()))
                            : Map.of("tools", List.of()))));
        });
        SdkConfig.McpConfig config = config();
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("custom");
        auth.setAuthenticator("host-auth");
        config.setAuth(auth);
        AtomicReference<McpAuthenticator.McpAuthenticationRequest> observed = new AtomicReference<>();
        McpAuthenticator authenticator = request -> {
            observed.set(request);
            return Map.of("X-Api-Key", "host-key");
        };
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config, httpClient, null,
                Map.of("host-auth", authenticator));

        transport.initialize(Duration.ofSeconds(3));
        transport.listTools(Duration.ofSeconds(3));

        assertThat(observed.get()).isEqualTo(new McpAuthenticator.McpAuthenticationRequest(
                "remote", URI.create(url()), McpJsonRpc.REQUESTED_PROTOCOL_VERSION));
        assertThat(requests).hasSize(3).allSatisfy(request ->
                assertThat(request.apiKey()).isEqualTo("host-key"));
        transport.close();
    }

    @Test
    void customAuthenticatorFailuresAreSanitizedAndProtocolHeadersAreRejected() {
        SdkConfig.McpConfig config = config();
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("custom");
        auth.setAuthenticator("host-auth");
        config.setAuth(auth);
        McpHttpTransport missing = new McpHttpTransport("remote", mapper, config, httpClient, null, Map.of());
        assertThatThrownBy(() -> missing.initialize(Duration.ofSeconds(3)))
                .isInstanceOfSatisfying(SuperAgentException.class, error ->
                        assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_REFERENCE_NOT_FOUND));
        missing.close();

        McpHttpTransport protectedHeader = new McpHttpTransport("remote", mapper, config, httpClient, null,
                Map.of("host-auth", ignored -> Map.of("Mcp-Session-Id", "forged")));
        assertThatThrownBy(() -> protectedHeader.initialize(Duration.ofSeconds(3)))
                .isInstanceOfSatisfying(SuperAgentException.class, error ->
                        assertThat(error.getCode()).isEqualTo(ErrorCode.AUTH_FAILED));
        protectedHeader.close();

        McpHttpTransport failing = new McpHttpTransport("remote", mapper, config, httpClient, null,
                Map.of("host-auth", ignored -> { throw new IllegalStateException(SECRET); }));
        assertThatThrownBy(() -> failing.initialize(Duration.ofSeconds(3)))
                .isInstanceOfSatisfying(SuperAgentException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.AUTH_FAILED);
                    assertThat(error.getMessage()).doesNotContain(SECRET);
                    assertThat(error.getDetails().toString()).doesNotContain(SECRET);
                });
        failing.close();
        assertThat(requests).isEmpty();
    }

    @Test
    void mapsBasicLiteralCredentialWithoutExposingIt() throws Exception {
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                    Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION,
                            "serverInfo", Map.of("name", "basic", "serverVersion", "1"),
                            "capabilities", Map.of("tools", Map.of())))));
        });
        SdkConfig.McpConfig config = config();
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("basic");
        SdkConfig.SecretRef literal = new SdkConfig.SecretRef();
        literal.setProvider("literal");
        literal.setKey("user:pässword");
        auth.setCredential(literal);
        config.setAuth(auth);
        McpHttpTransport transport = new McpHttpTransport("basic", mapper, config, httpClient, null);

        transport.initialize(Duration.ofSeconds(3));

        assertThat(requests.get(0).authorization()).isEqualTo("Basic " + Base64.getEncoder()
                .encodeToString("user:pässword".getBytes(StandardCharsets.UTF_8)));
        transport.close();
    }

    @Test
    void sanitizesSecretResolutionFailuresBeforeSendingARequest() {
        SdkConfig.McpConfig config = config();
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("bearer");
        SdkConfig.SecretRef ref = new SdkConfig.SecretRef();
        ref.setProvider("env");
        ref.setKey("MCP_TOKEN");
        auth.setCredential(ref);
        config.setAuth(auth);
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config, httpClient,
                ignored -> { throw new SuperAgentException(ErrorCode.AUTH_FAILED, SECRET); });

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(3)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageNotContaining(SECRET)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.AUTH_FAILED);
        assertThat(requests).isEmpty();
        transport.close();
    }

    @Test
    void mapsServerJsonRpcErrorsToSafeExceptions() throws Exception {
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            ObjectNode error = rpcResult(request.id(), Map.of());
            error.remove("result");
            error.putObject("error").put("code", -32600).put("message", SECRET);
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(error));
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config(), httpClient, null);

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(3)))
                .isInstanceOfSatisfying(SuperAgentException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
                    assertThat(failure.getMessage()).doesNotContain(SECRET);
                    assertThat(failure.getDetails().toString()).doesNotContain(SECRET);
                });
        transport.close();
    }

    @Test
    void rejectsUnsupportedNegotiatedProtocolVersion() throws Exception {
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                    Map.of("protocolVersion", "2099-01-01",
                            "serverInfo", Map.of("name", "future", "serverVersion", "1"),
                            "capabilities", Map.of("tools", Map.of())))));
        });
        McpHttpTransport transport = new McpHttpTransport("remote", mapper, config(), httpClient, null);

        assertThatThrownBy(() -> transport.initialize(Duration.ofSeconds(3)))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.PROTOCOL_VERSION_UNSUPPORTED);
        transport.close();
    }

    @Test
    void validatesInitializeShapeAndIsolatesProtocolFailureInRegistry() throws Exception {
        server.createContext("/mcp", exchange -> {
            RequestRecord request = capture(exchange);
            respond(exchange, 200, "application/json", mapper.writeValueAsBytes(rpcResult(request.id(),
                    Map.of("protocolVersion", McpJsonRpc.REQUESTED_PROTOCOL_VERSION))));
        });
        SdkConfig.McpConfig config = config();
        McpClientRegistry registry = new McpClientRegistry(mapper, Map.of("remote", config), httpClient, null, Map.of());

        registry.start();

        assertThat(registry.serverStatus()).containsEntry("remote", "failed:PROTOCOL_VALIDATION_FAILED");
        registry.close();
    }

    @Test
    void mapsHttpAuthenticationFailureAndRegistryReportsOnlySafeStatus() throws Exception {
        server.createContext("/mcp", exchange -> {
            capture(exchange);
            respond(exchange, 401, "application/json", SECRET.getBytes(StandardCharsets.UTF_8));
        });
        SdkConfig.McpConfig config = config();
        config.setUrl(url());
        McpClientRegistry registry = new McpClientRegistry(mapper, Map.of("remote", config), httpClient, null, Map.of());

        registry.start();

        assertThat(registry.serverStatus()).containsEntry("remote", "failed:AUTH_FAILED");
        assertThat(registry.serverStatus().toString()).doesNotContain(SECRET);
        registry.close();
    }

    private SdkConfig.McpConfig config() {
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("streamable-http");
        config.setTrust("remote-service");
        config.setUrl(url());
        return config;
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    private SdkConfig.McpConfig oauthConfig() {
        SdkConfig.McpConfig config = config();
        SdkConfig.HandlerAuth auth = new SdkConfig.HandlerAuth();
        auth.setType("oauth2-client-credentials");
        auth.setTokenUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/token");
        auth.setClientId(secret("client id"));
        auth.setClientSecret(secret("client&secret"));
        auth.setScopes(List.of("read write", "admin"));
        auth.setAudience("https://audience.example.test/");
        config.setAuth(auth);
        return config;
    }

    private static SdkConfig.SecretRef secret(String value) {
        SdkConfig.SecretRef secret = new SdkConfig.SecretRef();
        secret.setProvider("literal");
        secret.setKey(value);
        return secret;
    }

    private RequestRecord capture(HttpExchange exchange) throws IOException {
        JsonNode json = mapper.readTree(exchange.getRequestBody().readAllBytes());
        RequestRecord request = new RequestRecord(json.path("method").asText(),
                json.has("id") ? json.get("id").asText() : null, json.path("params"),
                exchange.getRequestHeaders().getFirst("Accept"),
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"),
                exchange.getRequestHeaders().getFirst("Mcp-Session-Id"),
                exchange.getRequestHeaders().getFirst("Content-Type"),
                exchange.getRequestHeaders().getFirst("X-Api-Key"));
        requests.add(request);
        return request;
    }

    private ObjectNode rpcResult(String id, Map<String, Object> result) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.set("result", mapper.valueToTree(result));
        return response;
    }

    private static void respond(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        if (contentType != null) exchange.getResponseHeaders().set("Content-Type", contentType);
        if (body.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    private record RequestRecord(String method, String id, JsonNode params, String accept, String authorization,
                                 String protocol, String session, String contentType, String apiKey) { }
    private record TokenRequest(String contentType, String body) { }
}
