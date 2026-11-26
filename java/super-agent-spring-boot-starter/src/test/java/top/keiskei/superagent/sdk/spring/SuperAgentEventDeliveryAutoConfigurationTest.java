package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.EventConsumer;
import top.keiskei.superagent.sdk.core.EventDelivery;
import top.keiskei.superagent.sdk.core.InMemorySessionStore;
import top.keiskei.superagent.sdk.core.JdbcEventDeliveryWorker;
import top.keiskei.superagent.sdk.core.JdbcSessionStore;
import top.keiskei.superagent.sdk.core.SessionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SuperAgentEventDeliveryAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SuperAgentAutoConfiguration.class))
            .withPropertyValues(
                    "super-agent.models.default.provider=mock",
                    "super-agent.models.default.source=none",
                    "super-agent.models.default.id=mock",
                    "super-agent.agents.supervisor.prompt.content=test");

    @Test
    void bindsDefaultEventDeliveryProperties() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            SuperAgentProperties.EventDeliveryConfig config = context.getBean(SuperAgentProperties.class)
                    .getEventDelivery();
            assertThat(config.isEnabled()).isTrue();
            assertThat(config.getPollInterval()).isEqualTo(Duration.ofSeconds(1));
            assertThat(config.getBatchSize()).isEqualTo(100);
            assertThat(config.getLeaseDuration()).isEqualTo(Duration.ofSeconds(30));
            assertThat(context).doesNotHaveBean(JdbcEventDeliveryWorker.class);
        });
    }

    @Test
    void createsWorkerForAllConsumersAndClosesItWithTheContext() throws Exception {
        JdbcDataSource dataSource = dataSource();
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        List<String> alphaEvents = new ArrayList<>();
        List<String> betaEvents = new ArrayList<>();
        AtomicReference<JdbcEventDeliveryWorker> worker = new AtomicReference<>();
        try {
            jdbcRunner(dataSource, mapper)
                    .withBean("alphaConsumer", EventConsumer.class, () -> consumer("alpha", delivery -> alphaEvents.add(delivery.eventId())))
                    .withBean("betaConsumer", EventConsumer.class, () -> consumer("beta", delivery -> betaEvents.add(delivery.eventId())))
                    .withPropertyValues(
                            "super-agent.event-delivery.poll-interval=1h",
                            "super-agent.event-delivery.batch-size=7",
                            "super-agent.event-delivery.lease-duration=45s")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).hasSingleBean(JdbcEventDeliveryWorker.class);
                        SuperAgentProperties.EventDeliveryConfig config = context.getBean(SuperAgentProperties.class)
                                .getEventDelivery();
                        assertThat(config.getPollInterval()).isEqualTo(Duration.ofHours(1));
                        assertThat(config.getBatchSize()).isEqualTo(7);
                        assertThat(config.getLeaseDuration()).isEqualTo(Duration.ofSeconds(45));
                        JdbcEventDeliveryWorker eventWorker = context.getBean(JdbcEventDeliveryWorker.class);
                        worker.set(eventWorker);
                        insertEvent(dataSource, mapper, "event-1");

                        assertThat(eventWorker.poll()).isEqualTo(2);

                        assertThat(alphaEvents).containsExactly("event-1");
                        assertThat(betaEvents).containsExactly("event-1");
                        assertThat(count(dataSource, "SELECT COUNT(*) FROM sa_event_deliveries WHERE status = 'DELIVERED'"))
                                .isEqualTo(2);
                        assertThat(count(dataSource, "SELECT COUNT(*) FROM sa_event_inbox")).isEqualTo(2);
                    });

            insertEvent(dataSource, mapper, "event-2");
            assertThat(worker.get().poll()).isZero();
            assertThat(alphaEvents).containsExactly("event-1");
            assertThat(betaEvents).containsExactly("event-1");
            assertThat(count(dataSource, "SELECT COUNT(*) FROM sa_event_deliveries WHERE event_id = 'event-2'"))
                    .isZero();
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void doesNotCreateWorkerWhenEventDeliveryIsDisabled() throws SQLException {
        JdbcDataSource dataSource = dataSource();
        ObjectMapper mapper = new ObjectMapper();
        try {
            jdbcRunner(dataSource, mapper)
                    .withBean("consumer", EventConsumer.class, () -> consumer("alpha", delivery -> { }))
                    .withPropertyValues("super-agent.event-delivery.enabled=false")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).doesNotHaveBean(JdbcEventDeliveryWorker.class);
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void doesNotCreateWorkerWithoutConsumers() throws SQLException {
        JdbcDataSource dataSource = dataSource();
        ObjectMapper mapper = new ObjectMapper();
        try {
            jdbcRunner(dataSource, mapper).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context).doesNotHaveBean(JdbcEventDeliveryWorker.class);
            });
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void doesNotCreateWorkerForNonJdbcSessionStore() throws SQLException {
        JdbcDataSource dataSource = dataSource();
        try {
            runner.withBean(DataSource.class, () -> dataSource)
                    .withBean(SessionStore.class, InMemorySessionStore::new)
                    .withBean("consumer", EventConsumer.class, () -> consumer("alpha", delivery -> { }))
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).doesNotHaveBean(JdbcEventDeliveryWorker.class);
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void doesNotCreateWorkerWithoutADataSourceBean() throws SQLException {
        JdbcDataSource dataSource = dataSource();
        ObjectMapper mapper = new ObjectMapper();
        createEventTables(dataSource);
        try {
            runner.withBean(JdbcSessionStore.class, () -> new JdbcSessionStore(dataSource, mapper, false))
                    .withBean("consumer", EventConsumer.class, () -> consumer("alpha", delivery -> { }))
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).doesNotHaveBean(JdbcEventDeliveryWorker.class);
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    private ApplicationContextRunner jdbcRunner(JdbcDataSource dataSource, ObjectMapper mapper) throws SQLException {
        createEventTables(dataSource);
        return runner.withBean(DataSource.class, () -> dataSource)
                .withBean(ObjectMapper.class, () -> mapper)
                .withBean(JdbcSessionStore.class, () -> new JdbcSessionStore(dataSource, mapper, false));
    }

    private static EventConsumer consumer(String name, Consumer<EventDelivery> handler) {
        return new EventConsumer() {
            @Override
            public String consumerName() { return name; }

            @Override
            public void accept(EventDelivery delivery) { handler.accept(delivery); }
        };
    }

    private static void createEventTables(JdbcDataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE sa_runs (
                        run_id VARCHAR(255) PRIMARY KEY,
                        session_id VARCHAR(255) NOT NULL,
                        parent_run_id VARCHAR(255),
                        agent_id VARCHAR(255) NOT NULL,
                        status VARCHAR(32) NOT NULL,
                        request_json CLOB NOT NULL,
                        config_fingerprint VARCHAR(255),
                        sequence BIGINT NOT NULL,
                        created_at VARCHAR(64) NOT NULL,
                        updated_at VARCHAR(64) NOT NULL,
                        error_json CLOB
                    )
                    """);
            statement.execute("""
                    CREATE TABLE sa_storage_health (
                        namespace VARCHAR(255) PRIMARY KEY,
                        status VARCHAR(16) NOT NULL,
                        updated_at VARCHAR(64) NOT NULL,
                        detail VARCHAR(1024),
                        CONSTRAINT ck_sa_storage_health_status CHECK (status IN ('OK', 'DEGRADED'))
                    )
                    """);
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
    }

    private static void insertEvent(JdbcDataSource dataSource, ObjectMapper mapper, String eventId) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO sa_event_outbox (event_id, topic, aggregate_id, payload_json, created_at)
                     VALUES (?, ?, ?, ?, ?)
                     """)) {
            statement.setString(1, eventId);
            statement.setString(2, "topic-" + eventId);
            statement.setString(3, "run-" + eventId);
            statement.setString(4, mapper.writeValueAsString(Map.of("value", 1)));
            statement.setString(5, "2026-11-25T10:00:00.123456789Z");
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static long count(JdbcDataSource dataSource, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getLong(1);
        }
    }

    private static JdbcDataSource dataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:event-worker-spring-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        return dataSource;
    }

    private static void shutdown(JdbcDataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @FunctionalInterface
    private interface Consumer<T> {
        void accept(T value);
    }
}
