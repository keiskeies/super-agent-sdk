package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.AgentEvent;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.JdbcSessionStore;
import top.keiskei.superagent.sdk.core.ResourceWriteLock;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RunLease;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.Session;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.TaskRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;
import org.flywaydb.core.api.output.ValidateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opt-in acceptance tests for a local, disposable PostgreSQL database. No Docker
 * daemon or container is required or started by these tests.
 */
@EnabledIfEnvironmentVariable(named = "POSTGRES_JDBC_URL", matches = "jdbc:postgresql:.*")
class PostgresMigrationTest {
    private static final String LOCATIONS = "classpath:db/migration";
    private static final Duration TTL = Duration.ofMinutes(2);
    private static final Instant CREATED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private static String jdbcUrl;
    private static String username;
    private static String password;

    @BeforeAll
    static void requireLocalDisposableDatabase() {
        jdbcUrl = System.getenv("POSTGRES_JDBC_URL");
        username = System.getenv("POSTGRES_USER");
        password = Objects.toString(System.getenv("POSTGRES_PASSWORD"), "");
        assumeTrue(username != null && !username.isBlank(),
                "Set POSTGRES_USER for the disposable PostgreSQL database");
        assumeTrue(isLocalCredentialFreeUrl(jdbcUrl),
                "POSTGRES_JDBC_URL must name a local disposable database without embedded credentials");
        assumeTrue(postgresDriverAvailable(), "Run with -Ppostgres to add the PostgreSQL JDBC driver");
    }

