package top.keiskei.superagent.sdk.core;

import java.util.List;

public record SkillDefinition(
        String name,
        String description,
        String summary,
        String path,
        List<String> allowedTools,
        String contentHash
) {
    public SkillDefinition {
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
    }
}
