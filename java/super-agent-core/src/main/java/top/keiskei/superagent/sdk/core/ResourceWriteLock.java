package top.keiskei.superagent.sdk.core;

import java.time.Instant;

/**
 * An immutable, fenced ownership claim for a resource write.
 */
public record ResourceWriteLock(String tenantId, String resourceType, String resourceId,
                                String ownerId, long fencingToken, Instant expiresAt) {
    public ResourceWriteLock {
        requireIdentifier(tenantId, "tenantId");
        requireIdentifier(resourceType, "resourceType");
        requireIdentifier(resourceId, "resourceId");
        requireIdentifier(ownerId, "ownerId");
        if (fencingToken <= 0) {
            throw new IllegalArgumentException("fencingToken must be positive");
        }
        if (expiresAt == null) {
            throw new IllegalArgumentException("expiresAt must not be null");
        }
    }

    private static void requireIdentifier(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
