package top.keiskei.superagent.sdk.core;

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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static top.keiskei.superagent.sdk.core.OutboundHttpClient.OutboundRequest;
import static top.keiskei.superagent.sdk.core.OutboundHttpClient.OutboundResponse;

class OutboundHttpClientTest {
    private HttpServer server;
    private OutboundNetworkPolicy policy;
    private OutboundHttpClient client;
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> method = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowHosts(List.of("127.0.0.1"));
        config.setAllowedPorts(List.of(server.getAddress().getPort()));
        config.setAllowHttp(true);
        config.setDenyPrivateNetworks(false);
        config.setRedirects("follow");
        policy = new OutboundNetworkPolicy(config);
        client = new OutboundHttpClient(policy);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void rejectsDisallowedHostBeforeOpeningConnection() {
        server.createContext("/", exchange -> fail(exchange));
        OutboundRequest request = request(URI.create("http://localhost:" + server.getAddress().getPort() + "/"));

        assertThatThrownBy(() -> client.send(request)).isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.NETWORK_POLICY_DENIED);
    }

    @Test
    void followsSameOriginRedirectAndPreservesAuthorization() throws Exception {
        server.createContext("/start", exchange -> redirect(exchange, "/final"));
        server.createContext("/final", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, "ok");
        });

        assertThat(send("/start").statusCode()).isEqualTo(200);
        assertThat(authorization.get()).isEqualTo("Bearer secret");
    }

    @Test
    void rejectsRedirectsWhenPolicyDeniesThem() throws Exception {
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowHosts(List.of("127.0.0.1"));
        config.setAllowedPorts(List.of(server.getAddress().getPort()));
        config.setAllowHttp(true);
        config.setDenyPrivateNetworks(false);
        OutboundHttpClient restricted = new OutboundHttpClient(new OutboundNetworkPolicy(config));
        server.createContext("/start", exchange -> redirect(exchange, "/final"));

        assertThatThrownBy(() -> restricted.send(request(uri("/start"))))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("redirects are disabled");
    }

    @Test
    void stripsAuthorizationAcrossOrigins() throws Exception {
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/final", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, "ok");
        });
        target.start();
        try {
            SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
            config.setAllowHosts(List.of("127.0.0.1"));
            config.setAllowedPorts(List.of(server.getAddress().getPort(), target.getAddress().getPort()));
            config.setAllowHttp(true);
            config.setDenyPrivateNetworks(false);
            config.setRedirects("follow");
            OutboundHttpClient following = new OutboundHttpClient(new OutboundNetworkPolicy(config));
            server.createContext("/start", exchange -> redirect(exchange,
                    "http://127.0.0.1:" + target.getAddress().getPort() + "/final"));

            assertThat(following.send(request(uri("/start"))).statusCode()).isEqualTo(200);
            assertThat(authorization.get()).isNull();
        } finally {
            target.stop(0);
        }
    }

    @Test
    void preservesMethodAndBodyFor307And308Redirects() throws Exception {
        server.createContext("/start", exchange -> redirect(exchange, "/final", 307));
        server.createContext("/final", exchange -> {
            method.set(exchange.getRequestMethod());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "ok");
        });

        OutboundRequest request = new OutboundRequest(uri("/start"), "POST",
                Map.of("Authorization", "Bearer secret"), "payload".getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(5));
        assertThat(client.send(request).statusCode()).isEqualTo(200);
        assertThat(method.get()).isEqualTo("POST");
        assertThat(requestBody.get()).isEqualTo("payload");
    }

    @Test
    void enforcesRedirectLimit() throws Exception {
        server.createContext("/loop", exchange -> redirect(exchange, "/loop"));

        assertThatThrownBy(() -> client.send(request(uri("/loop"))))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("redirect limit");
    }

    @Test
    void rejectsKnownOversizedResponseBeforeReadingBody() throws Exception {
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(OutboundNetworkPolicy.maxResponseBytes() + 1));
            exchange.sendResponseHeaders(200, OutboundNetworkPolicy.maxResponseBytes() + 1);
            exchange.close();
        });

        assertThatThrownBy(() -> client.send(request(uri("/")))).isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("size limit");
    }

    @Test
    void boundsStreamingResponsesWithoutContentLength() throws Exception {
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[1024 * 1024];
            for (int index = 0; index <= OutboundNetworkPolicy.maxResponseBytes() / chunk.length; index++) {
                exchange.getResponseBody().write(chunk);
            }
            exchange.close();
        });

        OutboundResponse response = client.send(request(uri("/")));
        try (var body = response.body()) {
            assertThatThrownBy(() -> body.readAllBytes())
                    .isInstanceOf(SuperAgentException.class).hasMessageContaining("size limit");
        }
    }

    @Test
    void rejectsHeaderInjection() {
        assertThatThrownBy(() -> new OutboundRequest(uri("/"), "GET",
                Map.of("X-Test", "safe\r\nInjected: true"), new byte[0], Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("header");
    }

    private OutboundResponse send(String path) throws IOException {
        OutboundResponse response = client.send(request(uri(path)));
        try (var body = response.body()) {
            assertThat(new String(body.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("ok");
        }
        return response;
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private OutboundRequest request(URI uri) {
        return new OutboundRequest(uri, "GET", Map.of("Authorization", "Bearer secret"), new byte[0], Duration.ofSeconds(5));
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        redirect(exchange, location, 302);
    }

    private static void redirect(HttpExchange exchange, String location, int status) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void fail(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(500, -1);
        exchange.close();
        throw new AssertionError("Disallowed request reached the server");
    }
}
