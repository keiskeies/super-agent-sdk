package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.Map;

public record Session(String sessionId, Actor actor, Instant createdAt, Map<String, Object> metadata,
                      Instant archivedAt) {
    public Session(String sessionId, Actor actor, Instant createdAt, Map<String, Object> metadata) {
        this(sessionId, actor, createdAt, metadata, null);
    }

    public Session {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public boolean isArchived() {
        return archivedAt != null;
    }
}
