package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.ArtifactRef;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.PowerHandler;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ToolCallContext;
import top.keiskei.superagent.sdk.core.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class CaseListCreatePowerHandler implements PowerHandler {
    private final DemoPowerStore store;
    private final ObjectMapper mapper;
    public CaseListCreatePowerHandler(DemoPowerStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }
    @Override public String name() { return "case-list-create"; }
    @Override public ToolResult execute(ToolCallContext context, Map<String, Object> input) {
        Map<String, Object> flow = store.createFlow(String.valueOf(input.get("project-id")), context.resourceFencingToken());
        try {
            ArtifactRef artifact = context.saveArtifact("test-flow.json", "application/json",
                    mapper.writeValueAsBytes(flow));
            Map<String, Object> result = new LinkedHashMap<>(flow);
            result.put("artifactId", artifact.id());
            return ToolResult.success(context.toolCallId(), result, "测试流程已创建").withArtifacts(artifact);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "Unable to serialize test flow");
        }
    }
}
