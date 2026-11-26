package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record ToolResult(
        String toolCallId,
        boolean ok,
        Object data,
        SuperAgentException error,
        String summary,
        Object artifacts,
        Map<String, Object> usage
) {
    public ToolResult {
        usage = usage == null ? Map.of() : Map.copyOf(usage);
    }

    public static ToolResult success(String toolCallId, Object data, String summary) {
        return new ToolResult(toolCallId, true, data, null, summary, null, Map.of());
    }

    public static ToolResult failure(String toolCallId, SuperAgentException error) {
        return new ToolResult(toolCallId, false, null, error, error.getMessage(), null, Map.of());
    }

    public ToolResult withArtifacts(Object artifacts) {
        return new ToolResult(toolCallId, ok, data, error, summary, artifacts, usage);
    }
}
