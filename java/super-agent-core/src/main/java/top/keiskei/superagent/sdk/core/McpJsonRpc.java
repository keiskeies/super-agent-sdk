package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Shared JSON-RPC validation and immutable JSON conversion for the standalone MCP transports. */
final class McpJsonRpc {
    static final String REQUESTED_PROTOCOL_VERSION = "2025-06-18";
    static final int MAX_RESPONSE_BYTES = OutboundNetworkPolicy.maxResponseBytes();
    static final int MAX_JSON_DEPTH = 64;
    static final int MAX_JSON_NODES = 100_000;
    static final int MAX_JSON_STRING = 1024 * 1024;
    static final int MAX_COLLECTION_ITEMS = 10_000;
    static final int MAX_SSE_EVENTS = 10_000;

    private static final Set<String> PROTOCOL_VERSIONS = Set.of(
            "2025-06-18", "2025-03-26", "2024-11-05");
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_JSON_DEPTH)
                    .maxStringLength(MAX_JSON_STRING)
                    .maxNumberLength(128)
                    .build())
            .build();

    private McpJsonRpc() { }

    static ObjectNode request(ObjectMapper mapper, String id, String method, Map<String, Object> params) {
        ObjectNode request = mapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        try {
            request.set("params", mapper.valueToTree(params));
        } catch (RuntimeException error) {
            throw protocol("MCP request parameters are not valid JSON");
        }
        return request;
    }

    static ObjectNode notification(ObjectMapper mapper, String method, Map<String, Object> params) {
        ObjectNode notification = mapper.createObjectNode();
        notification.put("jsonrpc", "2.0");
        notification.put("method", method);
        try {
            notification.set("params", mapper.valueToTree(params));
        } catch (RuntimeException error) {
            throw protocol("MCP notification parameters are not valid JSON");
        }
        return notification;
    }

    static byte[] serialize(ObjectMapper mapper, Object value) {
        try {
            byte[] bytes = mapper.writeValueAsBytes(value);
            if (bytes.length > MAX_RESPONSE_BYTES) throw protocol("MCP message exceeds the size limit");
            return bytes;
        } catch (IOException | RuntimeException error) {
            if (error instanceof SuperAgentException exception) throw exception;
            throw protocol("MCP message is not valid JSON");
        }
    }

    static JsonNode parse(ObjectMapper mapper, byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_RESPONSE_BYTES) {
            throw protocol("MCP response is empty or exceeds the size limit");
        }
        try (JsonParser parser = JSON_FACTORY.createParser(bytes)) {
            JsonNode node = mapper.readTree(parser);
            if (node == null || parser.nextToken() != null || !node.isObject()) {
                throw protocol("MCP response must contain one JSON object");
            }
            validateJson(node);
            return node;
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException | StackOverflowError error) {
            throw protocol("MCP response is not valid JSON");
        }
    }

    static JsonNode response(ObjectMapper mapper, byte[] bytes, String expectedId) {
        return validateResponse(parse(mapper, bytes), expectedId);
    }

    static JsonNode validateResponse(JsonNode node, String expectedId) {
        requireEnvelope(node);
        JsonNode id = node.get("id");
        if (id == null || !id.isTextual() || !expectedId.equals(id.textValue())) {
            throw protocol("MCP response id does not match the request");
        }
        boolean result = node.has("result");
        boolean error = node.has("error");
        if (result == error) throw protocol("MCP response must contain exactly one of result or error");
        if (error) throw rpcError(node.get("error"));
        return node.get("result");
    }

    static boolean isNotification(JsonNode node) {
        return node != null && node.isObject() && !node.has("id") && node.has("method");
    }

    static boolean isServerRequest(JsonNode node) {
        return node != null && node.isObject() && node.has("id") && node.has("method");
    }

    static void requireEnvelope(JsonNode node) {
        if (node == null || !node.isObject() || !"2.0".equals(text(node.get("jsonrpc")))) {
            throw protocol("MCP response is not a JSON-RPC 2.0 object");
        }
    }

    static McpInitializeResult initializeResult(JsonNode result) {
        if (result == null || !result.isObject()) throw protocol("MCP initialize result must be an object");
        JsonNode protocol = result.get("protocolVersion");
        JsonNode serverInfo = result.get("serverInfo");
        JsonNode capabilities = result.get("capabilities");
        if (protocol == null || !protocol.isTextual() || serverInfo == null || !serverInfo.isObject()
                || capabilities == null || !capabilities.isObject()
                || !serverInfo.path("name").isTextual() || !serverInfo.path("serverVersion").isTextual()) {
            throw protocol("MCP initialize result has an invalid shape");
        }
        requireSupportedProtocol(protocol.textValue());
        JsonNode tools = capabilities.get("tools");
        if (tools != null && !tools.isObject()) throw protocol("MCP tools capability must be an object");
        JsonNode instructions = result.get("instructions");
        if (instructions != null && !instructions.isTextual()) {
            throw protocol("MCP initialize instructions must be a string");
        }
        return new McpInitializeResult(protocol.textValue(), serverInfo.get("name").textValue(),
                serverInfo.get("serverVersion").textValue());
    }

    static void requireSupportedProtocol(String version) {
        if (!PROTOCOL_VERSIONS.contains(version)) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VERSION_UNSUPPORTED,
                    "MCP server negotiated an unsupported protocol version");
        }
    }

    static String nextCursor(JsonNode result) {
        JsonNode cursor = result.get("nextCursor");
        if (cursor == null || cursor.isNull()) return null;
        if (!cursor.isTextual() || cursor.textValue().isBlank()) {
            throw protocol("MCP tools/list nextCursor must be a non-blank string");
        }
        return cursor.textValue();
    }

    static List<McpToolDefinition> tools(JsonNode result, String serverId, ObjectMapper mapper) {
        if (result == null || !result.isObject() || !result.path("tools").isArray()) {
            throw protocol("MCP tools/list result must contain a tools array");
        }
        List<McpToolDefinition> definitions = new ArrayList<>();
        Set<String> names = new java.util.HashSet<>();
        for (JsonNode tool : result.get("tools")) {
            if (!tool.isObject()) throw protocol("MCP tool definition must be an object");
            String name = requireText(tool.get("name"), "MCP tool name");
            if (!TOOL_NAME.matcher(name).matches() || !names.add(name)) {
                throw protocol("MCP tool name is invalid or duplicated");
            }
            String description = optionalText(tool.get("description"), "MCP tool description");
            Map<String, Object> inputSchema = schema(tool.get("inputSchema"), true);
            Map<String, Object> outputSchema = schema(tool.get("outputSchema"), false);
            JsonNode annotations = tool.get("annotations");
            boolean readOnly = false;
            boolean openWorld = false;
            boolean idempotent = false;
            if (annotations != null && !annotations.isNull()) {
                if (!annotations.isObject()) throw protocol("MCP tool annotations must be an object");
                readOnly = optionalBoolean(annotations.get("readOnlyHint"), "MCP readOnlyHint");
                openWorld = optionalBoolean(annotations.get("openWorldHint"), "MCP openWorldHint");
                idempotent = optionalBoolean(annotations.get("idempotentHint"), "MCP idempotentHint");
            }
            String sideEffect = readOnly ? (openWorld ? "external" : "read") : "write";
            definitions.add(new McpToolDefinition(serverId, name, description, inputSchema, outputSchema,
                    sideEffect, idempotent, schemaHash(mapper, inputSchema, outputSchema)));
        }
        return List.copyOf(definitions);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> toolResult(JsonNode result) {
        if (result == null || !result.isObject() || !result.path("content").isArray()) {
            throw protocol("MCP tools/call result must contain a content array");
        }
        for (JsonNode item : result.get("content")) {
            if (!item.isObject() || !item.path("type").isTextual() || item.get("type").textValue().isBlank()) {
                throw protocol("MCP tool content item has an invalid shape");
            }
        }
        JsonNode isError = result.get("isError");
        if (isError != null && !isError.isBoolean()) throw protocol("MCP tool isError must be boolean");
        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isObject()) {
            throw protocol("MCP structuredContent must be an object");
        }
        return immutableMap((Map<String, Object>) convert(result));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> schema(JsonNode node, boolean required) {
        if (node == null || node.isNull()) {
            if (required) throw protocol("MCP tool inputSchema is required");
            return Map.of();
        }
        if (!node.isObject()) throw protocol("MCP tool schema must be an object");
        JsonNode type = node.get("type");
        if (type != null && (!type.isTextual() || !"object".equals(type.textValue()))) {
            throw protocol("MCP tool schema type must be object");
        }
        return immutableMap((Map<String, Object>) convert(node));
    }

    static String schemaHash(ObjectMapper mapper, Map<String, Object> inputSchema, Map<String, Object> outputSchema) {
        return fingerprint(mapper, Map.of(
                "inputSchema", inputSchema, "outputSchema", outputSchema));
    }

    static String fingerprint(ObjectMapper mapper, Object value) {
        String canonical = CanonicalJson.stringify(mapper, value);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "SHA-256 is not available");
        }
    }

    static SuperAgentException rpcError(JsonNode error) {
        if (error == null || !error.isObject() || !error.path("code").isInt() || !error.path("message").isTextual()) {
            throw protocol("MCP JSON-RPC error has an invalid shape");
        }
        int code = error.get("code").intValue();
        ErrorCode mapped = switch (code) {
            case -32600, -32601, -32602 -> ErrorCode.PROTOCOL_VALIDATION_FAILED;
            case -32603 -> ErrorCode.TRANSPORT_ERROR;
            default -> ErrorCode.TOOL_EXECUTION_FAILED;
        };
        return new SuperAgentException(mapped, "MCP server returned a JSON-RPC error", code == -32603,
                Map.of("jsonRpcCode", code));
    }

    static SuperAgentException protocol(String message) {
        return new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, message);
    }

    static SuperAgentException transport(String message) {
        return new SuperAgentException(ErrorCode.TRANSPORT_ERROR, message, true);
    }

    static SuperAgentException connection(String message) {
        return new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, message);
    }

    static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw protocol(field + " is required");
        return value;
    }

    private static String requireText(JsonNode node, String field) {
        if (node == null || !node.isTextual() || node.textValue().isBlank()) {
            throw protocol(field + " must be a non-blank string");
        }
        return node.textValue();
    }

    private static String optionalText(JsonNode node, String field) {
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) throw protocol(field + " must be a string");
        return node.textValue();
    }

    private static boolean optionalBoolean(JsonNode node, String field) {
        if (node == null || node.isNull()) return false;
        if (!node.isBoolean()) throw protocol(field + " must be boolean");
        return node.booleanValue();
    }

    private static String text(JsonNode node) {
        return node != null && node.isTextual() ? node.textValue() : null;
    }

    static Duration timeout(Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "MCP timeout must be positive");
        }
        try {
            value.toNanos();
        } catch (ArithmeticException error) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "MCP timeout is too large");
        }
        return value;
    }

    static Duration configTimeout(String value) {
        try {
            return timeout(Durations.parse(value));
        } catch (RuntimeException error) {
            if (error instanceof SuperAgentException exception) throw exception;
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "MCP timeout is invalid");
        }
    }

    static long remaining(Duration timeout) {
        McpJsonRpc.timeout(timeout);
        long nanos = timeout.toNanos();
        try {
            return Math.addExact(System.nanoTime(), nanos);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    static Duration durationUntil(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw transport("MCP operation timed out");
        return Duration.ofNanos(remaining);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> immutableMap(Map<String, Object> value) {
        if (value == null) return Map.of();
        return (Map<String, Object>) immutableValue(value, 0, new int[1]);
    }

    private static Object immutableValue(Object value, int depth, int[] count) {
        if (depth > MAX_JSON_DEPTH || ++count[0] > MAX_JSON_NODES) {
            throw protocol("MCP JSON exceeds the complexity limit");
        }
        if (value == null || value instanceof String || value instanceof Boolean
                || value instanceof BigInteger || value instanceof BigDecimal
                || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return value;
        }
        if (value instanceof Float floatValue) {
            if (!Float.isFinite(floatValue)) throw protocol("MCP JSON contains a non-finite number");
            return floatValue;
        }
        if (value instanceof Double doubleValue) {
            if (!Double.isFinite(doubleValue)) throw protocol("MCP JSON contains a non-finite number");
            return doubleValue;
        }
        if (value instanceof Map<?, ?> map) {
            if (map.size() > MAX_COLLECTION_ITEMS) throw protocol("MCP JSON object exceeds the field limit");
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                if (!(key instanceof String text)) throw protocol("MCP JSON object keys must be strings");
                copy.put(text, immutableValue(item, depth + 1, count));
            });
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            if (list.size() > MAX_COLLECTION_ITEMS) throw protocol("MCP JSON array exceeds the item limit");
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) copy.add(immutableValue(item, depth + 1, count));
            return Collections.unmodifiableList(copy);
        }
        if (value.getClass().isArray()) {
            int length = Array.getLength(value);
            if (length > MAX_COLLECTION_ITEMS) throw protocol("MCP JSON array exceeds the item limit");
            List<Object> copy = new ArrayList<>(length);
            for (int index = 0; index < length; index++) copy.add(immutableValue(Array.get(value, index), depth + 1, count));
            return Collections.unmodifiableList(copy);
        }
        throw protocol("MCP JSON contains a non-JSON value");
    }

    private static Object convert(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isObject()) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                result.put(entry.getKey(), convert(entry.getValue()));
            }
            return result;
        }
        if (node.isArray()) {
            List<Object> result = new ArrayList<>();
            node.forEach(item -> result.add(convert(item)));
            return result;
        }
        if (node.isBoolean()) return node.booleanValue();
        if (node.isIntegralNumber()) return node.bigIntegerValue();
        if (node.isFloatingPointNumber()) return node.decimalValue();
        if (node.isTextual()) return node.textValue();
        throw protocol("MCP JSON contains an unsupported value");
    }

    private static void validateJson(JsonNode node) {
        validateJson(node, 0, new int[1]);
    }

    private static void validateJson(JsonNode node, int depth, int[] count) {
        if (depth > MAX_JSON_DEPTH || ++count[0] > MAX_JSON_NODES) {
            throw protocol("MCP JSON exceeds the complexity limit");
        }
        if (node.isTextual() && node.textValue().length() > MAX_JSON_STRING) {
            throw protocol("MCP JSON string exceeds the size limit");
        }
        if (node.isObject()) {
            if (node.size() > MAX_COLLECTION_ITEMS) throw protocol("MCP JSON object exceeds the field limit");
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                validateJson(entry.getValue(), depth + 1, count);
            }
        } else if (node.isArray()) {
            if (node.size() > MAX_COLLECTION_ITEMS) throw protocol("MCP JSON array exceeds the item limit");
            node.forEach(item -> validateJson(item, depth + 1, count));
        }
    }
}
