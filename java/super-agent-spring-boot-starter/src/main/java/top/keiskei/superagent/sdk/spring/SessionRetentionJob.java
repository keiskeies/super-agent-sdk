package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SessionRetention;
import top.keiskei.superagent.sdk.core.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

/** Schedules bounded retention passes without overlapping executions. */
public final class SessionRetentionJob implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SessionRetentionJob.class);

    private final SessionStore store;
    private final SessionRetention.Policy policy;
    private final int batchSize;
    private final ScheduledFuture<?> task;

    public SessionRetentionJob(SessionStore store, ScheduledExecutorService scheduler,
                               SdkConfig.RetentionConfig config) {
        if (store == null || scheduler == null || config == null) {
            throw new IllegalArgumentException("Store, scheduler, and retention configuration are required");
        }
        this.store = store;
        this.policy = new SessionRetention.Policy(
                Durations.parse(config.getArchiveAfter()), Durations.parse(config.getPurgeAfter()),
                Durations.parse(config.getOutboxRetention()), Durations.parse(config.getDeliveredRetention()),
                Durations.parse(config.getDeadLetterRetention()), Durations.parse(config.getInboxRetention()),
                Durations.parse(config.getResolvedToolOutcomeRetention()));
        SessionRetention.validateBatchSize(config.getBatchSize());
        this.batchSize = config.getBatchSize();
        Duration interval = Durations.parse(config.getCleanupInterval());
        if (interval.compareTo(Duration.ofMillis(1)) < 0) {
            throw new IllegalArgumentException("Retention cleanup interval must be at least 1ms");
        }
        this.task = scheduler.scheduleWithFixedDelay(this::runNow, interval.toMillis(), interval.toMillis(),
                java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** Runs one pass; failures are logged and do not cancel subsequent scheduled passes. */
    public SessionRetention.Result runNow() {
        try {
            return store.runRetention(policy, Instant.now(), batchSize);
        } catch (RuntimeException error) {
            LOG.warn("Session retention cleanup failed", error);
            return SessionRetention.Result.empty();
        }
    }

    @Override
    public void close() {
        task.cancel(false);
    }
}
