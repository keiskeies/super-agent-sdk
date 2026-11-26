package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Map;

public record ToolDescriptor(
        String name,
        String description,
        Map<String, Object> inputSchema,
        String capabilityId,
        String sideEffect,
        boolean idempotent
) {
    public ToolDescriptor {
        inputSchema = inputSchema == null ? Map.of("type", "object") : Map.copyOf(inputSchema);
    }
}
