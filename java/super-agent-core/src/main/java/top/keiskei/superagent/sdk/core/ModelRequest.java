package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Map;

public record ModelRequest(
        String modelAlias,
        String resolvedModelId,
        List<ModelMessage> messages,
        List<ToolDescriptor> tools,
        Map<String, Object> sampling,
        String thinking,
        Map<String, Object> outputSchema,
        Map<String, Object> metadata
) {
    public ModelRequest {
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        sampling = sampling == null ? Map.of() : Map.copyOf(sampling);
        outputSchema = outputSchema == null ? Map.of() : Map.copyOf(outputSchema);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
