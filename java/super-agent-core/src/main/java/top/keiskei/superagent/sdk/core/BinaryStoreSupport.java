package top.keiskei.superagent.sdk.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Locale;
import java.util.Objects;

/** Shared configuration and invariant helpers for binary store implementations. */
final class BinaryStoreSupport {
    static final long DEFAULT_MAX_ATTACHMENT_SIZE = 10L * 1024 * 1024;
    static final long DEFAULT_MAX_ARTIFACT_SIZE = 50L * 1024 * 1024;
    static final Duration DEFAULT_ATTACHMENT_TTL = Duration.ofHours(24);
    static final Duration DEFAULT_ARTIFACT_TTL = Duration.ofDays(30);
    static final ContentScanner DEFAULT_SCANNER = (content, mimeType) -> { };

    /* Fixed-width UTC strings sort chronologically and retain nanosecond precision. */
    static final DateTimeFormatter UTC_FORMAT = new DateTimeFormatterBuilder()
            .appendInstant(9)
            .toFormatter(Locale.ROOT);

    private BinaryStoreSupport() {
    }

    static String identifier(String value, String field) {
        if (value == null || value.isBlank()) {
            throw validation(field + " must not be blank");
        }
        if (value.length() > 255 || containsControl(value)) {
            throw validation(field + " is invalid");
        }
        return value;
    }

    static long maxSize(long value, String field) {
        if (value < 0) {
            throw validation(field + " must not be negative");
        }
        return value;
    }

    static Duration ttl(Duration value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isZero() || value.isNegative()) {
            throw validation(field + " must be positive");
        }
        return value;
    }

    static Clock clock(Clock value) {
        return Objects.requireNonNull(value, "clock");
    }

    static ContentScanner scanner(ContentScanner value) {
        return Objects.requireNonNull(value, "contentScanner");
    }

    static Instant expiresAt(Instant createdAt, Duration ttl) {
        try {
            return createdAt.plus(ttl);
        } catch (RuntimeException error) {
            throw validation("Expiry is outside the supported Instant range");
        }
    }

    static Instant now(Clock clock) {
        return clock.instant();
    }

    static boolean expired(Instant expiresAt, Instant now) {
        return !now.isBefore(expiresAt);
    }

    static String utc(Instant value) {
        return UTC_FORMAT.format(value);
    }

    static Instant parseUtc(String value) {
        return Instant.parse(value);
    }

    static SuperAgentException validation(String message) {
        return new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, message);
    }

    static SuperAgentException notFound(String kind, String id) {
        return new SuperAgentException(ErrorCode.TOOL_NOT_FOUND,
                kind + " not found or expired: " + id);
    }

    static SuperAgentException storageFailure(String operation, Exception cause) {
        SuperAgentException failure = new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE,
                "Unable to " + operation);
        failure.initCause(cause);
        return failure;
    }

    static boolean containsControl(String value) {
        return value.chars().anyMatch(Character::isISOControl);
    }
}
