package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcResourceWriteCoordinationTest extends ResourceWriteCoordinationContractTest {
    private static final Duration TTL = Duration.ofMinutes(2);
    private JdbcDataSource dataSource;
    private ObjectMapper mapper;

    private void setUpDatabase() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:resource-writes-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        mapper = new ObjectMapper().findAndRegisterModules();
    }

    @Override
    protected SessionStore newStore() {
        if (dataSource == null) {
            setUpDatabase();
        }
        return new JdbcSessionStore(dataSource, mapper);
    }

    @Override
    protected SessionStore secondStore() {
        if (dataSource == null) {
            setUpDatabase();
        }
        return new JdbcSessionStore(dataSource, mapper, false);
    }

    @Override
    protected void expire(ResourceWriteLock lock) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE sa_resource_write_locks SET expires_at = ?
                     WHERE tenant_id = ? AND resource_type = ? AND resource_id = ?
                       AND owner_id = ? AND fencing_token = ?
                     """)) {
            statement.setString(1, Instant.now().minusSeconds(1).toString());
            statement.setString(2, lock.tenantId());
            statement.setString(3, lock.resourceType());
            statement.setString(4, lock.resourceId());
            statement.setString(5, lock.ownerId());
            statement.setLong(6, lock.fencingToken());
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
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
    void persistsIsoExpiryAndUsesTheGateVersionAsTheFencingToken() throws Exception {
        ResourceWriteLock first = store.tryAcquireResourceWrite("tenant-a", "document", "resource-1",
                "owner-a", TTL).orElseThrow();
        assertThat(first.fencingToken()).isEqualTo(1);
        assertGateVersion("tenant-a", 1);
        assertStoredExpiry(first);

        assertThat(secondStore.tryAcquireResourceWrite("tenant-a", "document", "resource-1",
                "owner-b", TTL)).isEmpty();
        assertGateVersion("tenant-a", 1);

        ResourceWriteLock other = secondStore.tryAcquireResourceWrite("tenant-a", "document", "resource-2",
                "owner-b", TTL).orElseThrow();
        assertThat(other.fencingToken()).isEqualTo(2);
        assertGateVersion("tenant-a", 2);
        assertStoredExpiry(other);
    }

    @Test
    void concurrentFirstUseGateCreationRetriesWithoutDroppingWinners() throws Exception {
        int workers = 8;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Optional<ResourceWriteLock>>> futures = new ArrayList<>();
            for (int index = 0; index < workers; index++) {
                SessionStore instance = index % 2 == 0 ? store : secondStore;
                String resourceId = "resource-" + index;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return instance.tryAcquireResourceWrite("tenant-race", "document", resourceId,
                            "owner-" + resourceId, TTL);
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ResourceWriteLock> locks = new ArrayList<>();
            for (Future<Optional<ResourceWriteLock>> future : futures) {
                locks.add(future.get(20, TimeUnit.SECONDS).orElseThrow());
            }
            assertThat(locks).extracting(ResourceWriteLock::fencingToken)
                    .containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
            assertGateVersion("tenant-race", 8);
            locks.forEach(store::releaseResourceWrite);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void currentMigrationCreatesUsableCoordinationTables() throws Exception {
        JdbcDataSource migrationDataSource = new JdbcDataSource();
        migrationDataSource.setURL("jdbc:h2:mem:resource-write-migration-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        migrationDataSource.setUser("sa");
        try {
            for (String migration : List.of("V1__baseline.sql", "V2__event_delivery.sql",
                    "V3__storage_health.sql", "V4__resource_write_coordination.sql", "V5__session_retention.sql")) {
                try (Connection connection = migrationDataSource.getConnection();
                     Reader reader = new InputStreamReader(requireResource(migration), StandardCharsets.UTF_8)) {
                    RunScript.execute(connection, reader);
                }
            }
            assertThat(columnNames(migrationDataSource, "SA_RESOURCE_WRITE_GATES"))
                    .containsExactly("TENANT_ID", "VERSION");
            assertThat(columnNames(migrationDataSource, "SA_RESOURCE_WRITE_LOCKS"))
                    .containsExactly("TENANT_ID", "RESOURCE_TYPE", "RESOURCE_ID", "OWNER_ID",
                            "FENCING_TOKEN", "EXPIRES_AT");
            try (Connection connection = migrationDataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(
                         "INSERT INTO sa_resource_write_gates (tenant_id, version) VALUES (?, ?)")) {
                statement.setString(1, "tenant-migrated");
                statement.setLong(2, 41);
                statement.executeUpdate();
            }

            SessionStore migrated = new JdbcSessionStore(migrationDataSource, mapper, false);
            ResourceWriteLock lock = migrated.tryAcquireResourceWrite("tenant-migrated", "document",
                    "resource-1", "owner-a", TTL).orElseThrow();
            assertThat(lock.fencingToken()).isEqualTo(42);
            assertThat(migrated.releaseResourceWrite(lock)).isTrue();
        } finally {
            try (Connection connection = migrationDataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    private void assertGateVersion(String tenantId, long expected) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT version FROM sa_resource_write_gates WHERE tenant_id = ?")) {
            statement.setString(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong("version")).isEqualTo(expected);
            }
        }
    }

    private void assertStoredExpiry(ResourceWriteLock lock) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT expires_at FROM sa_resource_write_locks
                     WHERE tenant_id = ? AND resource_type = ? AND resource_id = ? AND owner_id = ?
                     """)) {
            statement.setString(1, lock.tenantId());
            statement.setString(2, lock.resourceType());
            statement.setString(3, lock.resourceId());
            statement.setString(4, lock.ownerId());
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("expires_at")).isEqualTo(lock.expiresAt().toString());
                assertThat(Instant.parse(rows.getString("expires_at"))).isEqualTo(lock.expiresAt());
            }
        }
    }

    private static List<String> columnNames(JdbcDataSource source, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Connection connection = source.getConnection();
             ResultSet rows = connection.getMetaData().getColumns(null, null, table, null)) {
            while (rows.next()) {
                columns.add(rows.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
            }
        }
        return columns;
    }

    private static java.io.InputStream requireResource(String resource) {
        java.io.InputStream stream = JdbcResourceWriteCoordinationTest.class.getClassLoader()
                .getResourceAsStream("db/migration/" + resource);
        assertThat(stream).as("classpath resource %s", resource).isNotNull();
        return stream;
    }
}
