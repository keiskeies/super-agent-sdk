package top.keiskei.superagent.sdk.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public final class JdbcEventDeliveryWorker implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcEventDeliveryWorker.class);
    private static final int MAX_FAILURE_SUMMARY_LENGTH = 1024;
    private static final String REDACTED = "[REDACTED]";
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(https?://)[^/@\\s:]+:[^/@\\s]+@");
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b");
    private static final Pattern QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?is)(authorization|api[-_]?key|access[-_]?token|refresh[-_]?token|id[-_]?token|secret|password|passwd|credential|cookie)"
                    + "\\s*[:=]\\s*([\"'])(.*?)\\2");
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)(authorization|api[-_]?key|access[-_]?token|refresh[-_]?token|id[-_]?token|secret|password|passwd|credential|cookie)"
                    + "\\s*[:=]\\s*[\"']?([^\"',;\\s&}]+)");
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\p{Cntrl}\\p{Cf}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final JdbcEventDeliveryStore store;
    private final List<RegisteredConsumer> consumers;
    private final int batchSize;
    private final Duration leaseDuration;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    public JdbcEventDeliveryWorker(JdbcEventDeliveryStore store, Collection<EventConsumer> consumers,
                                   Duration pollInterval, int batchSize, Duration leaseDuration) {
        this.store = Objects.requireNonNull(store, "store");
        this.consumers = registeredConsumers(consumers);
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        this.batchSize = batchSize;
        this.leaseDuration = positiveDuration(leaseDuration, "leaseDuration");
        long initialDelay = positiveDuration(pollInterval, "pollInterval").toNanos();
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "super-agent-event-delivery-worker");
            thread.setDaemon(true);
            return thread;
        });
        this.executor.scheduleWithFixedDelay(this::scheduledPoll, initialDelay, initialDelay, TimeUnit.NANOSECONDS);
    }

    public synchronized int poll() {
        if (closed.get()) {
            return 0;
        }
        int processed = 0;
        for (RegisteredConsumer consumer : consumers) {
            if (closed.get()) {
                break;
            }
            try {
                processed += pollConsumer(consumer);
            } catch (RuntimeException error) {
                LOGGER.warn("Event delivery polling failed for consumer {}", consumer.name(), error);
            }
        }
        return processed;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdownNow();
        }
    }

    private int pollConsumer(RegisteredConsumer consumer) {
        List<EventDelivery> deliveries = store.claim(consumer.name(), leaseDuration, batchSize);
        int processed = 0;
        for (EventDelivery delivery : deliveries) {
            if (closed.get()) {
                break;
            }
            try {
                consumer.consumer().accept(delivery);
            } catch (Exception error) {
                store.retry(consumer.name(), delivery.eventId(), delivery.leaseOwner(), failureSummary(error));
                processed++;
                continue;
            }
            store.acknowledge(consumer.name(), delivery.eventId(), delivery.leaseOwner());
            processed++;
        }
        return processed;
    }

    private void scheduledPoll() {
        try {
            poll();
        } catch (RuntimeException error) {
            LOGGER.warn("Event delivery polling failed", error);
        }
    }

    private static List<RegisteredConsumer> registeredConsumers(Collection<EventConsumer> consumers) {
        Objects.requireNonNull(consumers, "consumers");
        if (consumers.isEmpty()) {
            throw new IllegalArgumentException("consumers must not be empty");
        }
        List<RegisteredConsumer> registrations = new ArrayList<>(consumers.size());
        Set<String> names = new HashSet<>();
        for (EventConsumer consumer : consumers) {
            Objects.requireNonNull(consumer, "consumer");
            String name = Objects.requireNonNull(consumer.consumerName(), "consumerName");
            if (name.isBlank()) {
                throw new IllegalArgumentException("consumerName must not be blank");
            }
            if (!names.add(name)) {
                throw new IllegalArgumentException("consumerName must be unique: " + name);
            }
            registrations.add(new RegisteredConsumer(name, consumer));
        }
        return List.copyOf(registrations);
    }

    private static Duration positiveDuration(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return duration;
    }

    private static String failureSummary(Exception error) {
        String message = error.getMessage();
        String summary = error.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
        summary = PRIVATE_KEY.matcher(summary).replaceAll(REDACTED);
        summary = URL_CREDENTIALS.matcher(summary).replaceAll("$1" + REDACTED + "@");
        summary = BEARER_TOKEN.matcher(summary).replaceAll("Bearer " + REDACTED);
        summary = JWT.matcher(summary).replaceAll(REDACTED);
        summary = QUOTED_SECRET_ASSIGNMENT.matcher(summary)
                .replaceAll(match -> match.group(1) + "=" + REDACTED);
        summary = SECRET_ASSIGNMENT.matcher(summary).replaceAll(match -> match.group(1) + "=" + REDACTED);
        summary = CONTROL_CHARACTERS.matcher(summary).replaceAll(" ");
        summary = WHITESPACE.matcher(summary).replaceAll(" ").trim();
        if (summary.length() > MAX_FAILURE_SUMMARY_LENGTH) {
            int end = MAX_FAILURE_SUMMARY_LENGTH - 3;
            if (Character.isHighSurrogate(summary.charAt(end - 1))
                    && Character.isLowSurrogate(summary.charAt(end))) {
                end--;
            }
            summary = summary.substring(0, end) + "...";
        }
        return summary;
    }

    private record RegisteredConsumer(String name, EventConsumer consumer) { }
}
