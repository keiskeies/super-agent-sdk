package top.keiskei.superagent.sdk.core;

import java.time.Instant;

/**
 * Immutable metadata for a run artifact. Binary content is held by a
 * {@link BinaryStore} and is never part of this reference.
 */
public record ArtifactRef(
        String id,
        String tenantId,
        String sessionId,
        String runId,
        String name,
        String mimeType,
        long size,
        String sha256,
        Instant createdAt,
        Instant expiresAt
) {
}
