package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class JdbcEmbedCredentialStore implements EmbedCredentialStore {
    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS sa_web_credentials (
                token_hash CHAR(64) PRIMARY KEY,
                kind VARCHAR(16) NOT NULL,
                actor_json CLOB NOT NULL,
                parent_origin VARCHAR(1024) NOT NULL,
                entry_agent VARCHAR(255) NOT NULL,
                context_json CLOB NOT NULL,
                session_id VARCHAR(255),
                expires_at VARCHAR(64) NOT NULL
            )
            """;
    private static final String SELECT = """
            SELECT token_hash, kind, actor_json, parent_origin, entry_agent, context_json, session_id, expires_at
            FROM sa_web_credentials WHERE token_hash = ?
            """;
    private final DataSource dataSource;
    private final ObjectMapper mapper;

    JdbcEmbedCredentialStore(DataSource dataSource, ObjectMapper mapper, boolean initializeSchema) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
        this.mapper = java.util.Objects.requireNonNull(mapper, "mapper").copy().findAndRegisterModules();
        if (initializeSchema) {
            initializeSchema();
        }
    }

    private void initializeSchema() {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(DDL);
            boolean migrateBindings = !columnExists(connection, "sa_web_credentials", "entry_agent")
                    || !columnExists(connection, "sa_web_credentials", "context_json");
            addColumnIfMissing(connection, statement, "entry_agent", "VARCHAR(255)");
            addColumnIfMissing(connection, statement, "context_json", "CLOB");
            if (migrateBindings) {
                // Legacy credentials have no trustworthy agent/context binding and must be reissued.
                statement.executeUpdate("DELETE FROM sa_web_credentials");
            }
        } catch (SQLException error) {
            throw storageFailure(error);
        }
    }

    private void addColumnIfMissing(Connection connection, Statement statement, String column, String type)
            throws SQLException {
        if (columnExists(connection, "sa_web_credentials", column)) return;
        try {
            statement.execute("ALTER TABLE sa_web_credentials ADD COLUMN " + column + " " + type);
        } catch (SQLException error) {
            if (!columnExists(connection, "sa_web_credentials", column)) throw error;
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        for (String candidate : List.of(table, table.toUpperCase(java.util.Locale.ROOT),
                table.toLowerCase(java.util.Locale.ROOT))) {
            try (ResultSet columns = connection.getMetaData().getColumns(null, null, candidate, null)) {
                while (columns.next()) {
                    if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) return true;
                }
            }
        }
        return false;
    }

    @Override
    public void save(EmbedCredential credential) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO sa_web_credentials
                     (token_hash, kind, actor_json, parent_origin, entry_agent, context_json, session_id, expires_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                     """)) {
            statement.setString(1, credential.tokenHash());
            statement.setString(2, credential.kind().name());
            statement.setString(3, mapper.writeValueAsString(credential.actor()));
            statement.setString(4, credential.parentOrigin());
            statement.setString(5, credential.entryAgent());
            statement.setString(6, mapper.writeValueAsString(credential.context()));
            statement.setString(7, credential.sessionId());
            statement.setString(8, credential.expiresAt().toString());
            statement.executeUpdate();
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException error) {
            throw storageFailure(error);
        }
    }

    @Override
    public Optional<EmbedCredential> consumeExchangeToken(String tokenHash) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Optional<EmbedCredential> credential = select(connection, tokenHash);
                if (credential.isEmpty()) {
                    connection.commit();
                    return Optional.empty();
                }
                int deleted = deleteExchange(connection, tokenHash);
                connection.commit();
                if (deleted != 1 || credential.get().kind() != EmbedCredential.Kind.EXCHANGE
                        || !credential.get().expiresAt().isAfter(Instant.now())) {
                    return Optional.empty();
                }
                return credential;
            } catch (SQLException | RuntimeException error) {
                connection.rollback();
                throw error;
            }
        } catch (SQLException error) {
            throw storageFailure(error);
        }
    }

    @Override
    public Optional<EmbedCredential> findAccessToken(String tokenHash) {
        try (Connection connection = dataSource.getConnection()) {
            Optional<EmbedCredential> credential = select(connection, tokenHash);
            if (credential.isPresent() && (credential.get().kind() != EmbedCredential.Kind.ACCESS
                    || !credential.get().expiresAt().isAfter(Instant.now()))) {
                delete(connection, tokenHash);
                return Optional.empty();
            }
            return credential;
        } catch (SQLException error) {
            throw storageFailure(error);
        }
    }

    @Override
    public void deleteExpired() {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM sa_web_credentials WHERE expires_at < ?")) {
            statement.setString(1, Instant.now().toString());
            statement.executeUpdate();
        } catch (SQLException error) {
            throw storageFailure(error);
        }
    }

    private Optional<EmbedCredential> select(Connection connection, String tokenHash) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT)) {
            statement.setString(1, tokenHash);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                try {
                    return Optional.of(new EmbedCredential(result.getString(1),
                            EmbedCredential.Kind.valueOf(result.getString(2)),
                            mapper.readValue(result.getString(3), Actor.class), result.getString(4),
                            result.getString(5), mapper.readValue(result.getString(6), new TypeReference<Map<String, Object>>() { }),
                            result.getString(7), Instant.parse(result.getString(8))));
                } catch (com.fasterxml.jackson.core.JsonProcessingException | java.time.format.DateTimeParseException error) {
                    throw storageFailure(error);
                }
            }
        }
    }

    private int deleteExchange(Connection connection, String tokenHash) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM sa_web_credentials WHERE token_hash = ? AND kind = 'EXCHANGE'")) {
            statement.setString(1, tokenHash);
            return statement.executeUpdate();
        }
    }

    private void delete(Connection connection, String tokenHash) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM sa_web_credentials WHERE token_hash = ?")) {
            statement.setString(1, tokenHash);
            statement.executeUpdate();
        }
    }

    private SuperAgentException storageFailure(Throwable error) {
        return new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Unable to access web credentials");
    }
}
