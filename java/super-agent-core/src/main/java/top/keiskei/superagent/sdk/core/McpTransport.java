package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** A connected MCP server. Implementations must enforce the supplied per-operation deadline. */
public interface McpTransport {
    McpInitializeResult initialize(Duration timeout);

    List<McpToolDefinition> listTools(Duration timeout);

    Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout);

    default Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout,
                                        CancellationToken cancellation) {
        if (cancellation != null) cancellation.throwIfCancelled();
        Map<String, Object> result = callTool(name, arguments, timeout);
        if (cancellation != null) cancellation.throwIfCancelled();
        return result;
    }

    default boolean reusableAfterCancellation() {
        return true;
    }

    void close();
}
