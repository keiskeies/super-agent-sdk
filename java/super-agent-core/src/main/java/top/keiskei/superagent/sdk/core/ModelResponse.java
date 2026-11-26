package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Map;

public record ModelResponse(String content, List<ModelToolCall> toolCalls, Map<String, Object> usage) {
    public ModelResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        usage = usage == null ? Map.of() : Map.copyOf(usage);
    }

    public static ModelResponse text(String content) { return new ModelResponse(content, List.of(), Map.of()); }
}
