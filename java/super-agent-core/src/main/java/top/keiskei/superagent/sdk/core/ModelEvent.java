package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record ModelEvent(String type, String delta, ModelToolCall toolCall, ModelResponse finalResponse, Map<String, Object> usage) {
    public static ModelEvent delta(String value) { return new ModelEvent("message.delta", value, null, null, Map.of()); }
    public static ModelEvent completed(ModelResponse value) { return new ModelEvent("completed", null, null, value, value.usage()); }
}
