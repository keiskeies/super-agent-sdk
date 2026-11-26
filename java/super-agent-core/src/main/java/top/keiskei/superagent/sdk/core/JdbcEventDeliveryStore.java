package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Transactional, at-least-once event delivery over the outbox, per-consumer
 * delivery, and inbox tables. Schema creation belongs to the session-store
 * migration; this class only uses the columns in that schema.
 */
public final class JdbcEventDeliveryStore {
    public static final int DEFAULT_MAX_ATTEMPTS = 5;

    private static final int MAX_ERROR_LENGTH = 1024;
    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() { };
    private static final String REDACTED = "[REDACTED]";
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(https?://)[^/@\\s:]+:[^/@\\s]+@");
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b");
    private static final Pattern QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?is)(authorization|api[-_]?key|access[-_]?token|refresh[-_]?token|id[-_]?token|secret|password|passwd|credential|cookie)"
                    + "\\s*[:=]\\s*([\"'])(.*?)\\2");
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)(authorization|api[-_]?key|access[-_]?token|refresh[-_]?token|id[-_]?token|secret|password|passwd|credential|cookie)"
                    + "\\s*[:=]\\s*[\"']?([^\"',;\\s&}]+)");
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\p{Cntrl}\\p{Cf}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final DateTimeFormatter ISO_INSTANT = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 9, 9, true)
            .appendLiteral('Z')
            .toFormatter(Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    private static final String INSERT_OUTBOX = """
            INSERT INTO sa_event_outbox (event_id, topic, aggregate_id, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?)
            """;
    private static final String INSERT_MISSING_DELIVERIES = """
            INSERT INTO sa_event_deliveries
                (event_id, consumer, status, attempts, lease_owner, lease_expires_at,
                 last_error, delivered_at, created_at, updated_at)
            SELECT o.event_id, ?, 'PENDING', 0, NULL, NULL, NULL, NULL, o.created_at, ?
            FROM sa_event_outbox o
            WHERE NOT EXISTS (
                SELECT 1 FROM sa_event_deliveries d
                WHERE d.event_id = o.event_id AND d.consumer = ?
            )
            AND NOT EXISTS (
                SELECT 1 FROM sa_event_inbox i
                WHERE i.event_id = o.event_id AND i.consumer = ?
            )
            """;
    private static final String DEAD_LETTER_EXHAUSTED = """
            UPDATE sa_event_deliveries
            SET status = 'DEAD', lease_owner = NULL, lease_expires_at = NULL,
                last_error = CASE WHEN last_error IS NULL OR last_error = '' THEN ? ELSE last_error END,
                delivered_at = NULL, updated_at = ?
            WHERE consumer = ? AND status = 'PENDING' AND attempts >= ?
              AND (lease_owner IS NULL OR lease_expires_at <= ?)
            """;
    private static final String CLAIM_COLUMNS = """
            SELECT d.event_id, o.topic, o.aggregate_id, o.payload_json, d.attempts
            """;
    private static final String CLAIM_PREDICATES = """
            FROM sa_event_deliveries d
            JOIN sa_event_outbox o ON o.event_id = d.event_id
            WHERE d.consumer = ? AND d.status = 'PENDING'
              AND (d.lease_owner IS NULL OR d.lease_expires_at <= ?)
              AND NOT EXISTS (
                  SELECT 1 FROM sa_event_inbox i
                  WHERE i.consumer = d.consumer AND i.event_id = d.event_id
              )
            """;
    private static final String CLAIM_ORDER = """
            ORDER BY o.created_at, d.created_at, d.event_id
            """;
    private static final String SELECT_CLAIMS = CLAIM_COLUMNS + CLAIM_PREDICATES + CLAIM_ORDER;
    private static final String SELECT_CLAIM_CANDIDATES = """
            SELECT d.event_id
            FROM sa_event_deliveries d
            WHERE d.consumer = ? AND d.status = 'PENDING'
              AND (d.lease_owner IS NULL OR d.lease_expires_at <= ?)
              AND NOT EXISTS (
                  SELECT 1 FROM sa_event_inbox i
                  WHERE i.consumer = d.consumer AND i.event_id = d.event_id
              )
            ORDER BY d.created_at, d.event_id
            """;
    private static final String SELECT_CLAIM_FOR_UPDATE = CLAIM_COLUMNS + CLAIM_PREDICATES
            + " AND d.event_id = ?" + CLAIM_ORDER + " FOR UPDATE";
    private static final String UPDATE_CLAIM = """
            UPDATE sa_event_deliveries
            SET attempts = ?, lease_owner = ?, lease_expires_at = ?, updated_at = ?
            WHERE event_id = ? AND consumer = ? AND status = 'PENDING'
              AND (lease_owner IS NULL OR lease_expires_at <= ?) AND attempts = ?
            """;
    private static final String INBOX_EXISTS = """
            SELECT 1 FROM sa_event_inbox WHERE consumer = ? AND event_id = ?
            """;
    private static final String INSERT_INBOX = """
            INSERT INTO sa_event_inbox (consumer, event_id, processed_at) VALUES (?, ?, ?)
            """;
    private static final String ACK_DELIVERY = """
            UPDATE sa_event_deliveries
            SET status = 'DELIVERED', lease_owner = NULL, lease_expires_at = NULL,
                delivered_at = ?, updated_at = ?
            WHERE event_id = ? AND consumer = ? AND status = 'PENDING'
              AND lease_owner IS NOT NULL AND lease_expires_at > ?
            """;
    private static final String ACK_DELIVERY_FENCED = ACK_DELIVERY + " AND lease_owner = ?";
    private static final String RETRY_DELIVERY = """
            UPDATE sa_event_deliveries
            SET status = CASE WHEN attempts >= ? THEN 'DEAD' ELSE 'PENDING' END,
                lease_owner = NULL, lease_expires_at = NULL, last_error = ?, updated_at = ?
            WHERE event_id = ? AND consumer = ? AND status = 'PENDING'
              AND lease_owner IS NOT NULL AND lease_expires_at > ?
            """;
    private static final String RETRY_DELIVERY_FENCED = RETRY_DELIVERY + " AND lease_owner = ?";
    private static final String DEAD_LETTER_DELIVERY = """
            UPDATE sa_event_deliveries
            SET status = 'DEAD', lease_owner = NULL, lease_expires_at = NULL,
                last_error = ?, delivered_at = NULL, updated_at = ?
            WHERE event_id = ? AND consumer = ? AND status = 'PENDING'
              AND lease_owner IS NOT NULL AND lease_expires_at > ?
            """;
    private static final String DEAD_LETTER_DELIVERY_FENCED = DEAD_LETTER_DELIVERY + " AND lease_owner = ?";

    private final DataSource dataSource;
    private final ObjectMapper mapper;
    private final int maxAttempts;

    public JdbcEventDeliveryStore(DataSource dataSource, ObjectMapper mapper) {
        this(dataSource, mapper, DEFAULT_MAX_ATTEMPTS);
    }

    public JdbcEventDeliveryStore(DataSource dataSource, ObjectMapper mapper, int maxAttempts) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        this.maxAttempts = maxAttempts;
    }

    /**
     * Atomically adds an event to the outbox in the caller's transaction. The
     * helper never commits or rolls back the caller's transaction, and an
     * existing event id is left unchanged.
     */
    static void insertOutbox(Connection connection, AgentEvent event, ObjectMapper mapper) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(mapper, "mapper");
        Objects.requireNonNull(event.eventId(), "event.eventId");
        Objects.requireNonNull(event.type(), "event.type");
        Objects.requireNonNull(event.runId(), "event.runId");
        Objects.requireNonNull(event.timestamp(), "event.timestamp");

        String payloadJson;
        try {
            payloadJson = mapper.writeValueAsString(event.payload());
        } catch (JsonProcessingException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Unable to serialize outbox event payload");
        }
        executeIgnoringDuplicate(connection, INSERT_OUTBOX, statement -> {
            statement.setString(1, event.eventId());
            statement.setString(2, event.type());
            statement.setString(3, event.runId());
            statement.setString(4, payloadJson);
            statement.setString(5, formatInstant(event.timestamp()));
        });
    }

    /**
     * Creates missing deliveries and leases up to {@code limit} pending events.
     * Expired leases are eligible again; exhausted deliveries become dead.
     */
    public List<EventDelivery> claim(String consumer, Duration lease, int limit) {
        String consumerName = requiredText(consumer, "consumer");
        Objects.requireNonNull(lease, "lease");
        if (lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }

        return inTransaction("claim events", connection -> {
            JdbcSessionStore.lockRetentionGate(connection);
            Instant now = Instant.now();
            String timestamp = formatInstant(now);
            deadLetterExhausted(connection, consumerName, timestamp);
            insertMissingDeliveries(connection, consumerName, timestamp);

            List<ClaimRow> rows = selectClaimRows(connection, consumerName, timestamp, limit);
            Instant expiresAt = now.plus(lease);
            String expiry = formatInstant(expiresAt);
            List<EventDelivery> deliveries = new ArrayList<>(rows.size());
            for (ClaimRow row : rows) {
                String owner = UUID.randomUUID().toString();
                updateClaim(connection, consumerName, timestamp, expiry, owner, row);
                deliveries.add(new EventDelivery(row.eventId(), row.topic(), row.aggregateId(), row.payload(),
                        row.attempts() + 1, owner, expiresAt));
            }
            return List.copyOf(deliveries);
        });
    }

    /**
     * Unfenced compatibility overload. It accepts only an unexpired lease and
     * should be used only when the caller does not retain the lease owner.
     * Concurrent workers should use {@link #acknowledge(String, String, String)}.
     */
    public boolean acknowledge(String consumer, String eventId) {
        return acknowledge(consumer, eventId, null, false);
    }

    /** Acknowledges using the fencing token returned by {@link #claim}. */
    public boolean acknowledge(String consumer, String eventId, String leaseOwner) {
        return acknowledge(consumer, eventId, requiredText(leaseOwner, "leaseOwner"), true);
    }

    private boolean acknowledge(String consumer, String eventId, String leaseOwner, boolean fenced) {
        String consumerName = requiredText(consumer, "consumer");
        String id = requiredText(eventId, "eventId");
        return inTransaction("acknowledge event", connection -> {
            String now = formatInstant(Instant.now());
            if (inboxExists(connection, consumerName, id)) {
                return true;
            }
            String sql = fenced ? ACK_DELIVERY_FENCED : ACK_DELIVERY;
            int updated;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, now);
                statement.setString(2, now);
                statement.setString(3, id);
                statement.setString(4, consumerName);
                statement.setString(5, now);
                if (fenced) {
                    statement.setString(6, leaseOwner);
                }
                updated = statement.executeUpdate();
            }
            if (updated == 0) {
                return inboxExists(connection, consumerName, id);
            }
            insertInbox(connection, consumerName, id, now);
            return true;
        });
    }

    /**
     * Unfenced compatibility overload. Prefer the lease-owner overload so a
     * worker whose lease has been replaced cannot nack the newer delivery.
     */
    public boolean retry(String consumer, String eventId, String error) {
        return retry(consumer, eventId, null, error, false);
    }

    /** Releases a failed lease, or dead-letters it when the attempt cap is reached. */
    public boolean retry(String consumer, String eventId, String leaseOwner, String error) {
        return retry(consumer, eventId, requiredText(leaseOwner, "leaseOwner"), error, true);
    }

    private boolean retry(String consumer, String eventId, String leaseOwner, String error, boolean fenced) {
        String consumerName = requiredText(consumer, "consumer");
        String id = requiredText(eventId, "eventId");
        String lastError = sanitizeError(error);
        return inTransaction("retry event", connection -> {
            String now = formatInstant(Instant.now());
            String sql = fenced ? RETRY_DELIVERY_FENCED : RETRY_DELIVERY;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, maxAttempts);
                statement.setString(2, lastError);
                statement.setString(3, now);
                statement.setString(4, id);
                statement.setString(5, consumerName);
                statement.setString(6, now);
                if (fenced) {
                    statement.setString(7, leaseOwner);
                }
                return statement.executeUpdate() == 1;
            }
        });
    }

    /** Unfenced compatibility overload; concurrent workers should pass the lease owner. */
    public boolean deadLetter(String consumer, String eventId, String error) {
        return deadLetter(consumer, eventId, null, error, false);
    }

    /** Dead-letters a delivery using the fencing token returned by {@link #claim}. */
    public boolean deadLetter(String consumer, String eventId, String leaseOwner, String error) {
        return deadLetter(consumer, eventId, requiredText(leaseOwner, "leaseOwner"), error, true);
    }

    private boolean deadLetter(String consumer, String eventId, String leaseOwner, String error, boolean fenced) {
        String consumerName = requiredText(consumer, "consumer");
        String id = requiredText(eventId, "eventId");
        String lastError = sanitizeError(error);
        return inTransaction("dead-letter event", connection -> {
            String now = formatInstant(Instant.now());
            String sql = fenced ? DEAD_LETTER_DELIVERY_FENCED : DEAD_LETTER_DELIVERY;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, lastError);
                statement.setString(2, now);
                statement.setString(3, id);
                statement.setString(4, consumerName);
                statement.setString(5, now);
                if (fenced) {
                    statement.setString(6, leaseOwner);
                }
                return statement.executeUpdate() == 1;
            }
        });
    }

    private void deadLetterExhausted(Connection connection, String consumer, String now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(DEAD_LETTER_EXHAUSTED)) {
            statement.setString(1, "Maximum delivery attempts exhausted");
            statement.setString(2, now);
            statement.setString(3, consumer);
            statement.setInt(4, maxAttempts);
            statement.setString(5, now);
            statement.executeUpdate();
        }
    }

    private void insertMissingDeliveries(Connection connection, String consumer, String now) throws SQLException {
        executeIgnoringDuplicate(connection, INSERT_MISSING_DELIVERIES, statement -> {
            statement.setString(1, consumer);
            statement.setString(2, now);
            statement.setString(3, consumer);
            statement.setString(4, consumer);
        });
    }

    private List<ClaimRow> selectClaimRows(Connection connection, String consumer, String now, int limit)
            throws SQLException {
        ClaimQuery query = claimQuery(connection);
        if (query == null) {
            return selectClaimRowsPortably(connection, consumer, now, limit);
        }
        List<ClaimRow> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(query.sql())) {
            if (query.limitFirst()) {
                statement.setInt(1, limit);
                statement.setString(2, consumer);
                statement.setString(3, now);
            } else {
                statement.setString(1, consumer);
                statement.setString(2, now);
                statement.setInt(3, limit);
            }
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(readClaimRow(result));
                }
            }
        }
        return rows;
    }

    private List<ClaimRow> selectClaimRowsPortably(Connection connection, String consumer, String now, int limit)
            throws SQLException {
        List<String> candidates = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_CLAIM_CANDIDATES)) {
            statement.setMaxRows(limit);
            statement.setString(1, consumer);
            statement.setString(2, now);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    candidates.add(result.getString("event_id"));
                }
            }
        }

        List<ClaimRow> rows = new ArrayList<>();
        for (String candidate : candidates) {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_CLAIM_FOR_UPDATE)) {
                statement.setString(1, consumer);
                statement.setString(2, now);
                statement.setString(3, candidate);
                try (ResultSet result = statement.executeQuery()) {
                    if (result.next()) {
                        rows.add(readClaimRow(result));
                    }
                }
            }
        }
        return rows;
    }

    private ClaimRow readClaimRow(ResultSet result) throws SQLException {
        String json = result.getString("payload_json");
        Map<String, Object> payload;
        try {
            payload = mapper.readValue(json, PAYLOAD_TYPE);
        } catch (IOException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Stored event payload is not a JSON object");
        }
        if (payload == null) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Stored event payload is not a JSON object");
        }
        return new ClaimRow(result.getString("event_id"), result.getString("topic"),
                result.getString("aggregate_id"), payload, result.getInt("attempts"));
    }

    private void updateClaim(Connection connection, String consumer, String now, String expiry,
                             String owner, ClaimRow row) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_CLAIM)) {
            statement.setInt(1, row.attempts() + 1);
            statement.setString(2, owner);
            statement.setString(3, expiry);
            statement.setString(4, now);
            statement.setString(5, row.eventId());
            statement.setString(6, consumer);
            statement.setString(7, now);
            statement.setInt(8, row.attempts());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Delivery changed while claiming");
            }
        }
    }

    private ClaimQuery claimQuery(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        int major = connection.getMetaData().getDatabaseMajorVersion();
        int minor = connection.getMetaData().getDatabaseMinorVersion();
        if (product.equals("h2")) {
            return new ClaimQuery(SELECT_CLAIMS + " LIMIT ? FOR UPDATE", false);
        }
        if (product.equals("mysql")) {
            String locking = major >= 8 ? " LIMIT ? FOR UPDATE SKIP LOCKED" : " LIMIT ? FOR UPDATE";
            return new ClaimQuery(SELECT_CLAIMS + locking, false);
        }
        if (product.equals("mariadb")) {
            String locking = major > 10 || (major == 10 && minor >= 6)
                    ? " LIMIT ? FOR UPDATE SKIP LOCKED"
                    : " LIMIT ? FOR UPDATE";
            return new ClaimQuery(SELECT_CLAIMS + locking, false);
        }
        if (product.startsWith("postgresql")) {
            String locking = major > 9 || (major == 9 && minor >= 5)
                    ? " LIMIT ? FOR UPDATE OF d SKIP LOCKED"
                    : " LIMIT ? FOR UPDATE";
            return new ClaimQuery(SELECT_CLAIMS + locking, false);
        }
        if (product.contains("sql server") || product.equals("mssql")) {
            String sql = SELECT_CLAIMS.replaceFirst("SELECT\\s+", "SELECT TOP (?) ")
                    .replace("FROM sa_event_deliveries d",
                            "FROM sa_event_deliveries d WITH (UPDLOCK, READPAST)");
            return new ClaimQuery(sql, true);
        }
        if (product.startsWith("oracle") && major >= 12) {
            return new ClaimQuery(SELECT_CLAIMS + " FETCH FIRST ? ROWS ONLY FOR UPDATE SKIP LOCKED", false);
        }
        if (product.startsWith("db2")) {
            return new ClaimQuery(SELECT_CLAIMS
                    + " FETCH FIRST ? ROWS ONLY FOR UPDATE WITH RS USE AND KEEP UPDATE LOCKS", false);
        }
        return null;
    }

    private static boolean inboxExists(Connection connection, String consumer, String eventId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INBOX_EXISTS)) {
            statement.setString(1, consumer);
            statement.setString(2, eventId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static void insertInbox(Connection connection, String consumer, String eventId, String now)
            throws SQLException {
        executeIgnoringDuplicate(connection, INSERT_INBOX, statement -> {
            statement.setString(1, consumer);
            statement.setString(2, eventId);
            statement.setString(3, now);
        });
    }

    private static void executeIgnoringDuplicate(Connection connection, String sql, ParameterSetter setter)
            throws SQLException {
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            setter.set(statement);
            statement.executeUpdate();
        } catch (SQLException error) {
            rollbackToSavepoint(connection, savepoint, error);
            if (isDuplicateKey(error)) {
                return;
            }
            throw error;
        }
        try {
            connection.releaseSavepoint(savepoint);
        } catch (SQLException error) {
            throw error;
        }
    }

    private static void rollbackToSavepoint(Connection connection, Savepoint savepoint, SQLException failure) {
        try {
            connection.rollback(savepoint);
        } catch (SQLException error) {
            failure.addSuppressed(error);
        }
        try {
            connection.releaseSavepoint(savepoint);
        } catch (SQLException error) {
            failure.addSuppressed(error);
        }
    }

    private static boolean isDuplicateKey(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if ("23505".equals(state) || "00001".equals(state)
                    || ("23000".equals(state) && (code == 1062 || code == 2627 || code == 2601))) {
                return true;
            }
        }
        return false;
    }

    private static String sanitizeError(String error) {
        if (error == null || error.isBlank()) {
            return null;
        }
        String result = PRIVATE_KEY.matcher(error).replaceAll(REDACTED);
        result = URL_CREDENTIALS.matcher(result).replaceAll("$1" + REDACTED + "@");
        result = BEARER_TOKEN.matcher(result).replaceAll("Bearer " + REDACTED);
        result = JWT.matcher(result).replaceAll(REDACTED);
        result = QUOTED_SECRET_ASSIGNMENT.matcher(result)
                .replaceAll(match -> match.group(1) + "=" + REDACTED);
        result = SECRET_ASSIGNMENT.matcher(result).replaceAll(match -> match.group(1) + "=" + REDACTED);
        result = CONTROL_CHARACTERS.matcher(result).replaceAll(" ");
        result = WHITESPACE.matcher(result).replaceAll(" ").trim();
        if (result.length() > MAX_ERROR_LENGTH) {
            int end = result.offsetByCodePoints(0, MAX_ERROR_LENGTH - 3);
            result = result.substring(0, end) + "...";
        }
        return result.isEmpty() ? null : result;
    }

    private static String requiredText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static String formatInstant(Instant instant) {
        return ISO_INSTANT.format(instant);
    }

    private <T> T inTransaction(String operation, Transaction<T> transaction) {
        try (Connection connection = dataSource.getConnection()) {
            try {
                connection.setAutoCommit(false);
                T result = transaction.execute(connection);
                connection.commit();
                return result;
            } catch (SuperAgentException error) {
                rollback(connection, error);
                throw error;
            } catch (SQLException error) {
                rollback(connection, error);
                throw storageFailure(operation);
            } catch (RuntimeException error) {
                rollback(connection, error);
                throw storageFailure(operation);
            }
        } catch (SQLException error) {
            throw storageFailure(operation);
        }
    }

    private static SuperAgentException storageFailure(String operation) {
        return new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE,
                "Event delivery store unavailable during " + operation);
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException error) {
            failure.addSuppressed(error);
        }
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T execute(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    private interface ParameterSetter {
        void set(PreparedStatement statement) throws SQLException;
    }

    private record ClaimRow(String eventId, String topic, String aggregateId,
                            Map<String, Object> payload, int attempts) { }

    private record ClaimQuery(String sql, boolean limitFirst) { }
}
