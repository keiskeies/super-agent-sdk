package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;

public record CompiledAgent(
        String id,
        String description,
        String systemPrompt,
        String model,
        List<String> subagents,
        List<String> powers,
        List<String> skills,
        List<String> mcps,
        List<String> allowedTools,
        List<String> deniedTools,
        int maxSteps,
        int maxOutputTokens,
        Duration timeout,
        Map<String, Object> outputSchema,
        boolean entry
) {
}
