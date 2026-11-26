package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record RunCheckpoint(
        String runId,
        String configFingerprint,
        String agentId,
        int depth,
        int nextStep,
        List<ModelMessage> messages,
        List<ModelToolCall> pendingToolCalls,
        int nextToolIndex,
        Map<String, Object> usage,
        Instant deadline,
        List<String> selectedSkills
) {
    public RunCheckpoint {
        messages = messages == null ? List.of() : List.copyOf(messages);
        pendingToolCalls = pendingToolCalls == null ? List.of() : List.copyOf(pendingToolCalls);
        usage = usage == null ? Map.of() : Map.copyOf(usage);
        selectedSkills = selectedSkills == null ? List.of() : List.copyOf(selectedSkills);
    }

    public RunCheckpoint(String runId, String configFingerprint, String agentId, int depth, int nextStep,
                         List<ModelMessage> messages, List<ModelToolCall> pendingToolCalls, int nextToolIndex,
                         Map<String, Object> usage, Instant deadline) {
        this(runId, configFingerprint, agentId, depth, nextStep, messages, pendingToolCalls,
                nextToolIndex, usage, deadline, List.of());
    }
}
