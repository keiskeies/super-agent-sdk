package top.keiskei.superagent.sdk.core;

import java.util.Map;

/** A discovered MCP tool, including the policy metadata used by the tool gateway. */
public record McpToolDefinition(String serverId, String name, String description,
                                Map<String, Object> inputSchema, Map<String, Object> outputSchema,
                                String sideEffect, boolean idempotent, String schemaHash) {
    public McpToolDefinition {
        serverId = McpJsonRpc.requireText(serverId, "MCP tool serverId");
        name = McpJsonRpc.requireText(name, "MCP tool name");
        inputSchema = McpJsonRpc.immutableMap(inputSchema == null ? Map.of() : inputSchema);
        outputSchema = McpJsonRpc.immutableMap(outputSchema == null ? Map.of() : outputSchema);
    }
}
