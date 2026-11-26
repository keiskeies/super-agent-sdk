package top.keiskei.superagent.sdk.core;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC-backed {@link BinaryStore} using one append-only {@code sa_binary_files}
 * table. Rows are inserted or physically deleted when expired; the SDK never
 * updates persisted binary metadata or content.
 */
public class JdbcBinaryStore implements BinaryStore {
    private static final String KIND_ATTACHMENT = "ATTACHMENT";
    private static final String KIND_ARTIFACT = "ARTIFACT";

    private static final List<String> DDL = List.of(
            """
            CREATE TABLE IF NOT EXISTS sa_binary_files (
                id VARCHAR(64) PRIMARY KEY,
                kind VARCHAR(16) NOT NULL,
                tenant_id VARCHAR(255) NOT NULL,
                session_id VARCHAR(255) NOT NULL,
                run_id VARCHAR(255),
                name VARCHAR(255) NOT NULL,
                mime_type VARCHAR(255) NOT NULL,
                size BIGINT NOT NULL,
                sha256 CHAR(64) NOT NULL,
                content BLOB NOT NULL,
                created_at VARCHAR(64) NOT NULL,
                expires_at VARCHAR(64) NOT NULL,
                CONSTRAINT ck_sa_binary_kind CHECK (kind IN ('ATTACHMENT', 'ARTIFACT')),
                CONSTRAINT ck_sa_binary_size CHECK (size > 0),
                CONSTRAINT ck_sa_binary_owner CHECK (
                    (kind = 'ATTACHMENT' AND run_id IS NULL)
                    OR (kind = 'ARTIFACT' AND run_id IS NOT NULL)
                ),
                CONSTRAINT ck_sa_binary_expiry CHECK (expires_at > created_at)
            )
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_sa_binary_tenant_session
                ON sa_binary_files (tenant_id, session_id, kind, expires_at)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_sa_binary_run
                ON sa_binary_files (run_id, kind, expires_at)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_sa_binary_expiry
                ON sa_binary_files (expires_at, kind)
            """
    );

