package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record ModelToolCall(String id, String name, Map<String, Object> arguments) {
    public ModelToolCall {
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }
}
