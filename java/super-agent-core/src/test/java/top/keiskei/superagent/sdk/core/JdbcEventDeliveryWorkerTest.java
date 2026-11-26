package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcEventDeliveryWorkerTest {
    private static final Instant EVENT_TIME = Instant.parse("2026-11-25T10:00:00.123456789Z");
    private static final Duration POLL_INTERVAL = Duration.ofHours(1);
    private static final Duration LEASE = Duration.ofMinutes(1);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };

    private JdbcDataSource dataSource;
    private ObjectMapper mapper;
    private JdbcEventDeliveryStore store;
    private JdbcEventDeliveryWorker worker;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:event-worker-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        mapper = new ObjectMapper().findAndRegisterModules();
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE sa_event_outbox (
                        event_id VARCHAR(255) PRIMARY KEY,
                        topic VARCHAR(255) NOT NULL,
                        aggregate_id VARCHAR(255) NOT NULL,
                        payload_json CLOB NOT NULL,
                        created_at VARCHAR(64) NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE sa_event_deliveries (
                        event_id VARCHAR(255) NOT NULL,
                        consumer VARCHAR(255) NOT NULL,
                        status VARCHAR(16) NOT NULL,
                        attempts INTEGER NOT NULL DEFAULT 0,
                        lease_owner VARCHAR(255),
                        lease_expires_at VARCHAR(64),
                        last_error VARCHAR(1024),
                        delivered_at VARCHAR(64),
                        created_at VARCHAR(64) NOT NULL,
                        updated_at VARCHAR(64) NOT NULL,
                        PRIMARY KEY (event_id, consumer),
                        CONSTRAINT ck_sa_event_delivery_status CHECK (status IN ('PENDING', 'DELIVERED', 'DEAD')),
                        CONSTRAINT fk_sa_event_delivery_outbox
                            FOREIGN KEY (event_id) REFERENCES sa_event_outbox (event_id)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE sa_event_inbox (
                        consumer VARCHAR(255) NOT NULL,
                        event_id VARCHAR(255) NOT NULL,
                        processed_at VARCHAR(64) NOT NULL,
                        PRIMARY KEY (consumer, event_id),
                        CONSTRAINT fk_sa_event_inbox_outbox
                            FOREIGN KEY (event_id) REFERENCES sa_event_outbox (event_id)
                    )
                    """);
            statement.execute("""
                    CREATE INDEX idx_sa_event_delivery_claim
                        ON sa_event_deliveries (consumer, status, lease_expires_at)
                    """);
            statement.execute("""
                    CREATE TABLE sa_retention_gate (
                        gate_id VARCHAR(64) PRIMARY KEY,
                        updated_at VARCHAR(64) NOT NULL
                    )
                    """);
            statement.execute("INSERT INTO sa_retention_gate VALUES ('default', '1970-01-01T00:00:00Z')");
        }
        store = new JdbcEventDeliveryStore(dataSource, mapper);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (worker != null) {
            worker.close();
        }
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void acknowledgesOnlyAfterAcceptAndRecordsInbox() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        List<EventDelivery> accepted = new ArrayList<>();
        worker = worker(List.of(consumer("alpha", delivery -> {
            accepted.add(delivery);
            assertThat(deliveryField(delivery.eventId(), "alpha", "status")).isEqualTo("PENDING");
            assertThat(deliveryField(delivery.eventId(), "alpha", "lease_owner")).isEqualTo(delivery.leaseOwner());
            assertThat(count("SELECT COUNT(*) FROM sa_event_inbox")).isZero();
        })), 10);

        assertThat(worker.poll()).isEqualTo(1);

        assertThat(accepted).hasSize(1);
        EventDelivery delivery = accepted.get(0);
        assertThat(delivery.eventId()).isEqualTo("event-1");
        assertThat(delivery.topic()).isEqualTo("topic-event-1");
        assertThat(delivery.aggregateId()).isEqualTo("run-event-1");
        assertThat(delivery.payload()).containsEntry("value", 1);
        assertThat(delivery.attempts()).isEqualTo(1);
        assertThat(delivery.leaseOwner()).isNotBlank();
        assertThat(delivery.leaseExpiresAt()).isAfter(Instant.now());
        assertThat(deliveryField(delivery.eventId(), "alpha", "status")).isEqualTo("DELIVERED");
        assertThat(deliveryField(delivery.eventId(), "alpha", "lease_owner")).isNull();
        assertThat(deliveryField(delivery.eventId(), "alpha", "delivered_at")).isNotNull();
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox WHERE consumer = 'alpha' AND event_id = 'event-1'"))
                .isEqualTo(1);
        assertThat(worker.poll()).isZero();
        assertThat(accepted).hasSize(1);
    }

    @Test
    void retriesSanitizedFailureAndReclaimsIt() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        List<EventDelivery> accepted = new ArrayList<>();
        worker = worker(List.of(consumer("alpha", delivery -> {
            accepted.add(delivery);
            if (delivery.attempts() == 1) {
                throw new IllegalStateException("Authorization: Bearer top-secret\n"
                        + "password=\"quoted secret with spaces\"\n"
                        + "x".repeat(1000) + "\uD840\uDC00".repeat(1000) + " api_key=other-secret");
            }
        })), 10);

        assertThat(worker.poll()).isEqualTo(1);

        EventDelivery first = accepted.get(0);
        String lastError = deliveryField(first.eventId(), "alpha", "last_error");
        assertThat(lastError).hasSizeLessThanOrEqualTo(1024).contains("[REDACTED]")
                .doesNotContain("top-secret", "quoted secret", "other-secret", "\n");
        assertThat(deliveryField(first.eventId(), "alpha", "status")).isEqualTo("PENDING");
        assertThat(deliveryField(first.eventId(), "alpha", "attempts")).isEqualTo("1");
        assertThat(deliveryField(first.eventId(), "alpha", "lease_owner")).isNull();
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox")).isZero();

        assertThat(worker.poll()).isEqualTo(1);

        assertThat(accepted).hasSize(2);
        EventDelivery second = accepted.get(1);
        assertThat(second.attempts()).isEqualTo(2);
        assertThat(second.leaseOwner()).isNotEqualTo(first.leaseOwner());
        assertThat(deliveryField(second.eventId(), "alpha", "status")).isEqualTo("DELIVERED");
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox WHERE consumer = 'alpha' AND event_id = 'event-1'"))
                .isEqualTo(1);
        assertThat(worker.poll()).isZero();
    }

    @Test
    void pollsConsumersIndependentlyWhenOneFails() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        List<String> alphaEvents = new ArrayList<>();
        List<String> betaEvents = new ArrayList<>();
        worker = worker(List.of(
                consumer("alpha", delivery -> {
                    alphaEvents.add(delivery.eventId());
                    throw new IllegalStateException("alpha failed");
                }),
                consumer("beta", delivery -> betaEvents.add(delivery.eventId()))
        ), 10);

        assertThat(worker.poll()).isEqualTo(2);

        assertThat(alphaEvents).containsExactly("event-1");
        assertThat(betaEvents).containsExactly("event-1");
        assertThat(deliveryField("event-1", "alpha", "status")).isEqualTo("PENDING");
        assertThat(deliveryField("event-1", "beta", "status")).isEqualTo("DELIVERED");
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox WHERE consumer = 'alpha'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox WHERE consumer = 'beta'")).isEqualTo(1);
        assertThat(worker.poll()).isEqualTo(1);
        assertThat(alphaEvents).containsExactly("event-1", "event-1");
        assertThat(betaEvents).containsExactly("event-1");
    }

    @Test
    void honorsBatchSizeAndProcessesDeliveriesInClaimOrder() throws Exception {
        for (int index = 1; index <= 3; index++) {
            insertCommitted(event("event-" + index, Map.of("value", index)));
        }
        List<String> accepted = new ArrayList<>();
        worker = worker(List.of(consumer("alpha", delivery -> accepted.add(delivery.eventId()))), 2);

        assertThat(worker.poll()).isEqualTo(2);
        assertThat(accepted).containsExactly("event-1", "event-2");
        assertThat(deliveryField("event-1", "alpha", "status")).isEqualTo("DELIVERED");
        assertThat(deliveryField("event-2", "alpha", "status")).isEqualTo("DELIVERED");
        assertThat(deliveryField("event-3", "alpha", "status")).isEqualTo("PENDING");
        assertThat(deliveryField("event-3", "alpha", "attempts")).isEqualTo("0");

        assertThat(worker.poll()).isEqualTo(1);
        assertThat(accepted).containsExactly("event-1", "event-2", "event-3");
    }

    @Test
    void closeIsIdempotentAndPreventsFurtherPolling() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        AtomicBoolean invoked = new AtomicBoolean();
        worker = worker(List.of(consumer("alpha", delivery -> invoked.set(true))), 10);

        worker.close();
        worker.close();

        assertThat(worker.poll()).isZero();
        assertThat(invoked).isFalse();
        assertThat(count("SELECT COUNT(*) FROM sa_event_outbox")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM sa_event_deliveries")).isZero();
    }

    @Test
    void scheduledPollingUsesADaemonNeverOverlapsAndClosesPromptly() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch manualStarted = new CountDownLatch(1);
        AtomicBoolean daemon = new AtomicBoolean();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximumActive = new AtomicInteger();
        worker = worker(List.of(consumer("alpha", delivery -> {
            daemon.set(Thread.currentThread().isDaemon());
            int current = active.incrementAndGet();
            maximumActive.accumulateAndGet(current, Math::max);
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release the consumer");
                }
            } finally {
                active.decrementAndGet();
            }
        })), Duration.ofMillis(10), 10);
        ExecutorService caller = Executors.newFixedThreadPool(2);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<Integer> manualPoll = caller.submit(() -> {
                manualStarted.countDown();
                return worker.poll();
            });
            assertThat(manualStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> manualPoll.get(100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            Future<?> closing = caller.submit(worker::close);
            closing.get(1, TimeUnit.SECONDS);
            worker.close();
            release.countDown();

            assertThat(manualPoll.get(5, TimeUnit.SECONDS)).isZero();
            assertThat(daemon).isTrue();
            assertThat(maximumActive).hasValue(1);
            assertThat(deliveryField("event-1", "alpha", "status")).isEqualTo("PENDING");
            assertThat(deliveryField("event-1", "alpha", "attempts")).isEqualTo("1");
            assertThat(deliveryField("event-1", "alpha", "lease_owner")).isNull();
            assertThat(count("SELECT COUNT(*) FROM sa_event_inbox")).isZero();
        } finally {
            release.countDown();
            worker.close();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void validatesConfigurationAndConsumerNames() {
        EventConsumer alpha = consumer("alpha", delivery -> { });
        EventConsumer duplicate = consumer("alpha", delivery -> { });

        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(null, List.of(alpha), POLL_INTERVAL, 1, LEASE))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, null, POLL_INTERVAL, 1, LEASE))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(), POLL_INTERVAL, 1, LEASE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, java.util.Arrays.asList(alpha, null), POLL_INTERVAL, 1, LEASE))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(consumer(" ", delivery -> { })), POLL_INTERVAL, 1, LEASE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(alpha, duplicate), POLL_INTERVAL, 1, LEASE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unique");
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(alpha), POLL_INTERVAL, 0, LEASE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(alpha), Duration.ZERO, 1, LEASE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(alpha), Duration.ofMillis(-1), 1, LEASE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(alpha), POLL_INTERVAL, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcEventDeliveryWorker(store, List.of(alpha), POLL_INTERVAL, 1, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void doesNotCatchErrorsFromConsumers() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        worker = worker(List.of(consumer("alpha", delivery -> {
            throw new AssertionError("fatal consumer failure");
        })), 10);

        assertThatThrownBy(worker::poll).isInstanceOf(AssertionError.class).hasMessageContaining("fatal");

        assertThat(deliveryField("event-1", "alpha", "status")).isEqualTo("PENDING");
        assertThat(deliveryField("event-1", "alpha", "attempts")).isEqualTo("1");
        assertThat(deliveryField("event-1", "alpha", "lease_owner")).isNotNull();
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox")).isZero();
    }

    private JdbcEventDeliveryWorker worker(Collection<EventConsumer> consumers, int batchSize) {
        return worker(consumers, POLL_INTERVAL, batchSize);
    }

    private JdbcEventDeliveryWorker worker(Collection<EventConsumer> consumers, Duration pollInterval, int batchSize) {
        worker = new JdbcEventDeliveryWorker(store, consumers, pollInterval, batchSize, LEASE);
        return worker;
    }

    private void insertCommitted(AgentEvent event) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                JdbcEventDeliveryStore.insertOutbox(connection, event, mapper);
                connection.commit();
            } catch (SQLException | RuntimeException error) {
                connection.rollback();
                throw error;
            }
        }
    }

    private String deliveryField(String eventId, String consumer, String column) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT " + column + " FROM sa_event_deliveries WHERE event_id = ? AND consumer = ?")) {
            statement.setString(1, eventId);
            statement.setString(2, consumer);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getString(column);
            }
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getLong(1);
        }
    }

    private static EventConsumer consumer(String name, DeliveryHandler handler) {
        return new EventConsumer() {
            @Override
            public String consumerName() { return name; }

            @Override
            public void accept(EventDelivery delivery) throws Exception { handler.accept(delivery); }
        };
    }

    private static AgentEvent event(String eventId, Map<String, Object> payload) {
        return new AgentEvent(1, eventId, "run-" + eventId, 1, "topic-" + eventId,
                EVENT_TIME, "trace-" + eventId, payload);
    }

    @FunctionalInterface
    private interface DeliveryHandler {
        void accept(EventDelivery delivery) throws Exception;
    }
}