    @Test
    void appliesEveryMigrationValidatesSchemaAndKeepsHistoryStable() throws Exception {
        TestDatabase database = migratedDatabase();
        Flyway flyway = database.flyway();
        ValidateResult validation = flyway.validateWithResult();
        assertThat(validation.validationSuccessful).isTrue();
        List<Integer> checksums = historyChecksums(database.dataSource());
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(historyChecksums(database.dataSource())).containsExactlyElementsOf(checksums);

        List<String> tables = tables(database.dataSource(), database.schema());
        assertThat(tables).contains("sa_sessions", "sa_runs", "sa_events", "sa_run_leases",
                "sa_storage_health", "sa_resource_write_gates", "sa_resource_write_locks");
        assertColumnType(database.dataSource(), database.schema(), "sa_sessions", "actor_json", "text");
        assertColumnType(database.dataSource(), database.schema(), "sa_binary_files", "content", "bytea");
        assertColumnType(database.dataSource(), database.schema(), "sa_storage_health", "updated_at",
                "character varying");

        try (Connection connection = database.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT status, updated_at, CAST(updated_at AS timestamptz)
                     FROM sa_storage_health WHERE namespace = 'super_agent'
                     """)) {
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("status")).isEqualTo("OK");
                assertThat(rows.getString("updated_at")).isNotBlank().hasSizeLessThanOrEqualTo(64);
                assertThat(rows.getTimestamp(3)).isNotNull();
            }
        }
    }

    @Test
    void v3TimestampAssignmentToVarcharIsValid() throws Exception {
        TestDatabase database = newDatabase();
        String migration;
        try (InputStream stream = PostgresMigrationTest.class.getResourceAsStream(
                "/db/migration/V3__storage_health.sql")) {
            assertThat(stream).isNotNull();
            migration = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = database.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + database.schema());
            for (String command : migration.split(";")) {
                if (!command.isBlank()) statement.execute(command);
            }
        }
        try (Connection connection = database.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT status, updated_at, CAST(updated_at AS timestamptz)
                     FROM sa_storage_health WHERE namespace = 'super_agent'
                     """)) {
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("status")).isEqualTo("OK");
                assertThat(rows.getString("updated_at")).isNotBlank().hasSizeLessThanOrEqualTo(64);
                assertThat(rows.getTimestamp(3)).isNotNull();
            }
        }
    }

    @Test
    void supportsBasicJdbcStoreOperationsAfterFlywayMigration() throws Exception {
        TestDatabase database = migratedDatabase();
        JdbcSessionStore store = new JdbcSessionStore(database.dataSource(), MAPPER, false);
        Actor actor = actor();
        Session session = store.createSession(actor, null);
        assertThat(store.getSession(session.sessionId())).contains(session);
        assertThat(store.listSessions(actor)).containsExactly(session);

        Run run = run(session.sessionId(), actor, RunStatus.QUEUED);
        assertThat(store.createRun(run)).isEqualTo(run);
        assertThat(store.getRun(run.runId())).contains(run);
        assertThat(store.listRuns(session.sessionId())).containsExactly(run);
        AgentEvent event = store.appendEvent(run.runId(), "run.started", "trace", Map.of("ok", true));
        assertThat(store.eventsAfter(run.runId(), 0)).containsExactly(event);
        assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isEqualTo(1);
        assertThat(store.isHealthy()).isTrue();
    }

    @Test
    void enforcesPostgresRowLocksAndFencedOwnership() throws Exception {
        TestDatabase database = migratedDatabase();
        JdbcSessionStore store = new JdbcSessionStore(database.dataSource(), MAPPER, false);
        JdbcSessionStore competitor = new JdbcSessionStore(database.dataSource(), MAPPER, false);
        Actor actor = actor();
        Session session = store.createSession(actor, null);
        Run run = run(session.sessionId(), actor, RunStatus.RUNNING);
        store.createRun(run);

        RunLease lease = store.acquireRunLease(run.runId(), "owner-a", TTL).orElseThrow();
        assertThat(competitor.acquireRunLease(run.runId(), "owner-b", TTL)).isEmpty();
        assertThat(store.appendEvent(run.runId(), "run.started", "trace-a", Map.of(), lease).sequence())
                .isEqualTo(1);
        RunLease renewed = store.renewRunLease(lease, TTL).orElseThrow();
        assertThat(renewed.fencingToken()).isGreaterThan(lease.fencingToken());
        SuperAgentException staleLease = catchThrowableOfType(
                () -> competitor.appendEvent(run.runId(), "stale.event", null, Map.of(), lease),
                SuperAgentException.class);
        assertThat(staleLease).isNotNull();
        assertThat(staleLease.getCode()).isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        assertThat(competitor.appendEvent(run.runId(), "renewed.event", null, Map.of(), renewed).sequence())
                .isEqualTo(2);
        store.releaseRunLease(renewed);
        RunLease replacement = competitor.acquireRunLease(run.runId(), "owner-b", TTL).orElseThrow();
        assertThat(replacement.fencingToken()).isGreaterThan(renewed.fencingToken());

        ResourceWriteLock resource = store.tryAcquireResourceWrite(actor.tenantId(), "document", "resource-1",
                "owner-a", TTL).orElseThrow();
        assertThat(competitor.tryAcquireResourceWrite(actor.tenantId(), "document", "resource-1",
                "owner-b", TTL)).isEmpty();
        ResourceWriteLock otherResource = competitor.tryAcquireResourceWrite(actor.tenantId(), "document",
                "resource-2", "owner-b", TTL).orElseThrow();
        assertThat(otherResource.fencingToken()).isGreaterThan(resource.fencingToken());
        assertThat(store.renewResourceWrite(resource, TTL)).isTrue();

        try (Connection first = database.dataSource().getConnection();
             Connection second = database.dataSource().getConnection()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            long gateVersion = selectGateForUpdate(first, actor.tenantId(), false);
            SQLException lockFailure = catchThrowableOfType(
                    () -> selectGateForUpdate(second, actor.tenantId(), true), SQLException.class);
            assertThat((Throwable) lockFailure).isNotNull();
            assertThat(lockFailure.getSQLState()).isEqualTo("55P03");
            second.rollback();
            first.commit();
            assertThat(selectGateForUpdate(second, actor.tenantId(), true)).isEqualTo(gateVersion);
            second.commit();
        }

        assertThat(competitor.releaseResourceWrite(otherResource)).isTrue();
        assertThat(store.releaseResourceWrite(resource)).isTrue();
    }

    @Test
    void upgradesSeededV1SchemaToCurrentWithoutLosingData() throws Exception {
        TestDatabase database = newDatabase();
        Flyway baseline = configureBuilder(database.dataSource(), database.schema()).target("1").load();
        assertThat(baseline.migrate().migrationsExecuted).isEqualTo(1);
        seedV1(database.dataSource());

        String sessionId = "upgrade-session";
        String runId = "upgrade-run";
        Flyway current = configure(database.dataSource(), database.schema());
        int pending = current.info().pending().length;
        assertThat(pending).isGreaterThan(1);
        MigrateResult result = current.migrate();
        assertThat(result.migrationsExecuted).isEqualTo(pending);
        assertSuccessfulHistory(current);
        assertThat(current.validateWithResult().validationSuccessful).isTrue();

        try (Connection connection = database.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT session_id, agent_id, parent_run_id FROM sa_events WHERE run_id = ?
                     """);
             PreparedStatement health = connection.prepareStatement("""
                     SELECT status, CAST(updated_at AS timestamptz) FROM sa_storage_health
                     WHERE namespace = 'super_agent'
                     """)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("session_id")).isEqualTo(sessionId);
                assertThat(rows.getString("agent_id")).isEqualTo("supervisor");
                assertThat(rows.getString("parent_run_id")).isNull();
            }
            try (ResultSet rows = health.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("status")).isEqualTo("OK");
                assertThat(rows.getTimestamp(2)).isNotNull();
            }
        }

        JdbcSessionStore store = new JdbcSessionStore(database.dataSource(), MAPPER, false);
        assertThat(store.getSession(sessionId)).isPresent();
        assertThat(store.getRun(runId)).isPresent();
        assertThat(store.eventsAfter(runId, 0)).singleElement().satisfies(event ->
                assertThat(event.payload()).containsEntry("ok", true));
    }

    private static TestDatabase migratedDatabase() {
        TestDatabase database = newDatabase();
        Flyway flyway = database.flyway();
        int discovered = flyway.info().all().length;
        assertThat(discovered).isGreaterThan(0);
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(discovered);
        assertSuccessfulHistory(flyway);
        return database;
    }

    private static TestDatabase newDatabase() {
        String schema = "sa_pg_test_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = dataSource(schema);
        return new TestDatabase(dataSource, configure(dataSource, schema), schema);
    }

    private static FluentConfiguration configureBuilder(DataSource dataSource, String schema) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(LOCATIONS)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .validateMigrationNaming(true)
                .cleanDisabled(true);
    }

    private static Flyway configure(DataSource dataSource, String schema) {
        return configureBuilder(dataSource, schema).load();
    }

    private static DriverManagerDataSource dataSource(String schema) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?")
                + "currentSchema=" + schema);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        return dataSource;
    }

    private static void assertSuccessfulHistory(Flyway flyway) {
        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied).isNotEmpty();
        assertThat(applied).allSatisfy(info -> {
            assertThat(info.getState()).isEqualTo(MigrationState.SUCCESS);
            assertThat(info.getChecksum()).isNotNull();
        });
        List<String> versions = Arrays.stream(applied)
                .filter(info -> info.getVersion() != null)
                .map(info -> info.getVersion().getVersion())
                .toList();
        assertThat(versions).startsWith("1");
        for (int index = 0; index < versions.size(); index++) {
            assertThat(versions.get(index)).as("migration %s", index).isEqualTo(Integer.toString(index + 1));
        }
    }

    private static void seedV1(DataSource dataSource) throws Exception {
        Actor actor = actor();
        String sessionId = "upgrade-session";
        String runId = "upgrade-run";
        TaskRequest request = TaskRequest.builder().entryAgent("supervisor").sessionId(sessionId)
                .message("before upgrade").actor(actor).build();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement session = connection.prepareStatement("""
                    INSERT INTO sa_sessions
                        (session_id, tenant_id, actor_json, created_at, metadata_json)
                    VALUES (?, ?, ?, ?, ?)
                    """);
                 PreparedStatement run = connection.prepareStatement("""
                    INSERT INTO sa_runs
                        (run_id, session_id, parent_run_id, agent_id, status, request_json,
                         config_fingerprint, sequence, last_fencing_token, created_at, updated_at, error_json)
                    VALUES (?, ?, NULL, 'supervisor', 'RUNNING', ?, 'sha256:config', 0, 0, ?, ?, NULL)
                    """);
                 PreparedStatement event = connection.prepareStatement("""
                    INSERT INTO sa_events
                        (event_id, run_id, schema_version, sequence, event_type, event_timestamp,
                         trace_id, payload_json)
                    VALUES (?, ?, 2, 1, 'run.started', ?, 'upgrade-trace', ?)
                    """)) {
                session.setString(1, sessionId);
                session.setString(2, actor.tenantId());
                session.setString(3, MAPPER.writeValueAsString(actor));
                session.setString(4, CREATED_AT.toString());
                session.setString(5, "{}");
                session.executeUpdate();
                run.setString(1, runId);
                run.setString(2, sessionId);
                run.setString(3, MAPPER.writeValueAsString(request));
                run.setString(4, CREATED_AT.toString());
                run.setString(5, CREATED_AT.toString());
                run.executeUpdate();
                event.setString(1, "upgrade-event");
                event.setString(2, runId);
                event.setString(3, CREATED_AT.toString());
                event.setString(4, "{\"ok\":true}");
                event.executeUpdate();
            }
            connection.commit();
        }
    }

    private static List<String> tables(DataSource dataSource, String schema) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT table_name FROM information_schema.tables
                     WHERE table_schema = ? AND table_type = 'BASE TABLE'
                     """)) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) tables.add(rows.getString(1).toLowerCase(Locale.ROOT));
            }
        }
        return tables;
    }

    private static void assertColumnType(DataSource dataSource, String schema, String table, String column,
                                         String expectedType) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT data_type FROM information_schema.columns
                     WHERE table_schema = ? AND table_name = ? AND column_name = ?
                     """)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            statement.setString(3, column);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).as("%s.%s", table, column).isTrue();
                assertThat(rows.getString(1)).isEqualTo(expectedType);
            }
        }
    }

    private static List<Integer> historyChecksums(DataSource dataSource) throws SQLException {
        List<Integer> checksums = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT "checksum" FROM "flyway_schema_history"
                     WHERE "success" = TRUE AND "version" IS NOT NULL
                     ORDER BY "installed_rank"
                     """)) {
            while (rows.next()) checksums.add(rows.getInt(1));
        }
        return checksums;
    }

    private static long selectGateForUpdate(Connection connection, String tenantId, boolean nowait)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT version FROM sa_resource_write_gates WHERE tenant_id = ? FOR UPDATE"
                        + (nowait ? " NOWAIT" : ""))) {
            statement.setString(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : -1;
            }
        }
    }

    private static Actor actor() {
        return new Actor("tenant-" + UUID.randomUUID().toString().replace("-", ""), "user",
                Set.of("admin"), "service");
    }

    private static Run run(String sessionId, Actor actor, RunStatus status) {
        TaskRequest request = TaskRequest.builder().entryAgent("supervisor").sessionId(sessionId)
                .message("postgreSQL acceptance").actor(actor).build();
        return new Run(UUID.randomUUID().toString(), sessionId, null, "supervisor", status, request,
                "sha256:config", 0, CREATED_AT, CREATED_AT, null);
    }

    private static boolean postgresDriverAvailable() {
        try {
            Class.forName("org.postgresql.Driver");
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    private static boolean isLocalCredentialFreeUrl(String value) {
        if (value == null || !value.startsWith("jdbc:postgresql://")) return false;
        try {
            URI uri = URI.create(value.substring("jdbc:".length()));
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) return false;
            host = host.replace("[", "").replace("]", "");
            if (!Set.of("localhost", "127.0.0.1", "::1").contains(host)) return false;
            if (uri.getRawPath() == null || uri.getRawPath().isBlank() || "/".equals(uri.getRawPath())) {
                return false;
            }
            String query = uri.getRawQuery();
            if (query != null) {
                for (String parameter : query.split("&")) {
                    String name = parameter.split("=", 2)[0].toLowerCase(Locale.ROOT);
                    name = URLDecoder.decode(name, StandardCharsets.UTF_8);
                    if (Set.of("user", "username", "password", "passfile", "currentschema").contains(name)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private record TestDatabase(DriverManagerDataSource dataSource, Flyway flyway, String schema) {
        // Unique schemas are deliberately left in the disposable database; tests never drop schemas.
    }
}
