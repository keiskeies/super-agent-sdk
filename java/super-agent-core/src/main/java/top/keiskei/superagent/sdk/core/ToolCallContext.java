package top.keiskei.superagent.sdk.core;

import java.util.Map;

public record ToolCallContext(
        String runId,
        String sessionId,
        String toolCallId,
        String capabilityId,
        String idempotencyKey,
        Actor actor,
        Map<String, Object> runContext,
        BinaryStore binaryStore,
        long resourceFencingToken
) {
    public ToolCallContext(String runId, String sessionId, String toolCallId, String capabilityId,
                           String idempotencyKey, Actor actor, Map<String, Object> runContext) {
        this(runId, sessionId, toolCallId, capabilityId, idempotencyKey, actor, runContext, null, 0);
    }

    public ToolCallContext(String runId, String sessionId, String toolCallId, String capabilityId,
                           String idempotencyKey, Actor actor, Map<String, Object> runContext, BinaryStore binaryStore) {
        this(runId, sessionId, toolCallId, capabilityId, idempotencyKey, actor, runContext, binaryStore, 0);
    }

    public ToolCallContext {
        runContext = runContext == null ? Map.of() : Map.copyOf(runContext);
    }

    public ArtifactRef saveArtifact(String name, String mimeType, byte[] content) {
        if (binaryStore == null) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Artifact storage is not configured");
        }
        return binaryStore.saveArtifact(actor.tenantId(), sessionId, runId, name, mimeType, content);
    }
}
