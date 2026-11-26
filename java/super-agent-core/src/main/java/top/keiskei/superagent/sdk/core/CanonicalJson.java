package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class CanonicalJson {
    private CanonicalJson() { }

    static String stringify(ObjectMapper mapper, Object value) {
        try {
            JsonNode node = mapper.valueToTree(normalize(mapper, value));
            return mapper.writeValueAsString(sort(node));
        } catch (JsonProcessingException | IllegalArgumentException error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Unable to serialize canonical JSON");
        }
    }

    private static Object normalize(ObjectMapper mapper, Object value) {
        if (value instanceof Actor actor) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("tenantId", actor.tenantId());
            fields.put("userId", actor.userId());
            fields.put("roles", actor.roles().stream().sorted().toList());
            fields.put("serviceId", actor.serviceId());
            return fields;
        }
        if (value instanceof TaskRequest request) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("entryAgent", request.entryAgent());
            fields.put("sessionId", request.sessionId());
            fields.put("message", request.message());
            fields.put("context", request.context());
            fields.put("model", request.model());
            fields.put("thinking", request.thinking());
            fields.put("authorizationMode", request.authorizationMode());
            fields.put("idempotencyKey", request.idempotencyKey());
            fields.put("actor", request.actor());
            return fields;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> fields = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("Canonical JSON object keys must be strings");
                }
                fields.put(key, normalize(mapper, entry.getValue()));
            }
            return fields;
        }
        if (value instanceof Set<?> set) {
            return set.stream().map(item -> normalize(mapper, item))
                    .sorted((left, right) -> stringify(mapper, left).compareTo(stringify(mapper, right))).toList();
        }
        if (value instanceof Collection<?> collection) {
            return collection.stream().map(item -> normalize(mapper, item)).toList();
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> values = new ArrayList<>(length);
            for (int index = 0; index < length; index++) values.add(normalize(mapper, Array.get(value, index)));
            return values;
        }
        return value;
    }

    private static JsonNode sort(JsonNode node) {
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            ObjectNode sorted = new ObjectNode(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance);
            for (String name : names) sorted.set(name, sort(node.get(name)));
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode sorted = new ArrayNode(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance);
            node.forEach(child -> sorted.add(sort(child)));
            return sorted;
        }
        return node;
    }
}
