package top.keiskei.superagent.cloudexample;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

public final class FakeModelServer {
    private FakeModelServer() { }

    public static void main(String[] args) throws IOException {
        int port = args.length == 0 ? 18081 : Integer.parseInt(args[0]);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                JsonNode request = new ObjectMapper().readTree(exchange.getRequestBody().readAllBytes());
                boolean streaming = request.path("stream").asBoolean();
                byte[] response = (streaming ? """
                        data: {"choices":[{"delta":{"content":"Hello from Spring Cloud LoadBalancer"}}]}

                        data: [DONE]

                        """ : """
                        {"id":"cloud-demo","choices":[{"message":{"role":"assistant","content":"Hello from Spring Cloud LoadBalancer"},"finish_reason":"stop"}]}
                        """).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        System.out.printf("Fake model service listening at http://127.0.0.1:%d/v1%n", port);
    }
}
