package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record AgentEvent(
        int schemaVersion,
        String eventId,
        String runId,
        long sequence,
        String type,
        Instant timestamp,
        String traceId,
        Map<String, Object> payload,
        String sessionId,
        String agentId,
        String parentRunId,
        String childRunId,
        String parentToolCallId,
        String payloadHash
) {
    public AgentEvent {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    public AgentEvent(int schemaVersion, String eventId, String runId, long sequence, String type,
                      Instant timestamp, String traceId, Map<String, Object> payload) {
        this(schemaVersion, eventId, runId, sequence, type, timestamp, traceId, payload,
                null, null, null, null, null, null);
    }

    public static AgentEvent of(String runId, long sequence, String type, String traceId, Map<String, Object> payload) {
        return new AgentEvent(1, UUID.randomUUID().toString(), runId, sequence, type, Instant.now(), traceId, payload);
    }

    public static AgentEvent of(Run run, long sequence, String type, String traceId,
                                Map<String, Object> payload, String payloadHash) {
        return new AgentEvent(2, UUID.randomUUID().toString(), run.runId(), sequence, type, Instant.now(), traceId,
                payload, run.sessionId(), run.agentId(), run.parentRunId(),
                stringPayload(payload, "childRunId"), stringPayload(payload, "parentToolCallId"), payloadHash);
    }

    private static String stringPayload(Map<String, Object> payload, String key) {
        return payload != null && payload.get(key) instanceof String value ? value : null;
    }
}
