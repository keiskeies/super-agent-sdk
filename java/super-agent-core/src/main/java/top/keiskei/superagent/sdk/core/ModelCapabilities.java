package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Map;

public record ModelCapabilities(
        boolean toolCalling,
        boolean streaming,
        boolean structuredOutput,
        boolean images,
        int contextWindow,
        int maxOutputTokens,
        List<String> thinkingLevels
) {
    public ModelCapabilities {
        thinkingLevels = thinkingLevels == null ? List.of("off") : List.copyOf(thinkingLevels);
    }

    public static ModelCapabilities defaults() {
        return new ModelCapabilities(true, true, false, false, 128000, 4096, List.of("off", "low", "medium", "high"));
    }
}
