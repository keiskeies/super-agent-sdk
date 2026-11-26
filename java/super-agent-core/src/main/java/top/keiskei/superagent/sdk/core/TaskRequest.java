package top.keiskei.superagent.sdk.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public record TaskRequest(
        String entryAgent,
        String sessionId,
        String message,
        Map<String, Object> context,
        String model,
        String thinking,
        String authorizationMode,
        List<String> attachmentIds,
        Map<String, Object> metadata,
        String idempotencyKey,
        Actor actor
) {
    public TaskRequest {
        context = context == null ? Map.of() : Map.copyOf(context);
        attachmentIds = attachmentIds == null ? List.of() : List.copyOf(attachmentIds);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        actor = actor == null ? Actor.system() : actor;
    }

    public TaskRequest(String entryAgent, String sessionId, String message, Map<String, Object> context,
                       String model, String thinking, String authorizationMode, String idempotencyKey, Actor actor) {
        this(entryAgent, sessionId, message, context, model, thinking, authorizationMode, List.of(), Map.of(), idempotencyKey, actor);
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private String entryAgent = "supervisor";
        private String sessionId;
        private String message;
        private Map<String, Object> context = new HashMap<>();
        private String model = "default";
        private String thinking = "medium";
        private String authorizationMode;
        private List<String> attachmentIds = List.of();
        private Map<String, Object> metadata = new HashMap<>();
        private String idempotencyKey;
        private Actor actor = Actor.system();

        public Builder entryAgent(String value) { entryAgent = value; return this; }
        public Builder sessionId(String value) { sessionId = value; return this; }
        public Builder message(String value) { message = value; return this; }
        public Builder context(Map<String, Object> value) { context = new HashMap<>(value); return this; }
        public Builder context(String key, Object value) { context.put(key, value); return this; }
        public Builder model(String value) { model = value; return this; }
        public Builder thinking(String value) { thinking = value; return this; }
        public Builder authorizationMode(String value) { authorizationMode = value; return this; }
        public Builder attachmentIds(List<String> value) { attachmentIds = value == null ? List.of() : List.copyOf(value); return this; }
        public Builder metadata(Map<String, Object> value) { metadata = new HashMap<>(value); return this; }
        public Builder idempotencyKey(String value) { idempotencyKey = value; return this; }
        public Builder actor(Actor value) { actor = value; return this; }
        public TaskRequest build() {
            if (message == null || message.isBlank()) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "message is required");
            return new TaskRequest(entryAgent, sessionId, message, context, model, thinking, authorizationMode,
                    attachmentIds, metadata, idempotencyKey, actor);
        }
    }
}
