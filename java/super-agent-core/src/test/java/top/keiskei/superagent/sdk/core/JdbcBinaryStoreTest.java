package top.keiskei.superagent.sdk.core;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JdbcBinaryStoreTest {
    private static final Instant START = Instant.parse("2026-11-24T10:00:00.123456789Z");
    private static final byte[] TEXT = "persisted content".getBytes(StandardCharsets.UTF_8);

    private JdbcDataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:jdbc-binary-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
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
    void persistsAcrossInstancesAndCreatesOneBlobTableWithRequiredIndexes() throws Exception {
        Clock clock = Clock.fixed(START, ZoneOffset.UTC);
        JdbcBinaryStore first = new JdbcBinaryStore(dataSource, true,
                1024, 2048, Duration.ofHours(1), Duration.ofHours(2), clock);
        AttachmentRef attachment = first.saveAttachment("tenant-a", "session-a", "a.txt", "text/plain", TEXT);
        ArtifactRef artifact = first.saveArtifact("tenant-a", "session-a", "run-a", "a.json", "application/json",
                "{\"saved\":true}".getBytes(StandardCharsets.UTF_8));

        JdbcBinaryStore reopened = new JdbcBinaryStore(dataSource, false,
                1024, 2048, Duration.ofHours(1), Duration.ofHours(2), clock);
        assertThat(reopened.attachment(attachment.id())).contains(attachment);
        assertThat(reopened.attachmentContent(attachment.id())).containsExactly(TEXT);
        assertThat(reopened.artifact(artifact.id())).contains(artifact);
        assertThat(reopened.artifacts("run-a")).containsExactly(artifact);

        JdbcBinaryStore initializedAgain = new JdbcBinaryStore(dataSource, true,
                1024, 2048, Duration.ofHours(1), Duration.ofHours(2), clock);
        assertThat(initializedAgain.attachmentContent(attachment.id())).containsExactly(TEXT);

        Set<String> tables = new HashSet<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getTables(null, null, "SA_%", new String[] {"TABLE"})) {
            while (rows.next()) {
                tables.add(rows.getString("TABLE_NAME"));
            }
        }
        assertThat(tables).containsExactly("SA_BINARY_FILES");

        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getColumns(null, null, "SA_BINARY_FILES", "CONTENT")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt("DATA_TYPE")).isEqualTo(Types.BLOB);
        }

        Set<String> indexes = new HashSet<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getIndexInfo(null, null, "SA_BINARY_FILES", false, false)) {
            while (rows.next()) {
                indexes.add(rows.getString("INDEX_NAME"));
            }
        }
        assertThat(indexes).contains("IDX_SA_BINARY_TENANT_SESSION", "IDX_SA_BINARY_RUN", "IDX_SA_BINARY_EXPIRY");

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT created_at, expires_at, run_id, kind FROM sa_binary_files WHERE id = ?")) {
            statement.setString(1, attachment.id());
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("created_at")).isEqualTo("2026-11-24T10:00:00.123456789Z");
                assertThat(rows.getString("expires_at")).isEqualTo("2026-11-24T11:00:00.123456789Z");
                assertThat(rows.getString("run_id")).isNull();
                assertThat(rows.getString("kind")).isEqualTo("ATTACHMENT");
            }
        }
    }

    @Test
    void deleteExpiredPhysicallyRemovesBlobRows() throws Exception {
        MutableClock clock = new MutableClock(START);
        JdbcBinaryStore store = new JdbcBinaryStore(dataSource, true,
                1024, 2048, Duration.ofSeconds(1), Duration.ofSeconds(2), clock);
        AttachmentRef attachment = store.saveAttachment("tenant-a", "session-a", "a.txt", "text/plain", TEXT);
        ArtifactRef artifact = store.saveArtifact("tenant-a", "session-a", "run-a", "a.txt", "text/plain", TEXT);
        assertThat(rowCount()).isEqualTo(2);

        clock.advance(Duration.ofSeconds(1));
        assertThat(store.attachment(attachment.id())).isEmpty();
        assertMissing(() -> store.attachmentContent(attachment.id()));
        assertThat(rowCount()).isEqualTo(2);

        store.deleteExpired();
        assertThat(rowCount()).isEqualTo(1);
        assertThat(store.artifact(artifact.id())).contains(artifact);

        clock.advance(Duration.ofSeconds(1));
        store.deleteExpired();
        assertThat(rowCount()).isZero();
        assertMissing(() -> store.artifactContent(artifact.id()));
    }

    @Test
    void schemaInitializationCanBeDisabledAndBackendFailuresAreClassified() {
        JdbcBinaryStore uninitialized = new JdbcBinaryStore(dataSource, false);
        SuperAgentException error = catchThrowableOfType(
                () -> uninitialized.saveAttachment("tenant-a", "session-a", "a.txt", "text/plain", TEXT),
                SuperAgentException.class);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.SESSION_STORE_UNAVAILABLE);
        assertThat(error.getCause()).isInstanceOf(SQLException.class);

        JdbcBinaryStore initialized = new JdbcBinaryStore(dataSource);
        assertThat(initialized.attachments("tenant-a", "session-a")).isEmpty();
    }

    @Test
    void usesDefaultTtlsWithConvenientConstructor() {
        JdbcBinaryStore store = new JdbcBinaryStore(dataSource);
        AttachmentRef attachment = store.saveAttachment("tenant-a", "session-a", "a.txt", "text/plain", TEXT);
        ArtifactRef artifact = store.saveArtifact("tenant-a", "session-a", "run-a", "a.txt", "text/plain", TEXT);
        assertThat(Duration.between(attachment.createdAt(), attachment.expiresAt())).isEqualTo(Duration.ofHours(24));
        assertThat(Duration.between(artifact.createdAt(), artifact.expiresAt())).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void detectsStoredContentCorruptionInsteadOfReturningTamperedBytes() throws Exception {
        JdbcBinaryStore store = new JdbcBinaryStore(dataSource);
        AttachmentRef attachment = store.saveAttachment("tenant-a", "session-a", "a.txt", "text/plain", TEXT);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE sa_binary_files SET content = ? WHERE id = ?")) {
            statement.setBytes(1, "tampered".getBytes(StandardCharsets.UTF_8));
            statement.setString(2, attachment.id());
            statement.executeUpdate();
        }

        SuperAgentException error = catchThrowableOfType(
                () -> store.attachmentContent(attachment.id()), SuperAgentException.class);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.SESSION_STORE_UNAVAILABLE);
        assertThat(store.attachment(attachment.id())).contains(attachment);
    }

    private int rowCount() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM sa_binary_files")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static void assertMissing(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        SuperAgentException error = catchThrowableOfType(callable::call, SuperAgentException.class);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND);
    }

    private static final class MutableClock extends Clock {
        private volatile Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
