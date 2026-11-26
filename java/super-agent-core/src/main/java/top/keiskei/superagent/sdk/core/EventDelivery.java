package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * An event leased to a consumer together with the fencing token required to
 * complete or fail that lease.
 */
public record EventDelivery(
        String eventId,
        String topic,
        String aggregateId,
        Map<String, Object> payload,
        int attempts,
        String leaseOwner,
        Instant leaseExpiresAt
) {
    public EventDelivery {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(aggregateId, "aggregateId");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(leaseOwner, "leaseOwner");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        payload = Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }
}
