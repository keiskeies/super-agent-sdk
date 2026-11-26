package top.keiskei.superagent.sdk.core;

/** Server identity and protocol version negotiated by an MCP initialize request. */
public record McpInitializeResult(String protocolVersion, String serverName, String serverVersion) {
    public McpInitializeResult {
        protocolVersion = McpJsonRpc.requireText(protocolVersion, "MCP protocol version");
        serverName = McpJsonRpc.requireText(serverName, "MCP server name");
        serverVersion = McpJsonRpc.requireText(serverVersion, "MCP server version");
        McpJsonRpc.requireSupportedProtocol(protocolVersion);
    }
}
