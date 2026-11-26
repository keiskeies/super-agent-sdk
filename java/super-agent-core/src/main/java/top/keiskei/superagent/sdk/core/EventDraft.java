package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record EventDraft(String type, String traceId, Map<String, Object> payload) {
    public EventDraft {
        if (type == null || type.isBlank()) throw new IllegalArgumentException("Event type is required");
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }
}
