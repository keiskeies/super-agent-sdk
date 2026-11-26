package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.JdbcSessionStore;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.TaskRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationUpgradeTest {
    private static final String LOCATIONS = "classpath:db/migration";
    private static final Instant CREATED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @Test
    void upgradesSeededV1SchemaToEveryCurrentMigration() throws Exception {
        JdbcDataSource dataSource = dataSource();
        try {
            Flyway baseline = Flyway.configure().dataSource(dataSource).locations(LOCATIONS).target("1").load();
            assertThat(baseline.migrate().migrationsExecuted).isEqualTo(1);
            seedV1(dataSource);

            Flyway current = Flyway.configure().dataSource(dataSource).locations(LOCATIONS).load();
            int pending = current.info().pending().length;
            assertThat(pending).isGreaterThan(1);
            assertThat(current.migrate().migrationsExecuted).isEqualTo(pending);
            assertThat(current.info().applied()).hasSize(pending + 1).allSatisfy(info -> {
                assertThat(info.getState()).isEqualTo(MigrationState.SUCCESS);
                assertThat(info.getChecksum()).isNotNull();
            });
            List<String> versions = Arrays.stream(current.info().applied())
                    .filter(info -> info.getVersion() != null)
                    .map(info -> info.getVersion().getVersion())
                    .toList();
            assertThat(versions).startsWith("1");
            for (int index = 0; index < versions.size(); index++) {
                assertThat(versions.get(index)).isEqualTo(Integer.toString(index + 1));
            }
            current.validate();
            assertThat(current.migrate().migrationsExecuted).isZero();

            try (Connection connection = dataSource.getConnection();
                 PreparedStatement event = connection.prepareStatement("""
                         SELECT session_id, agent_id, parent_run_id FROM sa_events WHERE run_id = 'upgrade-run'
                         """);
                 PreparedStatement health = connection.prepareStatement("""
                         SELECT status, updated_at FROM sa_storage_health WHERE namespace = 'super_agent'
                         """)) {
                try (ResultSet rows = event.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("session_id")).isEqualTo("upgrade-session");
                    assertThat(rows.getString("agent_id")).isEqualTo("supervisor");
                    assertThat(rows.getString("parent_run_id")).isNull();
                }
                try (ResultSet rows = health.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("status")).isEqualTo("OK");
                    assertThat(rows.getString("updated_at")).isNotBlank();
                }
            }

            JdbcSessionStore store = new JdbcSessionStore(dataSource, MAPPER, false);
            assertThat(store.getSession("upgrade-session")).isPresent();
            assertThat(store.getRun("upgrade-run")).isPresent();
            assertThat(store.eventsAfter("upgrade-run", 0)).singleElement().satisfies(row ->
                    assertThat(row.payload()).containsEntry("ok", true));
        } finally {
            shutdown(dataSource);
        }
    }

    private static void seedV1(JdbcDataSource dataSource) throws Exception {
        Actor actor = new Actor("tenant-upgrade", "user", Set.of("admin"), "service");
        TaskRequest request = TaskRequest.builder().entryAgent("supervisor").sessionId("upgrade-session")
                .message("before upgrade").actor(actor).build();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement session = connection.prepareStatement("""
                    INSERT INTO sa_sessions
                        (session_id, tenant_id, actor_json, created_at, metadata_json)
                    VALUES ('upgrade-session', ?, ?, ?, '{}')
                    """);
                 PreparedStatement run = connection.prepareStatement("""
                    INSERT INTO sa_runs
                        (run_id, session_id, parent_run_id, agent_id, status, request_json,
                         config_fingerprint, sequence, last_fencing_token, created_at, updated_at, error_json)
                    VALUES ('upgrade-run', 'upgrade-session', NULL, 'supervisor', 'RUNNING', ?,
                            'sha256:config', 0, 0, ?, ?, NULL)
                    """);
                 PreparedStatement event = connection.prepareStatement("""
                    INSERT INTO sa_events
                        (event_id, run_id, schema_version, sequence, event_type, event_timestamp,
                         trace_id, payload_json)
                    VALUES ('upgrade-event', 'upgrade-run', 2, 1, 'run.started', ?, 'upgrade-trace', ?)
                    """)) {
                session.setString(1, actor.tenantId());
                session.setString(2, MAPPER.writeValueAsString(actor));
                session.setString(3, CREATED_AT.toString());
                session.executeUpdate();
                run.setString(1, MAPPER.writeValueAsString(request));
                run.setString(2, CREATED_AT.toString());
                run.setString(3, CREATED_AT.toString());
                run.executeUpdate();
                event.setString(1, CREATED_AT.toString());
                event.setString(2, "{\"ok\":true}");
                event.executeUpdate();
            }
            connection.commit();
        }
    }

    private static JdbcDataSource dataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:flyway-upgrade-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        return dataSource;
    }

    private static void shutdown(JdbcDataSource dataSource) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        } catch (SQLException ignored) {
            // A failed migration may already have closed the in-memory database.
        }
    }
}
