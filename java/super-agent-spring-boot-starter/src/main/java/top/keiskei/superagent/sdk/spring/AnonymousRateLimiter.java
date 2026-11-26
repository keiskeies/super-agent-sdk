package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.SdkConfig;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory fixed-window limiter for anonymous run creation. It is intentionally
 * process-local; multi-instance deployments should enforce limits at the edge.
 */
final class AnonymousRateLimiter {
    private static final int CLEANUP_THRESHOLD = 10_000;
    private final SuperAgentProperties properties;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    AnonymousRateLimiter(SuperAgentProperties properties) {
        this.properties = properties;
    }

    boolean allow(Actor actor) {
        if (!HostIntegrationSupport.isAnonymous(actor)) return true;
        SdkConfig.AnonymousConfig anonymous = properties.effectiveConfig().getIntegration()
                .getServer().getAnonymous();
        if (!anonymous.isEnabled()) return true;
        int limit = HostIntegrationSupport.parseRateCount(anonymous.getRateLimit());
        Duration duration = HostIntegrationSupport.parseRateWindow(anonymous.getRateLimit());
        long windowNanos = Math.max(1, duration.toNanos());
        long now = System.nanoTime();
        String key = actor.tenantId() + ":" + actor.userId();
        Window window = windows.compute(key, (ignored, current) -> {
            if (current == null || now - current.startNanos >= windowNanos) {
                return new Window(now, 1);
            }
            return new Window(current.startNanos, current.count + 1);
        });
        if (windows.size() > CLEANUP_THRESHOLD) cleanup(now, windowNanos);
        return window.count <= limit;
    }

    private void cleanup(long now, long windowNanos) {
        windows.entrySet().removeIf(entry -> now - entry.getValue().startNanos >= windowNanos * 2);
    }

    private record Window(long startNanos, int count) { }
}