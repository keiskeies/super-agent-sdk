package top.keiskei.superagent.sdk.core;

import java.util.Map;

@FunctionalInterface
public interface PowerHandler {
    default String name() { return getClass().getSimpleName(); }
    ToolResult execute(ToolCallContext context, Map<String, Object> input);
}
