package top.keiskei.superagent.sdk.model.openai;

import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.ModelCapabilities;
import top.keiskei.superagent.sdk.core.ModelEvent;
import top.keiskei.superagent.sdk.core.ModelMessage;
import top.keiskei.superagent.sdk.core.ModelRequest;
import top.keiskei.superagent.sdk.core.ModelResponse;
import top.keiskei.superagent.sdk.core.ModelToolCall;
import top.keiskei.superagent.sdk.core.OutboundNetworkPolicy;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ToolDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiCompatibleModelProviderTest {
    private static final String API_KEY = "test-secret-do-not-log";

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<CapturedRequest> captured = new AtomicReference<>();
    private HttpServer server;
    private CompiledModel model;
    private ModelRequest request;
    private int status = 200;
    private String contentType = "application/json";
    private String responseBody = "";
    private long responseDelayMillis;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        model = new CompiledModel("default", "openai-compatible", "inline", "configured-model",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/", null, null,
                Map.of(), ModelCapabilities.defaults());
        request = new ModelRequest("default", "resolved-model",
                List.of(ModelMessage.system("Be helpful."), ModelMessage.user("Find the weather")),
                List.of(new ToolDescriptor("lookup", "Look up weather", Map.of(
                        "type", "object", "properties", Map.of("query", Map.of("type", "string"))),
                        "lookup", "read-only", true)),
                Map.of("temperature", 0.2, "topP", 0.8, "maxOutputTokens", 128), "high", Map.of(), Map.of());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void completesNonStreamingToolCallAndMapsRequest() throws Exception {
        status = 200;
        responseBody = """
                {"id":"chat-1","choices":[{"message":{"role":"assistant","content":null,
                "tool_calls":[{"id":"call-1","type":"function","function":{"name":"lookup",
                "arguments":"{\\"query\\":\\"weather\\",\\"limit\\":2}"}}]},"finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":12,"completion_tokens":4,"total_tokens":16}}
                """;

        ModelResponse response = provider().complete(request);

        assertThat(response.content()).isEmpty();
        assertThat(response.toolCalls()).containsExactly(new ModelToolCall("call-1", "lookup",
                Map.of("query", "weather", "limit", 2)));
        assertThat(response.usage()).containsEntry("total_tokens", 16);
        CapturedRequest http = captured.get();
        assertThat(http.path()).isEqualTo("/v1/chat/completions");
        assertThat(http.authorization()).isEqualTo("Bearer " + API_KEY);
        assertThat(http.contentType()).startsWith("application/json");
        JsonNode body = mapper.readTree(http.body());
        assertThat(body.path("model").asText()).isEqualTo("resolved-model");
        assertThat(body.path("stream").asBoolean()).isFalse();
        assertThat(body.path("messages").path(0).path("role").asText()).isEqualTo("system");
        assertThat(body.path("messages").path(1).path("content").asText()).isEqualTo("Find the weather");
        assertThat(body.path("tools").path(0).path("type").asText()).isEqualTo("function");
        assertThat(body.path("tools").path(0).path("function").path("name").asText()).isEqualTo("lookup");
        assertThat(body.path("tools").path(0).path("function").path("parameters").path("type").asText()).isEqualTo("object");
        assertThat(body.path("temperature").asDouble()).isEqualTo(0.2);
        assertThat(body.path("top_p").asDouble()).isEqualTo(0.8);
        assertThat(body.path("max_tokens").asInt()).isEqualTo(128);
        assertThat(body.path("reasoning_effort").asText()).isEqualTo("high");
    }

    @Test
    void serializesAssistantToolCallsAndToolResultsForMultiTurnRequests() throws Exception {
        status = 200;
        responseBody = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"done\"}}]}";
        ModelToolCall call = new ModelToolCall("call-1", "lookup", Map.of("query", "weather"));
        request = new ModelRequest("default", "resolved-model", List.of(
                ModelMessage.system("Be helpful."),
                ModelMessage.user("Find the weather"),
                ModelMessage.assistant("", List.of(call)),
                ModelMessage.tool("{\"forecast\":\"sunny\"}", call.id(), call.name())),
                request.tools(), request.sampling(), request.thinking(), request.outputSchema(), request.metadata());

        assertThat(provider().complete(request).content()).isEqualTo("done");

        JsonNode messages = mapper.readTree(captured.get().body()).path("messages");
        JsonNode assistant = messages.path(2);
        assertThat(assistant.path("role").asText()).isEqualTo("assistant");
        assertThat(assistant.path("content").asText()).isEmpty();
        assertThat(assistant.path("tool_calls").path(0).path("id").asText()).isEqualTo("call-1");
        assertThat(assistant.path("tool_calls").path(0).path("type").asText()).isEqualTo("function");
        assertThat(assistant.path("tool_calls").path(0).path("function").path("name").asText()).isEqualTo("lookup");
        assertThat(mapper.readTree(assistant.path("tool_calls").path(0).path("function").path("arguments").asText()))
                .isEqualTo(mapper.valueToTree(call.arguments()));
        assertThat(messages.path(3).path("role").asText()).isEqualTo("tool");
        assertThat(messages.path(3).path("tool_call_id").asText()).isEqualTo("call-1");
        assertThat(messages.path(3).path("name").asText()).isEqualTo("lookup");
    }

    @Test
    void streamsTextDeltasAndUsageUntilDone() throws Exception {
        status = 200;
        contentType = "text/event-stream";
        responseBody = """
                data: {"id":"chat-2","choices":[{"delta":{"role":"assistant","content":"Hel"}}]}

                data: {"id":"chat-2","choices":[{"delta":{"content":"lo "}}]}

                data: {"id":"chat-2","choices":[{"delta":{"content":"world"}}]}

                data: {"id":"chat-2","choices":[],"usage":{"prompt_tokens":8,"completion_tokens":3,"total_tokens":11}}

                data: [DONE]

                """;

        List<ModelEvent> events = provider().completeStream(request).collect(Collectors.toList());

        assertThat(events).hasSize(4);
        assertThat(events.subList(0, 3)).extracting(ModelEvent::type).containsOnly("message.delta");
        assertThat(events.subList(0, 3)).extracting(ModelEvent::delta).containsExactly("Hel", "lo ", "world");
        ModelEvent completed = events.get(3);
        assertThat(completed.type()).isEqualTo("completed");
        assertThat(completed.finalResponse().content()).isEqualTo("Hello world");
        assertThat(completed.finalResponse().toolCalls()).isEmpty();
        assertThat(completed.usage()).containsEntry("total_tokens", 11);
        assertThat(mapper.readTree(captured.get().body()).path("stream").asBoolean()).isTrue();
    }

    @Test
    void mergesStreamingToolCallArgumentFragments() {
        status = 200;
        contentType = "text/event-stream";
        responseBody = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-stream","function":{"name":"lookup","arguments":"{\\"query\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"weather\\","}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"limit\\":2}"}}]}}]}

                data: [DONE]

                """;

        List<ModelEvent> events = provider().completeStream(request).collect(Collectors.toList());

        assertThat(events).hasSize(2);
        assertThat(events.get(0).type()).isEqualTo("tool_call.completed");
        assertThat(events.get(0).toolCall()).isEqualTo(new ModelToolCall("call-stream", "lookup",
                Map.of("query", "weather", "limit", 2)));
        assertThat(events.get(1).finalResponse().toolCalls()).containsExactly(events.get(0).toolCall());
    }

    @Test
    void resolvesDynamicEndpointForEveryRequest() {
        status = 200;
        responseBody = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}";
        AtomicInteger resolutions = new AtomicInteger();
        CompiledModel dynamicModel = new CompiledModel("default", "openai-compatible", "remote", "configured-model",
                "lb://model-service/v1", null, null, Map.of(), ModelCapabilities.defaults());
        OpenAiCompatibleModelProvider provider = new OpenAiCompatibleModelProvider(dynamicModel, API_KEY, mapper,
                ignored -> {
                    resolutions.incrementAndGet();
                    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
                }, Duration.ofSeconds(10), Duration.ofSeconds(5), loopbackPolicy());

        assertThat(provider.complete(request).content()).isEqualTo("ok");
        assertThat(provider.complete(request).content()).isEqualTo("ok");
        assertThat(resolutions).hasValue(2);
        assertThat(captured.get().path()).isEqualTo("/v1/chat/completions");
    }

    @Test
    void mapsUnauthorizedWithoutExposingApiKey() {
        status = 401;
        responseBody = "{\"error\":{\"message\":\"invalid key\"}}";

        SuperAgentException error = catchModelError(() -> provider().complete(request));

        assertThat(error.getCode()).isEqualTo(ErrorCode.MODEL_AUTH_FAILED);
        assertThat(error.isRetryable()).isFalse();
        assertThat(error.getDetails()).containsEntry("status", 401);
        assertThat(error.getMessage()).doesNotContain(API_KEY);
    }

    @Test
    void mapsRateLimitedAsRetryable() {
        status = 429;
        responseBody = "{\"error\":{\"message\":\"slow down\"}}";

        SuperAgentException error = catchModelError(() -> provider().complete(request));

        assertThat(error.getCode()).isEqualTo(ErrorCode.MODEL_RATE_LIMITED);
        assertThat(error.isRetryable()).isTrue();
        assertThat(error.getDetails()).containsEntry("status", 429);
    }

    @Test
    void mapsReadTimeout() {
        status = 200;
        responseDelayMillis = 500;
        OpenAiCompatibleModelProvider provider = new OpenAiCompatibleModelProvider(model, API_KEY,
                mapper, null, Duration.ofSeconds(10), Duration.ofMillis(50), loopbackPolicy());

        SuperAgentException error = catchModelError(() -> provider.complete(request));

        assertThat(error.getCode()).isEqualTo(ErrorCode.MODEL_TIMEOUT);
        assertThat(error.isRetryable()).isTrue();
    }

    @Test
    void mapsMalformedResponseToProtocolValidationFailure() {
        status = 200;
        responseBody = "not-json";

        SuperAgentException error = catchModelError(() -> provider().complete(request));

        assertThat(error.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
    }

    @Test
    void rejectsStreamThatEndsWithoutDone() {
        status = 200;
        contentType = "text/event-stream";
        responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n";

        SuperAgentException error = catchModelError(() -> provider().completeStream(request).collect(Collectors.toList()));

        assertThat(error.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
    }

    private OpenAiCompatibleModelProvider provider() {
        return new OpenAiCompatibleModelProvider(model, API_KEY, mapper, null,
                Duration.ofSeconds(10), Duration.ofSeconds(5), loopbackPolicy());
    }

    private OutboundNetworkPolicy loopbackPolicy() {
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowHosts(List.of("127.0.0.1"));
        config.setAllowedPorts(List.of(server.getAddress().getPort()));
        config.setAllowHttp(true);
        config.setDenyPrivateNetworks(false);
        config.setRedirects("same-origin");
        return new OutboundNetworkPolicy(config);
    }

    private static SuperAgentException catchModelError(Runnable action) {
        Throwable error = assertThatThrownBy(action::run).isInstanceOf(SuperAgentException.class).actual();
        return (SuperAgentException) error;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            captured.set(new CapturedRequest(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            if (responseDelayMillis > 0) {
                try {
                    Thread.sleep(responseDelayMillis);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    private record CapturedRequest(String path, String authorization, String contentType, String body) { }
}
