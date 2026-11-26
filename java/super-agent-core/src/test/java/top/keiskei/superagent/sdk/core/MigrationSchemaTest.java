package top.keiskei.superagent.sdk.core;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MigrationSchemaTest {
    private static final Set<String> BASELINE_TABLES = Set.of(
            "SA_SESSIONS", "SA_SESSION_IDEMPOTENCY", "SA_RUNS", "SA_RUN_LEASES",
            "SA_RUN_IDEMPOTENCY", "SA_EVENTS", "SA_APPROVALS", "SA_TOOL_EXECUTIONS",
            "SA_TOOL_EXECUTIONS_V2", "SA_TOOL_IDEMPOTENCY", "SA_TOOL_OUTCOMES",
            "SA_RUN_CHECKPOINTS", "SA_BINARY_FILES", "SA_WEB_CREDENTIALS");
    private static final List<String> EVENT_ENVELOPE_COLUMNS = List.of(
            "SESSION_ID", "AGENT_ID", "PARENT_RUN_ID", "CHILD_RUN_ID",
            "PARENT_TOOL_CALL_ID", "PAYLOAD_HASH");
    private static final String CREATED_AT = "2026-11-25T10:00:00Z";

    private JdbcDataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:migration-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void baselineAndDeliveryMigrationsCreateTheCompleteSchema() throws Exception {
        migrate("V1__baseline.sql");
        assertThat(tableNames()).isEqualTo(BASELINE_TABLES);
        assertThat(columnNames("SA_EVENTS")).doesNotContainAnyElementsOf(EVENT_ENVELOPE_COLUMNS);
        assertDeliveryTablesAbsent();

        migrate("V2__event_delivery.sql");

        assertThat(tableNames()).containsAll(BASELINE_TABLES).hasSize(17);
        assertThat(columnNames("SA_EVENTS")).containsAll(EVENT_ENVELOPE_COLUMNS).hasSize(14);
        assertThat(columnNames("SA_APPROVALS")).contains(
                "REQUESTED_BY_JSON", "AGENT_ID", "RESOURCE_TYPE", "RESOURCE_ID",
                "DECIDED_BY_JSON", "DECISION_REASON");
        assertThat(columnNames("SA_RUN_CHECKPOINTS")).contains("SELECTED_SKILLS_JSON");
        assertThat(columnNames("SA_WEB_CREDENTIALS")).contains(
                "ENTRY_AGENT", "CONTEXT_JSON", "SESSION_ID");
        assertThat(columnNames("SA_EVENT_OUTBOX")).containsExactly(
                "EVENT_ID", "TOPIC", "AGGREGATE_ID", "PAYLOAD_JSON", "CREATED_AT");
        assertThat(columnNames("SA_EVENT_DELIVERIES")).containsExactly(
                "EVENT_ID", "CONSUMER", "STATUS", "ATTEMPTS", "LEASE_OWNER",
                "LEASE_EXPIRES_AT", "LAST_ERROR", "DELIVERED_AT", "CREATED_AT", "UPDATED_AT");
        assertThat(columnNames("SA_EVENT_INBOX")).containsExactly(
                "CONSUMER", "EVENT_ID", "PROCESSED_AT");
        assertThat(indexNames("SA_BINARY_FILES")).contains(
                "IDX_SA_BINARY_TENANT_SESSION", "IDX_SA_BINARY_RUN", "IDX_SA_BINARY_EXPIRY");
        assertThat(indexNames("SA_RUN_LEASES")).contains(
                "IDX_SA_RUN_LEASES_OWNER_ID", "IDX_SA_RUN_LEASES_EXPIRES_AT");
        assertThat(indexNames("SA_TOOL_OUTCOMES")).contains("IDX_SA_TOOL_OUTCOMES_PENDING");
        assertThat(indexNames("SA_EVENT_OUTBOX")).contains("IDX_SA_EVENT_OUTBOX_CREATED_AT");
        assertThat(indexNames("SA_EVENT_DELIVERIES")).contains(
                "IDX_SA_EVENT_DELIVERIES_STATUS_LEASE", "IDX_SA_EVENT_DELIVERIES_CONSUMER_STATUS");
        assertThat(indexNames("SA_EVENT_INBOX")).contains("IDX_SA_EVENT_INBOX_EVENT_ID");

        assertThat(checkConstraints()).containsExactlyInAnyOrder(
                "CK_SA_RUNS_SEQUENCE", "CK_SA_RUNS_FENCING_TOKEN",
                "CK_SA_RUN_LEASES_FENCING_TOKEN", "CK_SA_EVENTS_SEQUENCE",
                "CK_SA_TOOL_IDEMPOTENCY_STATUS", "CK_SA_TOOL_OUTCOMES_STATUS",
                "CK_SA_BINARY_KIND", "CK_SA_BINARY_SIZE", "CK_SA_BINARY_OWNER",
                "CK_SA_BINARY_EXPIRY", "CK_SA_EVENT_DELIVERIES_STATUS");

        try (Connection connection = dataSource.getConnection();
             ResultSet columns = connection.getMetaData().getColumns(
                     null, null, "SA_RUNS", "LAST_FENCING_TOKEN")) {
            assertThat(columns.next()).isTrue();
            assertThat(columns.getInt("DATA_TYPE")).isEqualTo(Types.BIGINT);
            assertThat(columns.getInt("NULLABLE")).isEqualTo(DatabaseMetaData.columnNoNulls);
            assertThat(columns.getString("COLUMN_DEF")).isEqualTo("0");
        }
        try (Connection connection = dataSource.getConnection();
             ResultSet columns = connection.getMetaData().getColumns(
                     null, null, "SA_EVENT_DELIVERIES", "ATTEMPTS")) {
            assertThat(columns.next()).isTrue();
            assertThat(columns.getInt("DATA_TYPE")).isEqualTo(Types.INTEGER);
            assertThat(columns.getInt("NULLABLE")).isEqualTo(DatabaseMetaData.columnNoNulls);
            assertThat(columns.getString("COLUMN_DEF")).isEqualTo("0");
        }

        migrate("V3__storage_health.sql");
        assertThat(tableNames()).hasSize(18).contains("SA_STORAGE_HEALTH");
        assertThat(columnNames("SA_STORAGE_HEALTH")).containsExactly(
                "NAMESPACE", "STATUS", "UPDATED_AT", "DETAIL");
        assertThat(checkConstraints()).contains("CK_SA_STORAGE_HEALTH_STATUS");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT status, detail FROM sa_storage_health WHERE namespace = 'super_agent'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("status")).isEqualTo("OK");
            assertThat(rows.getString("detail")).isNull();
        }
        assertSqlRejected("""
                UPDATE sa_storage_health SET status = 'INVALID' WHERE namespace = 'super_agent'
                """);
    }

    @Test
    void upgradesRepresentativeV1DataAndEnforcesDeliveryConstraints() throws Exception {
        migrate("V1__baseline.sql");
        execute("""
                INSERT INTO sa_sessions
                    (session_id, tenant_id, actor_json, created_at, metadata_json)
                VALUES ('session-1', 'tenant-1', '{}', '%s', '{}')
                """.formatted(CREATED_AT));
        execute("""
                INSERT INTO sa_runs
                    (run_id, session_id, parent_run_id, agent_id, status, request_json,
                     sequence, created_at, updated_at)
                VALUES ('parent-run', 'session-1', NULL, 'parent-agent', 'SUCCEEDED', '{}',
                        1, '%s', '%s')
                """.formatted(CREATED_AT, CREATED_AT));
        execute("""
                INSERT INTO sa_runs
                    (run_id, session_id, parent_run_id, agent_id, status, request_json,
                     sequence, created_at, updated_at)
                VALUES ('child-run', 'session-1', 'parent-run', 'child-agent', 'RUNNING', '{}',
                        2, '%s', '%s')
                """.formatted(CREATED_AT, CREATED_AT));
        execute("""
                INSERT INTO sa_events
                    (event_id, run_id, schema_version, sequence, event_type,
                     event_timestamp, payload_json)
                VALUES ('parent-event', 'parent-run', 1, 1, 'run.completed', '%s', '{}')
                """.formatted(CREATED_AT));
        execute("""
                INSERT INTO sa_events
                    (event_id, run_id, schema_version, sequence, event_type,
                     event_timestamp, payload_json)
                VALUES ('child-event', 'child-run', 1, 1, 'run.started', '%s', '{}')
                """.formatted(CREATED_AT));

        migrate("V2__event_delivery.sql");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT event_id, session_id, agent_id, parent_run_id, child_run_id,
                            parent_tool_call_id, payload_hash
                     FROM sa_events ORDER BY event_id
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("event_id")).isEqualTo("child-event");
            assertThat(rows.getString("session_id")).isEqualTo("session-1");
            assertThat(rows.getString("agent_id")).isEqualTo("child-agent");
            assertThat(rows.getString("parent_run_id")).isEqualTo("parent-run");
            assertThat(rows.getString("child_run_id")).isNull();
            assertThat(rows.getString("parent_tool_call_id")).isNull();
            assertThat(rows.getString("payload_hash")).isNull();
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("event_id")).isEqualTo("parent-event");
            assertThat(rows.getString("session_id")).isEqualTo("session-1");
            assertThat(rows.getString("agent_id")).isEqualTo("parent-agent");
            assertThat(rows.getString("parent_run_id")).isNull();
            assertThat(rows.next()).isFalse();
        }

        execute("""
                INSERT INTO sa_event_outbox
                    (event_id, topic, aggregate_id, payload_json, created_at)
                VALUES ('child-event', 'run.events', 'child-run', '{}', '%s')
                """.formatted(CREATED_AT));
        execute("""
                INSERT INTO sa_event_deliveries
                    (event_id, consumer, status, created_at, updated_at)
                VALUES ('child-event', 'consumer-1', 'PENDING', '%s', '%s')
                """.formatted(CREATED_AT, CREATED_AT));
        execute("""
                INSERT INTO sa_event_inbox (consumer, event_id, processed_at)
                VALUES ('consumer-1', 'child-event', '%s')
                """.formatted(CREATED_AT));

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT attempts FROM sa_event_deliveries
                     WHERE event_id = 'child-event' AND consumer = 'consumer-1'
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt("attempts")).isZero();
        }

        assertSqlRejected("""
                INSERT INTO sa_event_deliveries
                    (event_id, consumer, status, created_at, updated_at)
                VALUES ('child-event', 'consumer-1', 'DELIVERED', '%s', '%s')
                """.formatted(CREATED_AT, CREATED_AT));
        assertSqlRejected("""
                INSERT INTO sa_event_deliveries
                    (event_id, consumer, status, created_at, updated_at)
                VALUES ('child-event', 'consumer-2', 'INVALID', '%s', '%s')
                """.formatted(CREATED_AT, CREATED_AT));
        assertSqlRejected("""
                INSERT INTO sa_event_deliveries
                    (event_id, consumer, status, created_at, updated_at)
                VALUES ('missing-event', 'consumer-1', 'PENDING', '%s', '%s')
                """.formatted(CREATED_AT, CREATED_AT));
        assertSqlRejected("""
                INSERT INTO sa_event_inbox (consumer, event_id, processed_at)
                VALUES ('consumer-1', 'child-event', '%s')
                """.formatted(CREATED_AT));
        assertSqlRejected("""
                INSERT INTO sa_event_inbox (consumer, event_id, processed_at)
                VALUES ('consumer-2', 'missing-event', '%s')
                """.formatted(CREATED_AT));
        assertSqlRejected("""
                INSERT INTO sa_events
                    (event_id, run_id, schema_version, sequence, event_type,
                     event_timestamp, payload_json)
                VALUES ('duplicate-sequence', 'child-run', 1, 1, 'run.started', '%s', '{}')
                """.formatted(CREATED_AT));
    }

    @Test
    void retentionMigrationAddsArchivalAndDurableGateWithoutLosingV1Data() throws Exception {
        migrate("V1__baseline.sql");
        execute("""
                INSERT INTO sa_sessions (session_id, tenant_id, actor_json, created_at, metadata_json)
                VALUES ('session-retention', 'tenant-1', '{}', '%s', '{}')
                """.formatted(CREATED_AT));
        migrate("V2__event_delivery.sql");
        migrate("V3__storage_health.sql");
        migrate("V4__resource_write_coordination.sql");
        migrate("V5__session_retention.sql");

        assertThat(tableNames()).hasSize(21).contains("SA_RETENTION_GATE");
        assertThat(columnNames("SA_SESSIONS")).contains("ARCHIVED_AT");
        assertThat(columnNames("SA_RETENTION_GATE")).containsExactly("GATE_ID", "UPDATED_AT");
        assertThat(indexNames("SA_SESSIONS")).contains("IDX_SA_SESSIONS_ARCHIVED_AT");
        assertThat(indexNames("SA_EVENT_DELIVERIES")).contains(
                "IDX_SA_EVENT_DELIVERIES_DELIVERED_AT", "IDX_SA_EVENT_DELIVERIES_DEAD_UPDATED_AT");
        assertThat(indexNames("SA_EVENT_INBOX")).contains("IDX_SA_EVENT_INBOX_PROCESSED_AT");
        assertThat(checkConstraints()).contains("CK_SA_RETENTION_GATE_SINGLETON");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT archived_at FROM sa_sessions WHERE session_id = 'session-retention'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("archived_at")).isNull();
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT gate_id FROM sa_retention_gate")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("gate_id")).isEqualTo("default");
            assertThat(rows.next()).isFalse();
        }
        assertSqlRejected("INSERT INTO sa_retention_gate (gate_id, updated_at) VALUES ('other', 'now')");
    }

    private void migrate(String resource) throws Exception {
        String path = "db/migration/" + resource;
        try (Connection connection = dataSource.getConnection();
             Reader reader = new InputStreamReader(
                     requireResource(path), StandardCharsets.UTF_8)) {
            RunScript.execute(connection, reader);
        }
    }

    private java.io.InputStream requireResource(String path) {
        java.io.InputStream stream = getClass().getClassLoader().getResourceAsStream(path);
        assertThat(stream).as("classpath resource %s", path).isNotNull();
        return stream;
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void assertSqlRejected(String sql) {
        assertThatThrownBy(() -> execute(sql)).isInstanceOf(SQLException.class);
    }

    private Set<String> tableNames() throws SQLException {
        Set<String> names = new java.util.HashSet<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getTables(null, null, "SA_%", new String[] {"TABLE"})) {
            while (rows.next()) names.add(rows.getString("TABLE_NAME").toUpperCase(Locale.ROOT));
        }
        return names;
    }

    private List<String> columnNames(String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getColumns(null, null, table, null)) {
            while (rows.next()) names.add(rows.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
        }
        return names;
    }

    private Set<String> indexNames(String table) throws SQLException {
        Set<String> names = new java.util.HashSet<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getIndexInfo(null, null, table, false, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME");
                if (name != null) names.add(name.toUpperCase(Locale.ROOT));
            }
        }
        return names;
    }

    private Set<String> checkConstraints() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
                     WHERE CONSTRAINT_TYPE = 'CHECK'
                     """)) {
            return rowsToSet(rows, "CONSTRAINT_NAME");
        }
    }

    private void assertDeliveryTablesAbsent() throws SQLException {
        assertThat(tableNames()).doesNotContain(
                "SA_EVENT_OUTBOX", "SA_EVENT_DELIVERIES", "SA_EVENT_INBOX", "SA_STORAGE_HEALTH",
                "SA_RESOURCE_WRITE_GATES", "SA_RESOURCE_WRITE_LOCKS", "SA_RETENTION_GATE");
    }

    private static Set<String> rowsToSet(ResultSet rows, String column) throws SQLException {
        Set<String> values = new java.util.HashSet<>();
        while (rows.next()) values.add(rows.getString(column).toUpperCase(Locale.ROOT));
        return values;
    }
}
