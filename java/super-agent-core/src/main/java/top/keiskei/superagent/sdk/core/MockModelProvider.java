package top.keiskei.superagent.sdk.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public class MockModelProvider implements ModelProvider {
    @Override
    public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }

    @Override
    public ModelResponse complete(ModelRequest request) {
        String agent = String.valueOf(request.metadata().getOrDefault("agentId", "supervisor"));
        Map<String, Object> context = new HashMap<>();
        if (request.metadata().get("context") instanceof Map<?, ?> raw) {
            raw.forEach((key, value) -> context.put(String.valueOf(key), value));
        }
        String project = String.valueOf(context.getOrDefault("project_id", context.getOrDefault("projectId", "P100")));
        List<String> called = request.messages().stream().filter(message -> "tool".equals(message.role())).map(ModelMessage::name).toList();
        List<String> names = request.tools().stream().map(ToolDescriptor::name).toList();

        if ("supervisor".equals(agent)) {
            List<ModelToolCall> calls = new ArrayList<>();
            for (String child : List.of("agent:api-agent", "agent:ui-agent")) {
                if (names.contains(child) && !called.contains(child)) {
                    calls.add(new ModelToolCall("call-" + child, child, Map.of("objective", child.contains("api") ? "创建 API 测试" : "创建 UI 测试")));
                }
            }
            if (calls.isEmpty() && names.contains("power:case-list-create") && !called.contains("power:case-list-create")) {
                calls.add(new ModelToolCall("call-flow", "power:case-list-create", Map.of("project-id", project, "api-list", List.of(Map.of("id", "api-1")), "ui-list", List.of(Map.of("id", "ui-1")))));
            }
            if (!calls.isEmpty()) return new ModelResponse("", calls, Map.of());
            return ModelResponse.text("已完成 API/UI 测试流程创建。");
        }

        String power = agent.equals("api-agent") ? "power:api-create" : "power:ui-create";
        if (names.contains(power) && !called.contains(power)) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("project-id", project);
            args.put("name", agent.equals("api-agent") ? "登录接口" : "登录页面元素");
            if (agent.equals("ui-agent")) {
                args.put("page-url", "https://test.example.com/login");
                args.put("selector", "[data-test=login-button]");
            }
            return new ModelResponse("", List.of(new ModelToolCall("call-" + agent, power, args)), Map.of());
        }
        return ModelResponse.text("{\"created\":true,\"summary\":\"" + agent + " 已完成\",\"artifacts\":[]}");
    }

    @Override
    public Stream<ModelEvent> completeStream(ModelRequest request) {
        ModelResponse response = complete(request);
        if (response.content() == null || response.content().isEmpty()) return Stream.of(ModelEvent.completed(response));
        return Stream.concat(response.content().codePoints().mapToObj(cp -> ModelEvent.delta(String.valueOf(Character.toChars(cp)))), Stream.of(ModelEvent.completed(response)));
    }

    @SuppressWarnings("unchecked")
    private static <T> T mapperCast(Object value) { return (T) value; }
}