    private static final String METADATA_COLUMNS = """
            id, kind, tenant_id, session_id, run_id, name, mime_type, size, sha256, created_at, expires_at
            """;
    private static final String SELECT_ATTACHMENT = "SELECT " + METADATA_COLUMNS
            + " FROM sa_binary_files WHERE id = ? AND kind = '" + KIND_ATTACHMENT + "' AND expires_at > ?";
    private static final String SELECT_ARTIFACT = "SELECT " + METADATA_COLUMNS
            + " FROM sa_binary_files WHERE id = ? AND kind = '" + KIND_ARTIFACT + "' AND expires_at > ?";
    private static final String SELECT_ATTACHMENT_CONTENT = "SELECT " + METADATA_COLUMNS + ", content"
            + " FROM sa_binary_files WHERE id = ? AND kind = '" + KIND_ATTACHMENT + "' AND expires_at > ?";
    private static final String SELECT_ARTIFACT_CONTENT = "SELECT " + METADATA_COLUMNS + ", content"
            + " FROM sa_binary_files WHERE id = ? AND kind = '" + KIND_ARTIFACT + "' AND expires_at > ?";
    private static final String LIST_ATTACHMENTS = "SELECT " + METADATA_COLUMNS + """
            FROM sa_binary_files
            WHERE tenant_id = ? AND session_id = ? AND kind = 'ATTACHMENT' AND expires_at > ?
            ORDER BY created_at, id
            """;
    private static final String LIST_ARTIFACTS = "SELECT " + METADATA_COLUMNS + """
            FROM sa_binary_files
            WHERE run_id = ? AND kind = 'ARTIFACT' AND expires_at > ?
            ORDER BY created_at, id
            """;
    private static final String INSERT_ATTACHMENT = """
            INSERT INTO sa_binary_files
                (id, kind, tenant_id, session_id, run_id, name, mime_type, size, sha256, content, created_at, expires_at)
            VALUES (?, 'ATTACHMENT', ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String INSERT_ARTIFACT = """
            INSERT INTO sa_binary_files
                (id, kind, tenant_id, session_id, run_id, name, mime_type, size, sha256, content, created_at, expires_at)
            VALUES (?, 'ARTIFACT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String DELETE_EXPIRED = "DELETE FROM sa_binary_files WHERE expires_at <= ?";

    private final DataSource dataSource;
    private final BinaryContentValidator validator;
    private final long maxAttachmentSize;
    private final long maxArtifactSize;
    private final Duration attachmentTtl;
    private final Duration artifactTtl;
    private final Clock clock;

    public JdbcBinaryStore(DataSource dataSource) {
        this(dataSource, true);
    }

    public JdbcBinaryStore(DataSource dataSource, boolean initializeSchema) {
        this(dataSource, initializeSchema,
                BinaryStoreSupport.DEFAULT_MAX_ATTACHMENT_SIZE,
                BinaryStoreSupport.DEFAULT_MAX_ARTIFACT_SIZE,
                BinaryStoreSupport.DEFAULT_ATTACHMENT_TTL,
                BinaryStoreSupport.DEFAULT_ARTIFACT_TTL);
    }

    public JdbcBinaryStore(DataSource dataSource, long maxAttachmentSize, long maxArtifactSize,
                           Duration attachmentTtl, Duration artifactTtl) {
        this(dataSource, true, maxAttachmentSize, maxArtifactSize, attachmentTtl, artifactTtl);
    }

    public JdbcBinaryStore(DataSource dataSource, boolean initializeSchema,
                           long maxAttachmentSize, long maxArtifactSize,
                           Duration attachmentTtl, Duration artifactTtl) {
        this(dataSource, initializeSchema, maxAttachmentSize, maxArtifactSize, attachmentTtl, artifactTtl,
                BinaryStoreSupport.DEFAULT_SCANNER, Clock.systemUTC());
    }

    public JdbcBinaryStore(DataSource dataSource, boolean initializeSchema,
                           long maxAttachmentSize, long maxArtifactSize,
                           Duration attachmentTtl, Duration artifactTtl, Clock clock) {
        this(dataSource, initializeSchema, maxAttachmentSize, maxArtifactSize, attachmentTtl, artifactTtl,
                BinaryStoreSupport.DEFAULT_SCANNER, clock);
    }

    public JdbcBinaryStore(DataSource dataSource, boolean initializeSchema,
                           long maxAttachmentSize, long maxArtifactSize,
                           Duration attachmentTtl, Duration artifactTtl,
                           ContentScanner contentScanner, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.maxAttachmentSize = BinaryStoreSupport.maxSize(maxAttachmentSize, "maxAttachmentSize");
        this.maxArtifactSize = BinaryStoreSupport.maxSize(maxArtifactSize, "maxArtifactSize");
        this.attachmentTtl = BinaryStoreSupport.ttl(attachmentTtl, "attachmentTtl");
        this.artifactTtl = BinaryStoreSupport.ttl(artifactTtl, "artifactTtl");
        this.validator = new BinaryContentValidator(contentScanner);
        this.clock = BinaryStoreSupport.clock(clock);
        if (initializeSchema) {
            initializeSchema();
        }
    }

    @Override
    public AttachmentRef saveAttachment(String tenantId, String sessionId, String name,
                                        String mimeType, byte[] content) {
        String tenant = BinaryStoreSupport.identifier(tenantId, "tenantId");
        String session = BinaryStoreSupport.identifier(sessionId, "sessionId");
        BinaryContentValidator.ValidatedContent validated =
                validator.validate(name, mimeType, content, maxAttachmentSize);
        Instant createdAt = BinaryStoreSupport.now(clock);
        AttachmentRef reference = new AttachmentRef(UUID.randomUUID().toString(), tenant, session,
                validated.name(), validated.mimeType(), validated.size(), validated.sha256(), createdAt,
                BinaryStoreSupport.expiresAt(createdAt, attachmentTtl));

        inTransaction("save attachment", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_ATTACHMENT)) {
                statement.setString(1, reference.id());
                statement.setString(2, reference.tenantId());
                statement.setString(3, reference.sessionId());
                statement.setString(4, reference.name());
                statement.setString(5, reference.mimeType());
                statement.setLong(6, reference.size());
                statement.setString(7, reference.sha256());
                statement.setBytes(8, validated.content());
                statement.setString(9, BinaryStoreSupport.utc(reference.createdAt()));
                statement.setString(10, BinaryStoreSupport.utc(reference.expiresAt()));
                statement.executeUpdate();
            }
            return reference;
        });
        return reference;
    }

    @Override
    public Optional<AttachmentRef> attachment(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        return inTransaction("read attachment metadata", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_ATTACHMENT)) {
                statement.setString(1, key);
                statement.setString(2, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(readAttachment(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public byte[] attachmentContent(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        return inTransaction("read attachment content", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_ATTACHMENT_CONTENT)) {
                statement.setString(1, key);
                statement.setString(2, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw BinaryStoreSupport.notFound("Attachment", key);
                    }
                    AttachmentRef reference = readAttachment(rows);
                    byte[] content = rows.getBytes("content");
                    BinaryContentValidator.verifyStoredContent(content, reference.size(), reference.sha256(), "attachment");
                    return content;
                }
            }
        });
    }

    @Override
    public List<AttachmentRef> attachments(String tenantId, String sessionId) {
        String tenant = BinaryStoreSupport.identifier(tenantId, "tenantId");
        String session = BinaryStoreSupport.identifier(sessionId, "sessionId");
        return inTransaction("list attachments", connection -> {
            List<AttachmentRef> result = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(LIST_ATTACHMENTS)) {
                statement.setString(1, tenant);
                statement.setString(2, session);
                statement.setString(3, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        result.add(readAttachment(rows));
                    }
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public ArtifactRef saveArtifact(String tenantId, String sessionId, String runId,
                                    String name, String mimeType, byte[] content) {
        String tenant = BinaryStoreSupport.identifier(tenantId, "tenantId");
        String session = BinaryStoreSupport.identifier(sessionId, "sessionId");
        String run = BinaryStoreSupport.identifier(runId, "runId");
        BinaryContentValidator.ValidatedContent validated =
                validator.validate(name, mimeType, content, maxArtifactSize);
        Instant createdAt = BinaryStoreSupport.now(clock);
        ArtifactRef reference = new ArtifactRef(UUID.randomUUID().toString(), tenant, session, run,
                validated.name(), validated.mimeType(), validated.size(), validated.sha256(), createdAt,
                BinaryStoreSupport.expiresAt(createdAt, artifactTtl));

        inTransaction("save artifact", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_ARTIFACT)) {
                statement.setString(1, reference.id());
                statement.setString(2, reference.tenantId());
                statement.setString(3, reference.sessionId());
                statement.setString(4, reference.runId());
                statement.setString(5, reference.name());
                statement.setString(6, reference.mimeType());
                statement.setLong(7, reference.size());
                statement.setString(8, reference.sha256());
                statement.setBytes(9, validated.content());
                statement.setString(10, BinaryStoreSupport.utc(reference.createdAt()));
                statement.setString(11, BinaryStoreSupport.utc(reference.expiresAt()));
                statement.executeUpdate();
            }
            return reference;
        });
        return reference;
    }

    @Override
    public Optional<ArtifactRef> artifact(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        return inTransaction("read artifact metadata", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_ARTIFACT)) {
                statement.setString(1, key);
                statement.setString(2, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(readArtifact(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public byte[] artifactContent(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        return inTransaction("read artifact content", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_ARTIFACT_CONTENT)) {
                statement.setString(1, key);
                statement.setString(2, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw BinaryStoreSupport.notFound("Artifact", key);
                    }
                    ArtifactRef reference = readArtifact(rows);
                    byte[] content = rows.getBytes("content");
                    BinaryContentValidator.verifyStoredContent(content, reference.size(), reference.sha256(), "artifact");
                    return content;
                }
            }
        });
    }

    @Override
    public List<ArtifactRef> artifacts(String runId) {
        String run = BinaryStoreSupport.identifier(runId, "runId");
        return inTransaction("list artifacts", connection -> {
            List<ArtifactRef> result = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(LIST_ARTIFACTS)) {
                statement.setString(1, run);
                statement.setString(2, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        result.add(readArtifact(rows));
                    }
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public void deleteExpired() {
        inTransaction("delete expired binary files", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(DELETE_EXPIRED)) {
                statement.setString(1, BinaryStoreSupport.utc(BinaryStoreSupport.now(clock)));
                statement.executeUpdate();
            }
            return null;
        });
    }

    private void initializeSchema() {
        inTransaction("initialize binary store schema", connection -> {
            try (Statement statement = connection.createStatement()) {
                for (String ddl : DDL) {
                    statement.execute(ddl);
                }
            }
            return null;
        });
    }

    private <T> T inTransaction(String operation, Transaction<T> transaction) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = transaction.execute(connection);
                connection.commit();
                return result;
            } catch (SQLException error) {
                rollback(connection, error);
                throw BinaryStoreSupport.storageFailure(operation, error);
            } catch (SuperAgentException error) {
                rollback(connection, error);
                throw error;
            } catch (RuntimeException error) {
                rollback(connection, error);
                throw BinaryStoreSupport.storageFailure(operation, error);
            }
        } catch (SQLException error) {
            throw BinaryStoreSupport.storageFailure(operation, error);
        }
    }

    private static AttachmentRef readAttachment(ResultSet rows) throws SQLException {
        return new AttachmentRef(rows.getString("id"), rows.getString("tenant_id"),
                rows.getString("session_id"), rows.getString("name"), rows.getString("mime_type"),
                rows.getLong("size"), rows.getString("sha256"),
                BinaryStoreSupport.parseUtc(rows.getString("created_at")),
                BinaryStoreSupport.parseUtc(rows.getString("expires_at")));
    }

    private static ArtifactRef readArtifact(ResultSet rows) throws SQLException {
        return new ArtifactRef(rows.getString("id"), rows.getString("tenant_id"),
                rows.getString("session_id"), rows.getString("run_id"), rows.getString("name"),
                rows.getString("mime_type"), rows.getLong("size"), rows.getString("sha256"),
                BinaryStoreSupport.parseUtc(rows.getString("created_at")),
                BinaryStoreSupport.parseUtc(rows.getString("expires_at")));
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            failure.addSuppressed(rollbackError);
        }
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T execute(Connection connection) throws SQLException;
    }
}
