package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcSessionRetentionTest extends SessionRetentionContractTest {
    private static final Actor ACTOR = new Actor("tenant-delivery", "user", Set.of("admin"), "service");
    private static final Instant OLD = Instant.parse("2026-11-01T00:00:00Z");
    private static final SessionRetention.Policy DELIVERY_POLICY = new SessionRetention.Policy(
            Duration.ofNanos(1), Duration.ofDays(1), Duration.ofHours(1), Duration.ofHours(1),
            Duration.ofHours(2), Duration.ofHours(1), Duration.ofHours(1));

    private JdbcDataSource dataSource;
    private ObjectMapper mapper;

    @Override
    protected SessionStore newStore() throws SQLException {
        if (dataSource == null) {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:retention-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            dataSource.setUser("sa");
            mapper = new ObjectMapper().findAndRegisterModules();
        }
        return new JdbcSessionStore(dataSource, mapper);
    }

    @Override
    protected SessionStore secondStore() throws SQLException {
        newStore();
        return new JdbcSessionStore(dataSource, mapper, false);
    }

    @AfterEach
    void shutDownDatabase() throws SQLException {
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void deliveryRetentionKeepsPendingRecentDeadAndUnclaimedOutboxData() throws Exception {
        List<Session> sessions = List.of(session(), session(), session(), session(), session());
        List<Run> runs = sessions.stream().map(this::terminalRun).toList();
        List<String> eventIds = new java.util.ArrayList<>(runs.subList(0, 4).stream()
                .map(this::append).toList());
        JdbcEventDeliveryStore delivery = new JdbcEventDeliveryStore(dataSource, mapper);
        assertThat(delivery.claim("worker", Duration.ofMinutes(1), 10)).hasSize(4);
        eventIds.add(append(runs.get(4)));
        assertThat(delivery.acknowledge("worker", eventIds.get(0))).isTrue();
        assertThat(delivery.deadLetter("worker", eventIds.get(1), "failed")).isTrue();
        assertThat(delivery.acknowledge("worker", eventIds.get(3))).isTrue();
        // Event five has never had a delivery row and must not be mistaken for delivered data.
        assertThat(store.runRetention(ARCHIVE_POLICY_FOR_DELIVERY, retentionNow(), 10).sessionsArchived()).isEqualTo(5);

        Instant now = retentionNow();
        update("UPDATE sa_event_outbox SET created_at = ?", OLD.toString());
        update("UPDATE sa_event_deliveries SET delivered_at = ?, updated_at = ? WHERE event_id = ? AND status = 'DELIVERED'",
                now.minus(Duration.ofHours(3)).toString(), now.minus(Duration.ofHours(3)).toString(), eventIds.get(0));
        update("UPDATE sa_event_deliveries SET delivered_at = ?, updated_at = ? WHERE event_id = ? AND status = 'DELIVERED'",
                now.toString(), now.toString(), eventIds.get(3));
        update("UPDATE sa_event_deliveries SET updated_at = ? WHERE event_id = ? AND status = 'DEAD'",
                now.toString(), eventIds.get(1));
        update("UPDATE sa_event_inbox SET processed_at = ? WHERE event_id = ?",
                now.minus(Duration.ofHours(3)).toString(), eventIds.get(0));
        update("UPDATE sa_event_inbox SET processed_at = ? WHERE event_id = ?", now.toString(), eventIds.get(3));

        SessionRetention.Result first = store.runRetention(DELIVERY_POLICY, now, 10);
        assertThat(first.deliveredDeliveriesDeleted()).isEqualTo(1);
        assertThat(first.inboxRecordsDeleted()).isEqualTo(1);
        assertThat(first.deadDeliveriesDeleted()).isZero();
        assertThat(first.outboxRecordsDeleted()).isZero();
        assertThat(deliveryState(eventIds.get(0))).isNull();
        assertThat(deliveryState(eventIds.get(1))).isEqualTo("DEAD");
        assertThat(deliveryState(eventIds.get(2))).isEqualTo("PENDING");
        assertThat(deliveryState(eventIds.get(3))).isEqualTo("DELIVERED");
        assertThat(deliveryState(eventIds.get(4))).isNull();
        assertThat(count("SELECT COUNT(*) FROM sa_event_outbox")).isEqualTo(5);

        SessionRetention.Result later = store.runRetention(DELIVERY_POLICY, now.plus(Duration.ofHours(3)), 10);
        assertThat(later.deliveredDeliveriesDeleted()).isEqualTo(1);
        assertThat(later.inboxRecordsDeleted()).isEqualTo(1);
        assertThat(later.deadDeliveriesDeleted()).isEqualTo(1);
        assertThat(deliveryState(eventIds.get(1))).isNull();
        assertThat(deliveryState(eventIds.get(2))).isEqualTo("PENDING");
        assertThat(deliveryState(eventIds.get(3))).isNull();
        assertThat(count("SELECT COUNT(*) FROM sa_event_outbox")).isEqualTo(5);
    }

    @Test
    void pendingDeliveryBlocksPurgeUntilAcknowledgementAndAllWindowsExpire() throws Exception {
        Session session = session();
        Run run = terminalRun(session);
        String eventId = append(run);
        JdbcEventDeliveryStore delivery = new JdbcEventDeliveryStore(dataSource, mapper);
        delivery.claim("worker", Duration.ofMinutes(1), 1);
        assertThat(store.runRetention(ARCHIVE_POLICY_FOR_DELIVERY, retentionNow(), 10).sessionsArchived()).isEqualTo(1);
        Instant now = retentionNow();
        update("UPDATE sa_event_outbox SET created_at = ?", OLD.toString());
        update("UPDATE sa_event_deliveries SET created_at = ?, updated_at = ? WHERE status = 'PENDING'",
                OLD.toString(), OLD.toString());

        SessionRetention.Policy purgePolicy = new SessionRetention.Policy(
                Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofHours(1), Duration.ofHours(1),
                Duration.ofHours(2), Duration.ofHours(1), Duration.ofHours(1));
        assertThat(store.runRetention(purgePolicy, now, 10).sessionsPurged()).isZero();
        assertThat(store.getSession(session.sessionId())).isPresent();
        assertThat(deliveryState(eventId)).isEqualTo("PENDING");

        assertThat(delivery.acknowledge("worker", eventId)).isTrue();
        update("UPDATE sa_event_deliveries SET delivered_at = ?, updated_at = ? WHERE status = 'DELIVERED'",
                OLD.toString(), OLD.toString());
        update("UPDATE sa_event_inbox SET processed_at = ?", OLD.toString());
        SessionRetention.Result purged = store.runRetention(purgePolicy, now.plusSeconds(1), 10);
        assertThat(purged.sessionsPurged()).isEqualTo(1);
        assertThat(purged.deliveredDeliveriesDeleted()).isEqualTo(1);
        assertThat(purged.inboxRecordsDeleted()).isEqualTo(1);
        assertThat(purged.outboxRecordsDeleted()).isEqualTo(1);
        assertThat(store.getSession(session.sessionId())).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM sa_event_outbox")).isZero();
    }

    @Test
    void recentDeadLetterBlocksPurgeUntilDeadLetterRetentionExpires() throws Exception {
        Session session = session();
        Run run = terminalRun(session);
        String eventId = append(run);
        JdbcEventDeliveryStore delivery = new JdbcEventDeliveryStore(dataSource, mapper);
        delivery.claim("worker", Duration.ofMinutes(1), 1);
        delivery.deadLetter("worker", eventId, "failed");
        assertThat(store.runRetention(ARCHIVE_POLICY_FOR_DELIVERY, retentionNow(), 10).sessionsArchived()).isEqualTo(1);
        Instant now = retentionNow();
        update("UPDATE sa_event_outbox SET created_at = ?", OLD.toString());
        SessionRetention.Policy purgePolicy = new SessionRetention.Policy(
                Duration.ofNanos(1), Duration.ofNanos(1), Duration.ofHours(1), Duration.ofHours(1),
                Duration.ofHours(2), Duration.ofHours(1), Duration.ofHours(1));

        assertThat(store.runRetention(purgePolicy, now.plusSeconds(1_800), 10).sessionsPurged()).isZero();
        assertThat(deliveryState(eventId)).isEqualTo("DEAD");
        SessionRetention.Result purged = store.runRetention(purgePolicy, now.plus(Duration.ofHours(3)), 10);
        assertThat(purged.deadDeliveriesDeleted()).isEqualTo(1);
        assertThat(purged.sessionsPurged()).isEqualTo(1);
        assertThat(purged.outboxRecordsDeleted()).isEqualTo(1);
    }

    @Test
    void eachDeliveryCleanupCategoryHonorsItsBatchLimit() throws Exception {
        for (int index = 0; index < 4; index++) {
            Run run = terminalRun(session());
            append(run);
        }
        JdbcEventDeliveryStore delivery = new JdbcEventDeliveryStore(dataSource, mapper);
        List<String> ids = delivery.claim("worker", Duration.ofMinutes(1), 10).stream()
                .map(d -> d.eventId()).toList();
        for (String id : ids) delivery.acknowledge("worker", id);
        assertThat(store.runRetention(ARCHIVE_POLICY_FOR_DELIVERY, retentionNow(), 10).sessionsArchived()).isEqualTo(4);
        update("UPDATE sa_event_deliveries SET delivered_at = ?, updated_at = ? WHERE status = 'DELIVERED'",
                OLD.toString(), OLD.toString());
        update("UPDATE sa_event_inbox SET processed_at = ?", OLD.toString());
        SessionRetention.Result result = store.runRetention(DELIVERY_POLICY, retentionNow(), 1);
        assertThat(result.deliveredDeliveriesDeleted()).isEqualTo(1);
        assertThat(result.inboxRecordsDeleted()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM sa_event_deliveries")).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM sa_event_inbox")).isEqualTo(3);
    }

    @Test
    void eventClaimWaitsForTheDurableRetentionGate() throws Exception {
        append(terminalRun(session()));
        JdbcEventDeliveryStore first = new JdbcEventDeliveryStore(dataSource, mapper);
        JdbcEventDeliveryStore second = new JdbcEventDeliveryStore(dataSource, mapper);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement();
                 ResultSet ignored = statement.executeQuery(
                         "SELECT gate_id FROM sa_retention_gate WHERE gate_id = 'default' FOR UPDATE")) {
                Future<List<EventDelivery>> claim = executor.submit(() -> {
                    started.countDown();
                    return second.claim("worker", Duration.ofMinutes(1), 1);
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> claim.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                connection.commit();
                assertThat(claim.get(20, TimeUnit.SECONDS)).hasSize(1);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(first.claim("other-worker", Duration.ofMinutes(1), 1)).hasSize(1);
    }

    private static final SessionRetention.Policy ARCHIVE_POLICY_FOR_DELIVERY = new SessionRetention.Policy(
            Duration.ofNanos(1), Duration.ofDays(1), Duration.ofHours(1), Duration.ofHours(1),
            Duration.ofHours(2), Duration.ofHours(1), Duration.ofHours(1));

    private Session session() {
        return store.createSession(ACTOR, UUID.randomUUID().toString());
    }

    private Run terminalRun(Session session) {
        Run run = new Run(UUID.randomUUID().toString(), session.sessionId(), null, "supervisor", RunStatus.SUCCEEDED,
                TaskRequest.builder().sessionId(session.sessionId()).message("delivery").actor(ACTOR).build(),
                "sha256:config", 0, OLD, OLD, null);
        store.createRun(run);
        return run;
    }

    private String append(Run run) {
        return store.appendEvent(run.runId(), "audit.event", "trace", Map.of()).eventId();
    }

    private void update(String sql, String... parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) statement.setString(index + 1, parameters[index]);
            statement.executeUpdate();
        }
    }

    private String deliveryState(String eventId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "SELECT status FROM sa_event_deliveries WHERE event_id = ?")) {
            statement.setString(1, eventId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString("status") : null;
            }
        }
    }

    private int count(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
