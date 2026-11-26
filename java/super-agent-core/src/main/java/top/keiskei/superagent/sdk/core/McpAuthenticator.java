package top.keiskei.superagent.sdk.core;

import java.net.URI;
import java.util.Map;

/** Host-provided authentication for a remote MCP server. */
@FunctionalInterface
public interface McpAuthenticator {
    Map<String, String> headers(McpAuthenticationRequest request);

    record McpAuthenticationRequest(String serverId, URI uri, String protocolVersion) { }
}
