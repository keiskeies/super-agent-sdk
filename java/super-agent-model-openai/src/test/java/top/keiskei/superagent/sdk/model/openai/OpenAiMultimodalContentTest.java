package top.keiskei.superagent.sdk.model.openai;

import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.ModelCapabilities;
import top.keiskei.superagent.sdk.core.ModelContentPart;
import top.keiskei.superagent.sdk.core.ModelMessage;
import top.keiskei.superagent.sdk.core.ModelRequest;
import top.keiskei.superagent.sdk.core.ModelResponse;
import top.keiskei.superagent.sdk.core.ModelToolCall;
import top.keiskei.superagent.sdk.core.OutboundNetworkPolicy;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiMultimodalContentTest {
    private static final String API_KEY = "test-secret-do-not-log";

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private final AtomicInteger requestCount = new AtomicInteger();
    private HttpServer server;
    private String responseBody = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}";

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void preservesLegacyStringContentSerialization() throws Exception {
        ModelToolCall call = new ModelToolCall("call-1", "lookup", Map.of("query", "weather"));
        ModelRequest request = request(List.of(
                ModelMessage.system("Be helpful."),
                ModelMessage.user("Find the weather"),
                ModelMessage.assistant("", List.of(call)),
                ModelMessage.tool("sunny", call.id(), call.name())));

        assertThat(provider(false).complete(request).content()).isEqualTo("ok");

        JsonNode messages = mapper.readTree(requestBody.get()).path("messages");
        assertThat(messages.path(0).path("content").asText()).isEqualTo("Be helpful.");
        assertThat(messages.path(1).path("content").asText()).isEqualTo("Find the weather");
        assertThat(messages.path(2).path("content").asText()).isEmpty();
        assertThat(messages.path(2).path("tool_calls").path(0).path("id").asText()).isEqualTo("call-1");
        assertThat(messages.path(3).path("content").asText()).isEqualTo("sunny");
        assertThat(messages.path(3).path("tool_call_id").asText()).isEqualTo("call-1");
    }

    @Test
    void serializesMultipartTextAndImageDataUrl() throws Exception {
        ModelToolCall call = new ModelToolCall("call-1", "lookup", Map.of("query", "weather"));
        ModelRequest request = request(List.of(
                ModelMessage.system("Be helpful."),
                ModelMessage.user(List.of(
                        ModelContentPart.text("Describe this image"),
                        ModelContentPart.image("AAEC/w==", " image/png "))),
                new ModelMessage("assistant", null, null, null, List.of(call),
                        List.of(ModelContentPart.text("I will inspect it.")))));

        assertThat(provider(true).complete(request).content()).isEqualTo("ok");

        JsonNode body = mapper.readTree(requestBody.get());
        JsonNode messages = body.path("messages");
        assertThat(messages.path(0).path("content").asText()).isEqualTo("Be helpful.");
        JsonNode content = messages.path(1).path("content");
        assertThat(content.isArray()).isTrue();
        assertThat(content).hasSize(2);
        assertThat(content.path(0)).isEqualTo(mapper.valueToTree(
                Map.of("type", "text", "text", "Describe this image")));
        assertThat(content.path(1)).isEqualTo(mapper.valueToTree(Map.of(
                "type", "image_url",
                "image_url", Map.of("url", "data:image/png;base64,AAEC/w=="))));
        assertThat(messages.path(2).path("content").path(0).path("text").asText())
                .isEqualTo("I will inspect it.");
        assertThat(messages.path(2).path("tool_calls").path(0).path("function").path("name").asText())
                .isEqualTo("lookup");
        assertThat(body.path("reasoning_effort").asText()).isEqualTo("high");
    }

    @Test
    void rejectsImagePartsWhenModelLacksImageCapability() {
        ModelRequest request = request(List.of(ModelMessage.user(List.of(
                ModelContentPart.image("c2VjcmV0LWltYWdl", "image/png")))));

        SuperAgentException error = catchModelError(() -> provider(false).complete(request));

        assertThat(error.getCode()).isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
        assertThat(error.getMessage()).isEqualTo("Model does not support image content");
        assertThat(error.getMessage()).doesNotContain("c2VjcmV0LWltYWdl", API_KEY);
        assertThat(error.isRetryable()).isFalse();
        assertThat(requestCount).hasValue(0);
    }

    @Test
    void rejectsUnextractedFilePartsWithoutSendingBytes() {
        String fileData = "c2VjcmV0LWZpbGUtYnl0ZXM=";
        ModelRequest request = request(List.of(ModelMessage.user(List.of(
                ModelContentPart.text("Read the attachment"),
                ModelContentPart.file("private.txt", "text/plain", fileData)))));

        SuperAgentException error = catchModelError(() -> provider(true).complete(request));

        assertThat(error.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
        assertThat(error.getMessage()).isEqualTo(
                "File content must be extracted to text by the runtime before model invocation");
        assertThat(error.getMessage()).doesNotContain(fileData, "private.txt", API_KEY);
        assertThat(error.getDetails()).isEmpty();
        assertThat(requestCount).hasValue(0);
    }

    @Test
    void parsesToolCallResponseForMultipartRequest() throws Exception {
        responseBody = """
                {"id":"chat-1","choices":[{"message":{"role":"assistant","content":"I will check.",
                "tool_calls":[{"id":"call-1","type":"function","function":{"name":"lookup",
                "arguments":"{\\"query\\":\\"weather\\",\\"limit\\":2}"}}]},"finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":12,"completion_tokens":4,"total_tokens":16}}
                """;
        ModelRequest request = request(List.of(ModelMessage.user(
                List.of(ModelContentPart.text("Find the weather")))));

        ModelResponse response = provider(false).complete(request);

        assertThat(response.content()).isEqualTo("I will check.");
        assertThat(response.toolCalls()).containsExactly(new ModelToolCall("call-1", "lookup",
                Map.of("query", "weather", "limit", 2)));
        assertThat(response.usage()).containsEntry("total_tokens", 16);
        assertThat(mapper.readTree(requestBody.get()).path("messages").path(0).path("content").isArray())
                .isTrue();
    }

    private ModelRequest request(List<ModelMessage> messages) {
        return new ModelRequest("default", "resolved-model", messages, List.of(),
                Map.of("temperature", 0.2, "topP", 0.8, "maxOutputTokens", 128), "high", Map.of(), Map.of());
    }

    private OpenAiCompatibleModelProvider provider(boolean images) {
        CompiledModel model = new CompiledModel("default", "openai-compatible", "inline", "configured-model",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/", null, null, Map.of(),
                new ModelCapabilities(true, true, false, images, 128000, 4096,
                        List.of("off", "low", "medium", "high")));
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
            requestCount.incrementAndGet();
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }
}
