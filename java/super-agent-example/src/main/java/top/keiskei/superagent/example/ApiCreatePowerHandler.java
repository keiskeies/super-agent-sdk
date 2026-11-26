package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.PowerHandler;
import top.keiskei.superagent.sdk.core.ToolCallContext;
import top.keiskei.superagent.sdk.core.ToolResult;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class ApiCreatePowerHandler implements PowerHandler {
    private final DemoPowerStore store;
    public ApiCreatePowerHandler(DemoPowerStore store) { this.store = store; }
    @Override public String name() { return "api-create"; }
    @Override public ToolResult execute(ToolCallContext context, Map<String, Object> input) {
        Map<String, Object> result = store.createApi(String.valueOf(input.get("project-id")), String.valueOf(input.get("name")), context.resourceFencingToken());
        return ToolResult.success(context.toolCallId(), result, "API 测试已创建");
    }
}
