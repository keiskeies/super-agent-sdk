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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcEventDeliveryStoreTest {
    private static final Instant EVENT_TIME = Instant.parse("2026-11-25T10:00:00.123456789Z");
    private static final Duration LEASE = Duration.ofMinutes(1);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };

    private JdbcDataSource dataSource;
    private ObjectMapper mapper;
    private JdbcEventDeliveryStore store;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:event-delivery-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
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
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void outboxHelperUsesCallerTransactionAndInsertsOnlyWhenAbsent() throws Exception {
        AgentEvent event = event("event-1", Map.of("value", "original"));
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            JdbcEventDeliveryStore.insertOutbox(connection, event, mapper);
            JdbcEventDeliveryStore.insertOutbox(connection, event, mapper);
            try (ResultSet rows = connection.createStatement().executeQuery(
                    "SELECT topic, aggregate_id, payload_json, created_at FROM sa_event_outbox")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("topic")).isEqualTo(event.type());
                assertThat(rows.getString("aggregate_id")).isEqualTo(event.runId());
                assertThat(mapper.readValue(rows.getString("payload_json"), MAP_TYPE))
                        .containsEntry("value", "original");
                assertThat(Instant.parse(rows.getString("created_at"))).isEqualTo(EVENT_TIME);
                assertThat(rows.next()).isFalse();
            }
            connection.rollback();
        }
        assertThat(count("SELECT COUNT(*) FROM sa_event_outbox")).isZero();

        insertCommitted(event);
        insertCommitted(event("event-1", Map.of("value", "replacement")));
        assertThat(count("SELECT COUNT(*) FROM sa_event_outbox")).isEqualTo(1);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT payload_json FROM sa_event_outbox")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("payload_json")).contains("original").doesNotContain("replacement");
        }
    }

    @Test
    void deliveriesAreIndependentPerConsumerAndClaimsHonorLimit() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        insertCommitted(event("event-2", Map.of("value", 2)));

        List<EventDelivery> alpha = store.claim("alpha", LEASE, 1);
        assertThat(alpha).hasSize(1);
        EventDelivery first = alpha.get(0);
        assertThat(first.eventId()).isEqualTo("event-1");
        assertThat(first.topic()).isEqualTo("topic-event-1");
        assertThat(first.aggregateId()).isEqualTo("run-event-1");
        assertThat(first.payload()).containsEntry("value", 1);
        assertThat(first.attempts()).isEqualTo(1);
        assertThat(first.leaseOwner()).isNotBlank();
        assertThat(first.leaseExpiresAt()).isAfter(Instant.now());

        List<EventDelivery> beta = store.claim("beta", LEASE, 1);
        assertThat(beta).extracting(EventDelivery::eventId).containsExactly("event-1");
        assertThat(beta.get(0).leaseOwner()).isNotEqualTo(first.leaseOwner());
        assertThat(count("SELECT COUNT(*) FROM sa_event_deliveries")).isEqualTo(4);

        assertThat(store.acknowledge("alpha", first.eventId(), first.leaseOwner())).isTrue();
        List<EventDelivery> alphaSecond = store.claim("alpha", LEASE, 10);
        assertThat(alphaSecond).extracting(EventDelivery::eventId).containsExactly("event-2");
        assertThat(store.claim("beta", LEASE, 10)).extracting(EventDelivery::eventId).containsExactly("event-2");
        assertThat(store.acknowledge("beta", "event-1", beta.get(0).leaseOwner())).isTrue();
        assertThat(store.claim("beta", LEASE, 10)).isEmpty();
        assertThat(store.acknowledge("alpha", alphaSecond.get(0).eventId(), alphaSecond.get(0).leaseOwner())).isTrue();
        assertThat(store.claim("beta", LEASE, 10)).isEmpty();
    }

    @Test
    void expiredLeaseIsReclaimedAndStaleOwnerCannotAckOrNack() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        EventDelivery stale = onlyClaim("consumer");

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE sa_event_deliveries SET lease_expires_at = ? WHERE event_id = ? AND consumer = ?")) {
            statement.setString(1, "2000-01-01T00:00:00.000000000Z");
            statement.setString(2, stale.eventId());
            statement.setString(3, "consumer");
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }

        assertThat(store.acknowledge("consumer", stale.eventId(), stale.leaseOwner())).isFalse();
        assertThat(store.retry("consumer", stale.eventId(), stale.leaseOwner(), "stale retry")).isFalse();
        assertThat(store.deadLetter("consumer", stale.eventId(), stale.leaseOwner(), "stale dead letter")).isFalse();
        assertThat(deliveryField(stale.eventId(), "consumer", "status")).isEqualTo("PENDING");
        assertThat(deliveryField(stale.eventId(), "consumer", "attempts")).isEqualTo("1");
        assertThat(deliveryField(stale.eventId(), "consumer", "last_error")).isNull();

        EventDelivery replacement = onlyClaim("consumer");
        assertThat(replacement.attempts()).isEqualTo(2);
        assertThat(replacement.leaseOwner()).isNotEqualTo(stale.leaseOwner());
        assertThat(store.acknowledge("consumer", stale.eventId(), stale.leaseOwner())).isFalse();
        assertThat(store.retry("consumer", stale.eventId(), stale.leaseOwner(), "stale retry")).isFalse();
        assertThat(store.deadLetter("consumer", stale.eventId(), stale.leaseOwner(), "stale dead letter")).isFalse();
        assertThat(store.acknowledge("consumer", replacement.eventId(), replacement.leaseOwner())).isTrue();
    }

    @Test
    void duplicateAckIsHarmlessAndInboxDeduplicates() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        insertCommitted(event("event-2", Map.of("value", 2)));
        EventDelivery first = store.claim("consumer", LEASE, 1).get(0);

        assertThat(store.acknowledge("consumer", first.eventId(), first.leaseOwner())).isTrue();
        assertThat(store.acknowledge("consumer", first.eventId(), first.leaseOwner())).isTrue();
        assertThat(store.acknowledge("consumer", first.eventId())).isTrue();
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox WHERE consumer = 'consumer'")).isEqualTo(1);
        assertThat(deliveryField(first.eventId(), "consumer", "status")).isEqualTo("DELIVERED");
        assertThat(deliveryField(first.eventId(), "consumer", "lease_owner")).isNull();
        assertThat(deliveryField(first.eventId(), "consumer", "delivered_at")).isNotNull();

        List<EventDelivery> remaining = store.claim("consumer", LEASE, 10);
        assertThat(remaining).extracting(EventDelivery::eventId).containsExactly("event-2");
        assertThat(store.acknowledge("consumer", remaining.get(0).eventId())).isTrue();
        assertThat(store.claim("consumer", LEASE, 10)).isEmpty();
    }

    @Test
    void retrySanitizesErrorsAndDeadLettersAtAttemptCap() throws Exception {
        store = new JdbcEventDeliveryStore(dataSource, mapper, 2);
        insertCommitted(event("event-1", Map.of("value", 1)));
        EventDelivery first = onlyClaim("consumer");
        String error = "Authorization: Bearer top-secret\npassword=\"quoted secret with spaces\"\n"
                + "x".repeat(2000) + " api_key=other-secret";

        assertThat(store.retry("consumer", first.eventId(), error)).isTrue();
        String lastError = deliveryField(first.eventId(), "consumer", "last_error");
        assertThat(lastError).hasSizeLessThanOrEqualTo(1024).contains("[REDACTED]")
                .doesNotContain("top-secret", "quoted secret", "other-secret", "\n");
        assertThat(deliveryField(first.eventId(), "consumer", "status")).isEqualTo("PENDING");
        assertThat(deliveryField(first.eventId(), "consumer", "lease_owner")).isNull();

        EventDelivery second = onlyClaim("consumer");
        assertThat(second.attempts()).isEqualTo(2);
        assertThat(store.retry("consumer", second.eventId(), second.leaseOwner(), "still failing")).isTrue();
        assertThat(deliveryField(second.eventId(), "consumer", "status")).isEqualTo("DEAD");
        assertThat(deliveryField(second.eventId(), "consumer", "last_error")).isEqualTo("still failing");
        assertThat(deliveryField(second.eventId(), "consumer", "delivered_at")).isNull();
        assertThat(store.claim("consumer", LEASE, 10)).isEmpty();
    }

    @Test
    void explicitDeadLetterStopsFurtherDelivery() throws Exception {
        insertCommitted(event("event-1", Map.of("value", 1)));
        EventDelivery delivery = onlyClaim("consumer");

        assertThat(store.deadLetter("consumer", delivery.eventId(), delivery.leaseOwner(),
                "password=hidden-value")).isTrue();
        assertThat(deliveryField(delivery.eventId(), "consumer", "status")).isEqualTo("DEAD");
        assertThat(deliveryField(delivery.eventId(), "consumer", "last_error"))
                .contains("[REDACTED]").doesNotContain("hidden-value");
        assertThat(deliveryField(delivery.eventId(), "consumer", "lease_owner")).isNull();
        assertThat(store.retry("consumer", delivery.eventId(), delivery.leaseOwner(), "too late")).isFalse();
        assertThat(store.claim("consumer", LEASE, 10)).isEmpty();
    }

    @Test
    void concurrentWorkersNeverLeaseTheSameDeliveryTwice() throws Exception {
        for (int index = 1; index <= 12; index++) {
            insertCommitted(event("event-" + index, Map.of("value", index)));
        }

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<List<EventDelivery>> first = executor.submit(() -> {
                ready.countDown();
                start.await();
                return new JdbcEventDeliveryStore(dataSource, mapper).claim("consumer", LEASE, 20);
            });
            Future<List<EventDelivery>> second = executor.submit(() -> {
                ready.countDown();
                start.await();
                return new JdbcEventDeliveryStore(dataSource, mapper).claim("consumer", LEASE, 20);
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<EventDelivery> claimed = new ArrayList<>();
            claimed.addAll(first.get(15, TimeUnit.SECONDS));
            claimed.addAll(second.get(15, TimeUnit.SECONDS));
            assertThat(claimed).hasSize(12);
            assertThat(claimed).extracting(EventDelivery::eventId).doesNotHaveDuplicates();
            assertThat(claimed).extracting(EventDelivery::leaseOwner).doesNotHaveDuplicates();
            assertThat(claimed).allSatisfy(delivery -> assertThat(delivery.attempts()).isEqualTo(1));
            assertThat(count("SELECT COUNT(*) FROM sa_event_deliveries WHERE consumer = 'consumer'")).isEqualTo(12);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private EventDelivery onlyClaim(String consumer) {
        List<EventDelivery> claimed = store.claim(consumer, LEASE, 1);
        assertThat(claimed).hasSize(1);
        return claimed.get(0);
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

    private static AgentEvent event(String eventId, Map<String, Object> payload) {
        return new AgentEvent(1, eventId, "run-" + eventId, 1, "topic-" + eventId,
                EVENT_TIME, "trace-" + eventId, payload);
    }
}
