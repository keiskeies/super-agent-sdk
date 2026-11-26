package top.keiskei.superagent.sdk.core;

import java.time.Instant;

/**
 * Immutable metadata for a session attachment. Binary content is held by a
 * {@link BinaryStore} and is never part of this reference.
 */
public record AttachmentRef(
        String id,
        String tenantId,
        String sessionId,
        String name,
        String mimeType,
        long size,
        String sha256,
        Instant createdAt,
        Instant expiresAt
) {
}
