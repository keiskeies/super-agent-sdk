package top.keiskei.superagent.sdk.model.openai;

import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.ModelCapabilities;
import top.keiskei.superagent.sdk.core.ModelContentPart;
import top.keiskei.superagent.sdk.core.ModelEndpointResolver;
import top.keiskei.superagent.sdk.core.ModelEvent;
import top.keiskei.superagent.sdk.core.ModelMessage;
import top.keiskei.superagent.sdk.core.ModelProvider;
import top.keiskei.superagent.sdk.core.ModelRequest;
import top.keiskei.superagent.sdk.core.ModelResponse;
import top.keiskei.superagent.sdk.core.ModelToolCall;
import top.keiskei.superagent.sdk.core.OutboundHttpClient;
import top.keiskei.superagent.sdk.core.OutboundNetworkPolicy;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ToolDescriptor;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * OpenAI-compatible chat completions provider.
 */
public final class OpenAiCompatibleModelProvider implements ModelProvider {
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(60);

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };

    private final CompiledModel model;
    private final String apiKey;
    private final ObjectMapper mapper;
    private final Supplier<URI> endpointSupplier;
    private final Duration readTimeout;
    private final OutboundHttpClient outbound;

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey, ObjectMapper mapper) {
        this(model, apiKey, mapper, DEFAULT_CONNECT_TIMEOUT, DEFAULT_READ_TIMEOUT);
    }

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey, ObjectMapper mapper,
                                         ModelEndpointResolver endpointResolver) {
        this(model, apiKey, mapper, endpointResolver, DEFAULT_CONNECT_TIMEOUT, DEFAULT_READ_TIMEOUT);
    }

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey) {
        this(model, apiKey, new ObjectMapper());
    }

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey, Duration connectTimeout, Duration readTimeout) {
        this(model, apiKey, new ObjectMapper(), connectTimeout, readTimeout);
    }

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey, ObjectMapper mapper,
                                         Duration connectTimeout, Duration readTimeout) {
        this(model, apiKey, mapper, null, connectTimeout, readTimeout,
                new OutboundNetworkPolicy(new SdkConfig.NetworkConfig()));
    }

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey, ObjectMapper mapper,
                                         ModelEndpointResolver endpointResolver,
                                         Duration connectTimeout, Duration readTimeout) {
        this(model, apiKey, mapper, endpointResolver, connectTimeout, readTimeout,
                new OutboundNetworkPolicy(new SdkConfig.NetworkConfig()));
    }

    public OpenAiCompatibleModelProvider(CompiledModel model, String apiKey, ObjectMapper mapper,
                                         ModelEndpointResolver endpointResolver,
                                         Duration connectTimeout, Duration readTimeout,
                                         OutboundNetworkPolicy networkPolicy) {
        this.model = Objects.requireNonNull(model, "model");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        Duration validatedConnectTimeout = requireTimeout(connectTimeout, "connectTimeout");
        this.readTimeout = requireTimeout(readTimeout, "readTimeout");
        this.outbound = new OutboundHttpClient(Objects.requireNonNull(networkPolicy, "networkPolicy"),
                validatedConnectTimeout.toMillis());
        if (apiKey == null || apiKey.isBlank() || apiKey.indexOf('\r') >= 0 || apiKey.indexOf('\n') >= 0) {
            throw new SuperAgentException(ErrorCode.MODEL_AUTH_FAILED, "OpenAI-compatible API key is required");
        }
        this.apiKey = apiKey;
        if (model.baseUrl() == null || model.baseUrl().isBlank()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model baseUrl is required");
        }
        ModelEndpointResolver resolver = endpointResolver == null ? ignored -> URI.create(model.baseUrl()) : endpointResolver;
        this.endpointSupplier = () -> endpoint(String.valueOf(resolver.resolve(model)));
    }

    private static Duration requireTimeout(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static URI endpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model baseUrl is required");
        }
        String normalized = baseUrl;
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        try {
            URI result = URI.create(normalized + "/chat/completions");
            if (result.getHost() == null || !("http".equalsIgnoreCase(result.getScheme())
                    || "https".equalsIgnoreCase(result.getScheme()))) {
                throw new IllegalArgumentException();
            }
            return result;
        } catch (IllegalArgumentException error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model baseUrl must be an absolute HTTP(S) URL");
        }
    }

    @Override
    public ModelCapabilities capabilities() {
        return model.capabilities() == null ? ModelCapabilities.defaults() : model.capabilities();
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        OutboundHttpClient.OutboundRequest httpRequest = request(request, false);
        OutboundHttpClient.OutboundResponse response;
        try {
            response = outbound.send(httpRequest);
            try (java.io.InputStream body = response.body()) {
                checkStatus(response.statusCode());
                JsonNode root = readJson(body.readAllBytes());
                rejectErrorPayload(root);
                JsonNode choices = choices(root);
                JsonNode message = choices.path(0).path("message");
                if (!message.isObject()) {
                    throw protocol("Model response does not contain an assistant message");
                }
                String content = optionalText(message, "content");
                return new ModelResponse(content == null ? "" : content, toolCalls(message.path("tool_calls")), usage(root));
            }
        } catch (IOException error) {
            throw ioFailure(error);
        }
    }

    @Override
    public Stream<ModelEvent> completeStream(ModelRequest request) {
        OutboundHttpClient.OutboundRequest httpRequest = request(request, true);
        OutboundHttpClient.OutboundResponse response;
        try {
            response = outbound.send(httpRequest);
        } catch (IOException error) {
            throw ioFailure(error);
        }
        try {
            checkStatus(response.statusCode());
        } catch (SuperAgentException error) {
            closeQuietly(response.body());
            throw error;
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        SseEvents iterator = new SseEvents(reader);
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED | Spliterator.NONNULL), false)
                .onClose(iterator::close);
    }

    private static void closeQuietly(java.io.InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // Preserve the HTTP status error.
        }
    }

    private OutboundHttpClient.OutboundRequest request(ModelRequest request, boolean stream) {
        Objects.requireNonNull(request, "request");
        Map<String, Object> body = new LinkedHashMap<>();
        String modelId = request.resolvedModelId() == null || request.resolvedModelId().isBlank()
                ? model.id() : request.resolvedModelId();
        if (modelId == null || modelId.isBlank()) {
            throw protocol("Model id is required");
        }
        body.put("model", modelId);
        body.put("messages", messages(request.messages()));
        if (!request.tools().isEmpty()) {
            body.put("tools", tools(request.tools()));
        }
        body.putAll(sampling(request));
        body.put("stream", stream);

        byte[] json;
        try {
            json = mapper.writeValueAsBytes(body);
        } catch (IOException error) {
            throw protocol("Unable to serialize model request");
        }
        return new OutboundHttpClient.OutboundRequest(endpointSupplier.get(), "POST", Map.of(
                "Content-Type", "application/json", "Authorization", "Bearer " + apiKey), json, readTimeout);
    }

    private List<Map<String, Object>> messages(List<ModelMessage> messages) {
        List<Map<String, Object>> result = new ArrayList<>(messages.size());
        for (ModelMessage message : messages) {
            if (message == null || message.role() == null || message.role().isBlank()) {
                throw protocol("Every model message must have a role");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", message.role());
            if (!message.contentParts().isEmpty()) {
                item.put("content", contentParts(message.contentParts()));
            } else if (message.content() != null) {
                item.put("content", message.content());
            }
            if (message.toolCallId() != null) {
                item.put("tool_call_id", message.toolCallId());
            }
            if (message.name() != null) {
                item.put("name", message.name());
            }
            if (!message.toolCalls().isEmpty()) {
                if (!"assistant".equals(message.role())) {
                    throw protocol("Only assistant messages can contain tool_calls");
                }
                item.put("tool_calls", requestToolCalls(message.toolCalls()));
            }
            result.add(item);
        }
        return result;
    }

    private List<Map<String, Object>> contentParts(List<ModelContentPart> parts) {
        List<Map<String, Object>> result = new ArrayList<>(parts.size());
        for (ModelContentPart part : parts) {
            if (part == null) {
                throw protocol("Every model content part must be an object");
            }
            switch (part.type()) {
                case "text" -> result.add(Map.of("type", "text", "text", part.text()));
                case "image" -> {
                    if (!capabilities().images()) {
                        throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                                "Model does not support image content");
                    }
                    String dataUrl = "data:" + part.mimeType() + ";base64," + part.data();
                    result.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUrl)));
                }
                case "file" -> throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                        "File content must be extracted to text by the runtime before model invocation");
                default -> throw protocol("Unsupported model content part type");
            }
        }
        return result;
    }

    private List<Map<String, Object>> requestToolCalls(List<ModelToolCall> calls) {
        List<Map<String, Object>> result = new ArrayList<>(calls.size());
        for (ModelToolCall call : calls) {
            if (call == null || call.id() == null || call.id().isBlank()
                    || call.name() == null || call.name().isBlank()) {
                throw protocol("Every model tool call must have an id and name");
            }
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", call.name());
            try {
                function.put("arguments", mapper.writeValueAsString(call.arguments()));
            } catch (IOException error) {
                throw protocol("Unable to serialize model tool arguments");
            }
            result.add(Map.of("id", call.id(), "type", "function", "function", function));
        }
        return result;
    }

    private List<Map<String, Object>> tools(List<ToolDescriptor> tools) {
        List<Map<String, Object>> result = new ArrayList<>(tools.size());
        for (ToolDescriptor tool : tools) {
            if (tool == null || tool.name() == null || tool.name().isBlank()) {
                throw protocol("Every model tool must have a name");
            }
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tool.name());
            if (tool.description() != null) {
                function.put("description", tool.description());
            }
            function.put("parameters", tool.inputSchema());
            result.add(Map.of("type", "function", "function", function));
        }
        return result;
    }

    private Map<String, Object> sampling(ModelRequest request) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (model.sampling() != null) {
            values.putAll(model.sampling());
        }
        values.putAll(request.sampling());
        Map<String, Object> result = new LinkedHashMap<>();
        copySampling(values, result, "temperature", "temperature");
        copySampling(values, result, "top_p", "topP");
        copySampling(values, result, "max_tokens", "maxOutputTokens");
        if (request.thinking() != null && !request.thinking().isBlank()) {
            if ("off".equalsIgnoreCase(request.thinking())) {
                result.remove("reasoning_effort");
            } else {
                result.put("reasoning_effort", request.thinking());
            }
        } else {
            copySampling(values, result, "reasoning_effort", "reasoningEffort");
        }
        return result;
    }

    private static void copySampling(Map<String, Object> source, Map<String, Object> target,
                                     String protocolName, String normalizedName) {
        Object value = source.get(protocolName);
        if (value == null) {
            value = source.get(normalizedName);
        }
        if (value != null) {
            target.put(protocolName, value);
        }
    }

    private JsonNode readJson(byte[] bytes) {
        try {
            JsonNode root = mapper.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(bytes);
            if (root == null || !root.isObject()) {
                throw protocol("Model response must be a JSON object");
            }
            return root;
        } catch (IOException error) {
            throw protocol("Model response is not valid JSON");
        }
    }

    private JsonNode readJson(String value) {
        try {
            JsonNode root = mapper.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(value);
            if (root == null || !root.isObject()) {
                throw protocol("Tool arguments must be a JSON object");
            }
            return root;
        } catch (IOException error) {
            throw protocol("Tool arguments are not valid JSON");
        }
    }

    private static void rejectErrorPayload(JsonNode root) {
        if (root.hasNonNull("error")) {
            throw protocol("Model returned an error payload");
        }
    }

    private static JsonNode choices(JsonNode root) {
        JsonNode choices = root.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty() || !choices.path(0).isObject()) {
            throw protocol("Model response does not contain choices");
        }
        return choices;
    }

    private List<ModelToolCall> toolCalls(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw protocol("Model tool_calls must be an array");
        }
        List<ModelToolCall> result = new ArrayList<>(node.size());
        for (JsonNode call : node) {
            if (!call.isObject()) {
                throw protocol("Model tool call must be an object");
            }
            String id = requiredText(call, "id");
            JsonNode function = call.get("function");
            if (function == null || !function.isObject()) {
                throw protocol("Model tool call does not contain a function");
            }
            String name = requiredText(function, "name");
            result.add(new ModelToolCall(id, name, arguments(function.get("arguments"))));
        }
        return result;
    }

    private Map<String, Object> arguments(JsonNode node) {
        if (node == null || node.isNull() || (node.isTextual() && node.textValue().isBlank())) {
            return Map.of();
        }
        JsonNode value = node.isTextual() ? readJson(node.textValue()) : node;
        return convertMap(value, "Tool arguments");
    }

    private Map<String, Object> usage(JsonNode root) {
        JsonNode node = root.get("usage");
        return node == null || node.isNull() ? Map.of() : convertMap(node, "Model usage");
    }

    private Map<String, Object> convertMap(JsonNode node, String description) {
        if (!node.isObject()) {
            throw protocol(description + " must be a JSON object");
        }
        try {
            Map<String, Object> result = mapper.convertValue(node, MAP_TYPE);
            if (result.containsValue(null)) {
                throw protocol(description + " cannot contain null values");
            }
            return result;
        } catch (IllegalArgumentException error) {
            throw protocol(description + " is not valid");
        }
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw protocol("Model response field " + field + " must be text");
        }
        return value.textValue();
    }

    private static String requiredText(JsonNode node, String field) {
        String value = optionalText(node, field);
        if (value == null || value.isBlank()) {
            throw protocol("Model response field " + field + " is required");
        }
        return value;
    }

    private static void checkStatus(int status) {
        if (status >= 200 && status < 300) {
            return;
        }
        if (status == 401 || status == 403) {
            throw new SuperAgentException(ErrorCode.MODEL_AUTH_FAILED, "Model authentication failed (HTTP " + status + ")",
                    false, Map.of("status", status));
        }
        if (status == 429) {
            throw new SuperAgentException(ErrorCode.MODEL_RATE_LIMITED, "Model rate limit exceeded (HTTP 429)",
                    true, Map.of("status", status));
        }
        if (status == 408 || status == 504) {
            throw new SuperAgentException(ErrorCode.MODEL_TIMEOUT, "Model request timed out (HTTP " + status + ")",
                    true, Map.of("status", status));
        }
        ErrorCode code = status >= 500 ? ErrorCode.TRANSPORT_ERROR : ErrorCode.PROTOCOL_VALIDATION_FAILED;
        throw new SuperAgentException(code, "Model request failed (HTTP " + status + ")", status >= 500,
                Map.of("status", status));
    }

    private static SuperAgentException protocol(String message) {
        return new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, message);
    }

    private static SuperAgentException ioFailure(IOException error) {
        if (error instanceof InterruptedIOException) {
            if (Thread.currentThread().isInterrupted()) {
                return transport(error);
            }
            return timeout(error);
        }
        return transport(error);
    }

    private static SuperAgentException transport(IOException error) {
        return new SuperAgentException(ErrorCode.TRANSPORT_ERROR, "Model transport failed", true);
    }

    private static SuperAgentException timeout(Exception error) {
        return new SuperAgentException(ErrorCode.MODEL_TIMEOUT, "Model request timed out", true);
    }

    private final class SseEvents implements Iterator<ModelEvent> {
        private final BufferedReader reader;
        private final Deque<ModelEvent> events = new ArrayDeque<>();
        private final StringBuilder data = new StringBuilder();
        private final StringBuilder content = new StringBuilder();
        private final TreeMap<Integer, ToolCallDelta> toolCalls = new TreeMap<>();
        private Map<String, Object> usage = Map.of();
        private boolean done;
        private boolean finished;
        private boolean closed;

        private SseEvents(BufferedReader reader) {
            this.reader = reader;
        }

        @Override
        public boolean hasNext() {
            while (events.isEmpty() && !finished) {
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            dispatch();
                            if (!events.isEmpty() || done) {
                                break;
                            }
                        } else if (line.startsWith("data:")) {
                            String value = line.substring(5);
                            if (value.startsWith(" ")) {
                                value = value.substring(1);
                            }
                            if (!data.isEmpty()) {
                                data.append('\n');
                            }
                            data.append(value);
                        }
                    }
                    if (!events.isEmpty()) {
                        return true;
                    }
                    if (!data.isEmpty()) {
                        dispatch();
                    }
                    if (!events.isEmpty()) {
                        return true;
                    }
                    if (!done) {
                        throw protocol("Model SSE stream ended before [DONE]");
                    }
                    finished = true;
                    close();
                } catch (SuperAgentException error) {
                    close();
                    throw error;
                } catch (IOException error) {
                    close();
                    throw ioFailure(error);
                }
            }
            return !events.isEmpty();
        }

        @Override
        public ModelEvent next() {
            if (!hasNext()) {
                throw new java.util.NoSuchElementException();
            }
            return events.removeFirst();
        }

        private void dispatch() {
            if (data.isEmpty()) {
                return;
            }
            String payload = data.toString();
            data.setLength(0);
            if ("[DONE]".equals(payload.trim())) {
                done = true;
                ModelResponse response = new ModelResponse(content.toString(), completedToolCalls(), usage);
                for (ModelToolCall call : response.toolCalls()) {
                    events.addLast(new ModelEvent("tool_call.completed", null, call, null, usage));
                }
                events.addLast(ModelEvent.completed(response));
                finished = true;
                close();
                return;
            }
            JsonNode root = parsePayload(payload);
            rejectErrorPayload(root);
            JsonNode usageNode = root.get("usage");
            if (usageNode != null && !usageNode.isNull()) {
                usage = convertMap(usageNode, "Model usage");
            }
            JsonNode choicesNode = root.get("choices");
            if (choicesNode == null || choicesNode.isNull()) {
                if (!root.has("usage")) {
                    throw protocol("Model SSE payload does not contain choices");
                }
                return;
            }
            if (!choicesNode.isArray()) {
                throw protocol("Model SSE choices must be an array");
            }
            if (choicesNode.isEmpty()) {
                return;
            }
            JsonNode choice = choicesNode.path(0);
            if (!choice.isObject() || !choice.path("delta").isObject()) {
                throw protocol("Model SSE choice does not contain a delta");
            }
            JsonNode delta = choice.path("delta");
            String text = optionalText(delta, "content");
            if (text != null && !text.isEmpty()) {
                content.append(text);
                events.addLast(ModelEvent.delta(text));
            }
            JsonNode calls = delta.get("tool_calls");
            if (calls != null && !calls.isNull()) {
                mergeToolCalls(calls);
            }
        }

        private JsonNode parsePayload(String payload) {
            try {
                JsonNode root = mapper.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(payload);
                if (root == null || !root.isObject()) {
                    throw protocol("Model SSE payload must be a JSON object");
                }
                return root;
            } catch (IOException error) {
                throw protocol("Model SSE payload is not valid JSON");
            }
        }

        private void mergeToolCalls(JsonNode calls) {
            if (!calls.isArray()) {
                throw protocol("Model SSE tool_calls must be an array");
            }
            for (int position = 0; position < calls.size(); position++) {
                JsonNode call = calls.path(position);
                if (!call.isObject()) {
                    throw protocol("Model SSE tool call must be an object");
                }
                JsonNode indexNode = call.get("index");
                if (indexNode != null && (!indexNode.isIntegralNumber() || indexNode.intValue() < 0)) {
                    throw protocol("Model SSE tool call index must be a non-negative integer");
                }
                int index = indexNode == null ? position : indexNode.intValue();
                ToolCallDelta accumulated = toolCalls.computeIfAbsent(index, ignored -> new ToolCallDelta());
                if (call.hasNonNull("id")) {
                    if (!call.get("id").isTextual()) {
                        throw protocol("Model SSE tool call id must be text");
                    }
                    accumulated.id.append(call.get("id").textValue());
                }
                JsonNode function = call.get("function");
                if (function != null && !function.isNull()) {
                    if (!function.isObject()) {
                        throw protocol("Model SSE tool call function must be an object");
                    }
                    if (function.hasNonNull("name")) {
                        if (!function.get("name").isTextual()) {
                            throw protocol("Model SSE tool call name must be text");
                        }
                        accumulated.name.append(function.get("name").textValue());
                    }
                    if (function.hasNonNull("arguments")) {
                        if (!function.get("arguments").isTextual()) {
                            throw protocol("Model SSE tool call arguments must be text");
                        }
                        accumulated.arguments.append(function.get("arguments").textValue());
                    }
                }
            }
        }

        private List<ModelToolCall> completedToolCalls() {
            List<ModelToolCall> result = new ArrayList<>(toolCalls.size());
            for (ToolCallDelta call : toolCalls.values()) {
                if (call.id.isEmpty() || call.name.isEmpty()) {
                    throw protocol("Model SSE tool call is missing its id or name");
                }
                result.add(new ModelToolCall(call.id.toString(), call.name.toString(),
                        call.arguments.toString().isBlank() ? Map.of() : arguments(readJson(call.arguments.toString()))));
            }
            return result;
        }

        private void close() {
            if (!closed) {
                closed = true;
                try {
                    reader.close();
                } catch (IOException ignored) {
                    // The original stream result or error is more useful than a close failure.
                }
            }
        }
    }

    private static final class ToolCallDelta {
        private final StringBuilder id = new StringBuilder();
        private final StringBuilder name = new StringBuilder();
        private final StringBuilder arguments = new StringBuilder();

        private boolean isEmpty() {
            return id.isEmpty() || name.isEmpty();
        }
    }
}
