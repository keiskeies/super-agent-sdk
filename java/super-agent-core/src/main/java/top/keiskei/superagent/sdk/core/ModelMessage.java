package top.keiskei.superagent.sdk.core;

import java.util.List;

public record ModelMessage(String role, String content, String toolCallId, String name,
                           List<ModelToolCall> toolCalls, List<ModelContentPart> contentParts) {
    public ModelMessage {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        contentParts = contentParts == null ? List.of() : List.copyOf(contentParts);
    }

    public ModelMessage(String role, String content, String toolCallId, String name, List<ModelToolCall> toolCalls) {
        this(role, content, toolCallId, name, toolCalls, List.of());
    }

    public ModelMessage(String role, String content, String toolCallId, String name) {
        this(role, content, toolCallId, name, List.of());
    }

    public static ModelMessage system(String content) { return new ModelMessage("system", content, null, null); }
    public static ModelMessage user(String content) { return new ModelMessage("user", content, null, null); }
    public static ModelMessage user(List<ModelContentPart> contentParts) {
        return new ModelMessage("user", null, null, null, List.of(), contentParts);
    }
    public static ModelMessage assistant(String content) { return new ModelMessage("assistant", content, null, null); }
    public static ModelMessage assistant(List<ModelContentPart> contentParts) {
        return new ModelMessage("assistant", null, null, null, List.of(), contentParts);
    }
    public static ModelMessage assistant(String content, List<ModelToolCall> toolCalls) {
        return new ModelMessage("assistant", content, null, null, toolCalls);
    }
    public static ModelMessage tool(String content, String toolCallId, String name) { return new ModelMessage("tool", content, toolCallId, name); }
}
