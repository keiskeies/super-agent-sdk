package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.core.type.TypeReference;

import javax.sql.DataSource;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * A JDBC-backed {@link SessionStore}. JSON values are written in a stable key order,
 * and all {@link Instant} values are persisted as their ISO-8601 string representation.
 */
public class JdbcSessionStore implements SessionStore {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private static final AuditRedactor CANCELLATION_REDACTOR = new AuditRedactor(null);
    private static final int MAX_RESOURCE_WRITE_GATE_INSERT_ATTEMPTS = 5;

    private static final List<String> DDL = List.of(
            """
            CREATE TABLE IF NOT EXISTS sa_sessions (
                session_id VARCHAR(255) PRIMARY KEY,
                tenant_id VARCHAR(255) NOT NULL,
                actor_json CLOB NOT NULL,
                created_at VARCHAR(64) NOT NULL,
                metadata_json CLOB NOT NULL,
                archived_at VARCHAR(64)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_retention_gate (
                gate_id VARCHAR(64) PRIMARY KEY,
                updated_at VARCHAR(64) NOT NULL,
                CONSTRAINT ck_sa_retention_gate_singleton CHECK (gate_id = 'default')
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_session_idempotency (
                tenant_id VARCHAR(255) NOT NULL,
                idempotency_key VARCHAR(255) NOT NULL,
                session_id VARCHAR(255) NOT NULL,
                PRIMARY KEY (tenant_id, idempotency_key),
                CONSTRAINT fk_sa_session_idempotency_session
                    FOREIGN KEY (session_id) REFERENCES sa_sessions (session_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_runs (
                run_id VARCHAR(255) PRIMARY KEY,
                session_id VARCHAR(255) NOT NULL,
                parent_run_id VARCHAR(255),
                agent_id VARCHAR(255) NOT NULL,
                status VARCHAR(32) NOT NULL,
                request_json CLOB NOT NULL,
                config_fingerprint VARCHAR(255),
                sequence BIGINT NOT NULL,
                last_fencing_token BIGINT NOT NULL DEFAULT 0,
                created_at VARCHAR(64) NOT NULL,
                updated_at VARCHAR(64) NOT NULL,
                error_json CLOB,
                CONSTRAINT ck_sa_runs_sequence CHECK (sequence >= 0),
                CONSTRAINT ck_sa_runs_fencing_token CHECK (last_fencing_token >= 0),
                CONSTRAINT fk_sa_runs_session
                    FOREIGN KEY (session_id) REFERENCES sa_sessions (session_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_run_leases (
                run_id VARCHAR(255) PRIMARY KEY,
                owner_id VARCHAR(255) NOT NULL,
                fencing_token BIGINT NOT NULL,
                expires_at VARCHAR(64) NOT NULL,
                CONSTRAINT ck_sa_run_leases_fencing_token CHECK (fencing_token > 0),
                CONSTRAINT fk_sa_run_leases_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_resource_write_gates (
                tenant_id VARCHAR(255) PRIMARY KEY,
                version BIGINT NOT NULL,
                CONSTRAINT ck_sa_resource_write_gates_version CHECK (version >= 0)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_resource_write_locks (
                tenant_id VARCHAR(255) NOT NULL,
                resource_type VARCHAR(255) NOT NULL,
                resource_id VARCHAR(255) NOT NULL,
                owner_id VARCHAR(255) NOT NULL,
                fencing_token BIGINT NOT NULL,
                expires_at VARCHAR(64) NOT NULL,
                PRIMARY KEY (tenant_id, resource_type, resource_id, owner_id),
                CONSTRAINT ck_sa_resource_write_locks_fencing_token CHECK (fencing_token > 0)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_run_idempotency (
                tenant_id VARCHAR(255) NOT NULL,
                idempotency_key VARCHAR(255) NOT NULL,
                run_id VARCHAR(255) NOT NULL,
                request_hash CHAR(64) NOT NULL,
                PRIMARY KEY (tenant_id, idempotency_key),
                CONSTRAINT fk_sa_run_idempotency_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_events (
                event_id VARCHAR(255) PRIMARY KEY,
                run_id VARCHAR(255) NOT NULL,
                schema_version INTEGER NOT NULL,
                sequence BIGINT NOT NULL,
                event_type VARCHAR(255) NOT NULL,
                event_timestamp VARCHAR(64) NOT NULL,
                trace_id VARCHAR(255),
                payload_json CLOB NOT NULL,
                session_id VARCHAR(255),
                agent_id VARCHAR(255),
                parent_run_id VARCHAR(255),
                child_run_id VARCHAR(255),
                parent_tool_call_id VARCHAR(255),
                payload_hash VARCHAR(255),
                CONSTRAINT ck_sa_events_sequence CHECK (sequence > 0),
                CONSTRAINT uq_sa_events_run_sequence UNIQUE (run_id, sequence),
                CONSTRAINT fk_sa_events_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_approvals (
                approval_id VARCHAR(255) PRIMARY KEY,
                run_id VARCHAR(255) NOT NULL,
                tool_call_id VARCHAR(255) NOT NULL,
                tool_name VARCHAR(255) NOT NULL,
                action_hash VARCHAR(255) NOT NULL,
                status VARCHAR(32) NOT NULL,
                expires_at VARCHAR(64),
                reason VARCHAR(1024),
                requested_by_json CLOB,
                agent_id VARCHAR(255),
                resource_type VARCHAR(255),
                resource_id VARCHAR(255),
                decided_by_json CLOB,
                decision_reason VARCHAR(1024),
                CONSTRAINT fk_sa_approvals_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_tool_executions (
                run_id VARCHAR(255) NOT NULL,
                tool_call_id VARCHAR(255) PRIMARY KEY,
                capability_id VARCHAR(255) NOT NULL,
                name VARCHAR(255) NOT NULL,
                arguments_json CLOB NOT NULL,
                idempotency_key VARCHAR(255),
                dispatch_phase VARCHAR(32) NOT NULL,
                status VARCHAR(32) NOT NULL,
                result_json CLOB,
                created_at VARCHAR(64) NOT NULL,
                updated_at VARCHAR(64) NOT NULL,
                CONSTRAINT fk_sa_tool_executions_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_tool_executions_v2 (
                run_id VARCHAR(255) NOT NULL,
                tool_call_id VARCHAR(255) NOT NULL,
                capability_id VARCHAR(255) NOT NULL,
                name VARCHAR(255) NOT NULL,
                arguments_json CLOB NOT NULL,
                idempotency_key VARCHAR(255),
                dispatch_phase VARCHAR(32) NOT NULL,
                status VARCHAR(32) NOT NULL,
                result_json CLOB,
                created_at VARCHAR(64) NOT NULL,
                updated_at VARCHAR(64) NOT NULL,
                PRIMARY KEY (run_id, tool_call_id),
                CONSTRAINT fk_sa_tool_executions_v2_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_tool_idempotency (
                tenant_id VARCHAR(191) NOT NULL,
                capability_id VARCHAR(255) NOT NULL,
                idempotency_scope_hash CHAR(64) NOT NULL,
                business_key CHAR(64) NOT NULL,
                request_hash CHAR(64) NOT NULL,
                status VARCHAR(32) NOT NULL,
                result_json CLOB,
                owner_run_id VARCHAR(255) NOT NULL,
                owner_tool_call_id VARCHAR(255) NOT NULL,
                created_at VARCHAR(64) NOT NULL,
                updated_at VARCHAR(64) NOT NULL,
                expires_at VARCHAR(64) NOT NULL,
                PRIMARY KEY (tenant_id, capability_id, idempotency_scope_hash, business_key),
                CONSTRAINT ck_sa_tool_idempotency_status
                    CHECK (status IN ('IN_PROGRESS', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
                CONSTRAINT fk_sa_tool_idempotency_run
                    FOREIGN KEY (owner_run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_tool_outcomes (
                run_id VARCHAR(255) NOT NULL,
                session_id VARCHAR(255) NOT NULL,
                tool_call_id VARCHAR(255) NOT NULL,
                capability_id VARCHAR(255) NOT NULL,
                name VARCHAR(255) NOT NULL,
                idempotency_key VARCHAR(255),
                request_hash CHAR(64) NOT NULL,
                fencing_token BIGINT NOT NULL,
                deadline VARCHAR(64) NOT NULL,
                status VARCHAR(32) NOT NULL,
                result_json CLOB,
                created_at VARCHAR(64) NOT NULL,
                updated_at VARCHAR(64) NOT NULL,
                PRIMARY KEY (run_id, tool_call_id),
                CONSTRAINT ck_sa_tool_outcomes_status
                    CHECK (status IN ('PENDING', 'RESOLVED')),
                CONSTRAINT fk_sa_tool_outcomes_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_run_checkpoints (
                run_id VARCHAR(255) PRIMARY KEY,
                config_fingerprint VARCHAR(255),
                agent_id VARCHAR(255) NOT NULL,
                depth INTEGER NOT NULL,
                next_step INTEGER NOT NULL,
                messages_json CLOB NOT NULL,
                pending_tool_calls_json CLOB NOT NULL,
                next_tool_index INTEGER NOT NULL,
                usage_json CLOB NOT NULL,
                deadline VARCHAR(64) NOT NULL,
                selected_skills_json CLOB NOT NULL DEFAULT '[]',
                CONSTRAINT fk_sa_run_checkpoints_run
                    FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_event_outbox (
                event_id VARCHAR(255) PRIMARY KEY,
                topic VARCHAR(255) NOT NULL,
                aggregate_id VARCHAR(255) NOT NULL,
                payload_json CLOB NOT NULL,
                created_at VARCHAR(64) NOT NULL,
                CONSTRAINT fk_sa_event_outbox_event
                    FOREIGN KEY (event_id) REFERENCES sa_events (event_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_event_deliveries (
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
            """,
            """
            CREATE TABLE IF NOT EXISTS sa_event_inbox (
                consumer VARCHAR(255) NOT NULL,
                event_id VARCHAR(255) NOT NULL,
                processed_at VARCHAR(64) NOT NULL,
                PRIMARY KEY (consumer, event_id),
                CONSTRAINT fk_sa_event_inbox_outbox
                    FOREIGN KEY (event_id) REFERENCES sa_event_outbox (event_id)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_sa_event_delivery_claim ON sa_event_deliveries (consumer, status, lease_expires_at)",
            "CREATE INDEX IF NOT EXISTS idx_sa_event_outbox_created ON sa_event_outbox (created_at)",
            """
            CREATE TABLE IF NOT EXISTS sa_storage_health (
                namespace VARCHAR(255) PRIMARY KEY,
                status VARCHAR(16) NOT NULL,
                updated_at VARCHAR(64) NOT NULL,
                detail VARCHAR(1024),
                CONSTRAINT ck_sa_storage_health_status CHECK (status IN ('OK', 'DEGRADED'))
            )
            """
    );

    private static final String MIGRATE_LEGACY_TOOL_EXECUTIONS = """
            INSERT INTO sa_tool_executions_v2
                (run_id, tool_call_id, capability_id, name, arguments_json, idempotency_key,
                 dispatch_phase, status, result_json, created_at, updated_at)
            SELECT run_id, tool_call_id, capability_id, name, arguments_json, idempotency_key,
                   dispatch_phase, status, result_json, created_at, updated_at
            FROM sa_tool_executions
            WHERE NOT EXISTS (
                SELECT 1 FROM sa_tool_executions_v2
                WHERE sa_tool_executions_v2.run_id = sa_tool_executions.run_id
                  AND sa_tool_executions_v2.tool_call_id = sa_tool_executions.tool_call_id
            )
            """;

    private static final String MIGRATE_LEGACY_RUN_FENCING = """
            ALTER TABLE sa_runs ADD COLUMN last_fencing_token BIGINT DEFAULT 0
            """;

    private static final List<String> MIGRATE_LEGACY_APPROVALS = List.of(
            "ALTER TABLE sa_approvals ADD COLUMN IF NOT EXISTS requested_by_json CLOB",
            "ALTER TABLE sa_approvals ADD COLUMN IF NOT EXISTS agent_id VARCHAR(255)",
            "ALTER TABLE sa_approvals ADD COLUMN IF NOT EXISTS resource_type VARCHAR(255)",
            "ALTER TABLE sa_approvals ADD COLUMN IF NOT EXISTS resource_id VARCHAR(255)",
            "ALTER TABLE sa_approvals ADD COLUMN IF NOT EXISTS decided_by_json CLOB",
            "ALTER TABLE sa_approvals ADD COLUMN IF NOT EXISTS decision_reason VARCHAR(1024)",
            "ALTER TABLE sa_run_checkpoints ADD COLUMN IF NOT EXISTS selected_skills_json CLOB DEFAULT '[]'"
    );

    private static final List<String> MIGRATE_LEGACY_EVENT_ENVELOPE = List.of(
            "ALTER TABLE sa_events ADD COLUMN IF NOT EXISTS session_id VARCHAR(255)",
            "ALTER TABLE sa_events ADD COLUMN IF NOT EXISTS agent_id VARCHAR(255)",
            "ALTER TABLE sa_events ADD COLUMN IF NOT EXISTS parent_run_id VARCHAR(255)",
            "ALTER TABLE sa_events ADD COLUMN IF NOT EXISTS child_run_id VARCHAR(255)",
            "ALTER TABLE sa_events ADD COLUMN IF NOT EXISTS parent_tool_call_id VARCHAR(255)",
            "ALTER TABLE sa_events ADD COLUMN IF NOT EXISTS payload_hash VARCHAR(255)"
    );

    private static final String SELECT_SESSION = """
            SELECT session_id, tenant_id, actor_json, created_at, metadata_json, archived_at
            FROM sa_sessions WHERE session_id = ?
            """;
    private static final String SELECT_SESSION_FOR_UPDATE = SELECT_SESSION + " FOR UPDATE";
    private static final String SELECT_RUN = """
            SELECT run_id, session_id, parent_run_id, agent_id, status, request_json,
                   config_fingerprint, sequence, created_at, updated_at, error_json
            FROM sa_runs WHERE run_id = ?
            """;
    private static final String SELECT_RUN_FOR_UPDATE = SELECT_RUN + " FOR UPDATE";
    private static final String SELECT_LEASE_FOR_UPDATE = """
            SELECT run_id, owner_id, fencing_token, expires_at
            FROM sa_run_leases WHERE run_id = ? FOR UPDATE
            """;
    private static final String SELECT_FENCING_TOKEN = """
            SELECT last_fencing_token FROM sa_runs WHERE run_id = ?
            """;
    private static final String SELECT_APPROVAL = """
            SELECT approval_id, run_id, tool_call_id, tool_name, action_hash, status, expires_at, reason,
                   requested_by_json, agent_id, resource_type, resource_id, decided_by_json, decision_reason
            FROM sa_approvals WHERE approval_id = ?
            """;
    private static final String SELECT_APPROVAL_FOR_UPDATE = SELECT_APPROVAL + " FOR UPDATE";
    private static final String SELECT_TOOL_EXECUTION = """
            SELECT tool_call_id, run_id, capability_id, name, arguments_json, idempotency_key,
                   dispatch_phase, status, result_json, created_at, updated_at
            FROM sa_tool_executions_v2 WHERE run_id = ? AND tool_call_id = ?
            """;
    private static final String SELECT_TOOL_IDEMPOTENCY = """
            SELECT tenant_id, capability_id, idempotency_scope_hash, business_key, request_hash,
                   status, result_json, owner_run_id, owner_tool_call_id, created_at, updated_at, expires_at
            FROM sa_tool_idempotency
            WHERE tenant_id = ? AND capability_id = ? AND idempotency_scope_hash = ? AND business_key = ?
            """;
    private static final String SELECT_TOOL_IDEMPOTENCY_FOR_UPDATE = SELECT_TOOL_IDEMPOTENCY + " FOR UPDATE";
    private static final String SELECT_TOOL_IDEMPOTENCY_BY_OWNER = """
            SELECT tenant_id, capability_id, idempotency_scope_hash, business_key, request_hash,
                   status, result_json, owner_run_id, owner_tool_call_id, created_at, updated_at, expires_at
            FROM sa_tool_idempotency WHERE owner_run_id = ? AND owner_tool_call_id = ?
            """;
    private static final String SELECT_CHECKPOINT = """
            SELECT run_id, config_fingerprint, agent_id, depth, next_step, messages_json,
                   pending_tool_calls_json, next_tool_index, usage_json, deadline, selected_skills_json
            FROM sa_run_checkpoints WHERE run_id = ?
            """;

    private final DataSource dataSource;
    private final ObjectMapper mapper;
    private volatile boolean storageDegraded;

    public JdbcSessionStore(DataSource dataSource, ObjectMapper mapper) {
        this(dataSource, mapper, true);
    }

    public JdbcSessionStore(DataSource dataSource, ObjectMapper mapper, boolean initializeSchema) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.mapper = Objects.requireNonNull(mapper, "mapper").copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        if (initializeSchema) {
            initializeSchema();
        }
    }

    @Override
    public Session createSession(Actor actor, String idempotencyKey) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Session existing = findSessionByIdempotency(connection, actor.tenantId(), idempotencyKey);
                if (existing != null) {
                    connection.commit();
                    return existing;
                }

                Session session = new Session(UUID.randomUUID().toString(), actor, Instant.now(), Map.of());
                insertSession(connection, session);
                if (idempotencyKey != null) {
                    insertSessionIdempotency(connection, actor.tenantId(), idempotencyKey, session.sessionId());
                }
                connection.commit();
                return session;
            } catch (SQLException error) {
                rollback(connection, error);
                if (idempotencyKey != null && isUniqueViolation(error)) {
                    connection.setAutoCommit(true);
                    Session existing = findSessionByIdempotency(connection, actor.tenantId(), idempotencyKey);
                    if (existing != null) {
                        return existing;
                    }
                }
                throw storageFailure("create session", error);
            } catch (RuntimeException error) {
                rollback(connection, error);
                throw error;
            }
        } catch (SQLException error) {
            throw storageFailure("create session", error);
        }
    }

    @Override
    public Optional<Session> getSession(String sessionId) {
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_SESSION)) {
                statement.setString(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(readSession(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<Session> listSessions(Actor actor) {
        String sql = """
                SELECT session_id, tenant_id, actor_json, created_at, metadata_json, archived_at
                FROM sa_sessions WHERE tenant_id = ? AND archived_at IS NULL
                ORDER BY created_at DESC, session_id
                """;
        return inTransaction(connection -> {
            List<Session> sessions = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, actor.tenantId());
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        sessions.add(readSession(rows));
                    }
                }
            }
            return List.copyOf(sessions);
        });
    }

    @Override
    public Run createRun(Run run) {
        String tenantId = run.request().actor().tenantId();
        String idempotencyKey = run.request().idempotencyKey();
        String requestJson = canonicalJson(run.request());
        String requestHash = hash(requestJson);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Run existing = findRunByIdempotency(connection, tenantId, idempotencyKey);
                if (existing != null) {
                    String existingHash = findRequestHash(connection, tenantId, idempotencyKey);
                    if (!requestHash.equals(existingHash)) {
                        throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                                "Idempotency key reused with a different request");
                    }
                    connection.commit();
                    return existing;
                }

                Session session = lockSession(connection, run.sessionId());
                if (session == null) {
                    throw new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found: " + run.sessionId());
                }
                if (session.isArchived()) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Session is archived");
                }
                if (run.parentRunId() != null) {
                    if (run.runId().equals(run.parentRunId())) {
                        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot be its own parent");
                    }
                    Run parent = lockRun(connection, run.parentRunId());
                    if (parent == null) {
                        throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND,
                                "Parent run not found: " + run.parentRunId());
                    }
                }
                insertRun(connection, run, requestJson);
                if (idempotencyKey != null) {
                    insertRunIdempotency(connection, tenantId, idempotencyKey, run.runId(), requestHash);
                }
                connection.commit();
                return run;
            } catch (SQLException error) {
                rollback(connection, error);
                if (isUniqueViolation(error)) {
                    if (idempotencyKey != null) {
                        connection.setAutoCommit(true);
                        Run existing = findRunByIdempotency(connection, tenantId, idempotencyKey);
                        if (existing != null) {
                            String existingHash = findRequestHash(connection, tenantId, idempotencyKey);
                            if (!requestHash.equals(existingHash)) {
                                throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                                        "Idempotency key reused with a different request");
                            }
                            return existing;
                        }
                    }
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run already exists: " + run.runId());
                }
                if (isForeignKeyViolation(error)) {
                    throw new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found: " + run.sessionId());
                }
                throw storageFailure("create run", error);
            } catch (RuntimeException error) {
                rollback(connection, error);
                throw error;
            }
        } catch (SQLException error) {
            throw storageFailure("create run", error);
        }
    }

    @Override
    public Optional<Run> getRun(String runId) {
        return inTransaction(connection -> Optional.ofNullable(readRun(connection, runId)));
    }

    @Override
    public Run updateRun(Run run, RunLease lease) {
        String sql = """
                UPDATE sa_runs
                SET status = ?, updated_at = ?, error_json = ?
                WHERE run_id = ? AND sequence = ? AND status = ?
                """;
        return inTransaction(connection -> {
            Run current = lockRun(connection, run.runId());
            if (lease != null) {
                verifyActiveLease(connection, run.runId(), lease, current);
            }
            if (current == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId());
            }
            if (isTerminal(current.status())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + run.runId());
            }
            if (current.status() == RunStatus.CANCEL_REQUESTED && run.status() != RunStatus.CANCEL_REQUESTED
                    && run.status() != RunStatus.CANCELLED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cancellation is pending: " + run.runId());
            }
            if (current.sequence() != run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, run.status().name());
                statement.setString(2, run.updatedAt().toString());
                statement.setString(3, errorJson(run.error()));
                statement.setString(4, run.runId());
                statement.setLong(5, run.sequence());
                statement.setString(6, current.status().name());
                if (statement.executeUpdate() == 1) {
                    return run;
                }
            }
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run state conflict: " + run.runId());
        });
    }

    @Override
    public boolean supportsRunLeases() { return true; }

    @Override
    public Optional<RunLease> acquireRunLease(String runId, String ownerId, Duration ttl) {
        if (!validRunId(runId) || !validOwner(ownerId) || !validTtl(ttl)) {
            return Optional.empty();
        }
        return inTransaction(connection -> {
            Run run = lockRun(connection, runId);
            RunLease existing = lockLease(connection, runId);
            Instant now = Instant.now();
            if (run == null || isTerminal(run.status())) {
                return Optional.empty();
            }
            if (existing != null && existing.expiresAt().isAfter(now)) {
                return Optional.empty();
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return Optional.empty();
            }
            long token = nextFencingToken(connection, runId);
            RunLease lease = new RunLease(runId, ownerId, token, expiresAt);
            if (existing == null) {
                insertLease(connection, lease);
            } else {
                updateLease(connection, lease, existing);
            }
            return Optional.of(lease);
        });
    }

    @Override
    public Optional<RunLease> renewRunLease(RunLease lease, Duration ttl) {
        if (!validLease(lease) || !validTtl(ttl)) {
            return Optional.empty();
        }
        return inTransaction(connection -> {
            Run run = lockRun(connection, lease.runId());
            if (run == null || isTerminal(run.status())) {
                return Optional.empty();
            }
            RunLease current = lockLease(connection, lease.runId());
            Instant now = Instant.now();
            if (!matches(current, lease) || !current.expiresAt().isAfter(now)) {
                return Optional.empty();
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return Optional.empty();
            }
            RunLease renewed = new RunLease(lease.runId(), lease.ownerId(), nextFencingToken(connection, lease.runId()),
                    expiresAt);
            updateLease(connection, renewed, current);
            return Optional.of(renewed);
        });
    }

    @Override
    public void releaseRunLease(RunLease lease) {
        if (!validLease(lease)) {
            return;
        }
        inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    DELETE FROM sa_run_leases
                    WHERE run_id = ? AND owner_id = ? AND fencing_token = ?
                    """)) {
                statement.setString(1, lease.runId());
                statement.setString(2, lease.ownerId());
                statement.setLong(3, lease.fencingToken());
                statement.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public boolean supportsResourceWriteCoordination() { return true; }

    @Override
    public Optional<ResourceWriteLock> tryAcquireResourceWrite(String tenantId, String resourceType,
                                                              String resourceId, String ownerId,
                                                              Duration ttl) {
        if (!validResourceIdentifier(tenantId) || !validResourceIdentifier(resourceType)
                || !validResourceIdentifier(resourceId) || !validResourceIdentifier(ownerId)
                || !validTtl(ttl)) {
            return Optional.empty();
        }
        for (int attempt = 0; attempt < MAX_RESOURCE_WRITE_GATE_INSERT_ATTEMPTS; attempt++) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    ensureStorageHealthy(connection);
                    lockRetentionGate(connection);
                    Long gateVersion = lockResourceWriteGate(connection, tenantId);
                    if (gateVersion == null) {
                        try {
                            insertResourceWriteGate(connection, tenantId);
                        } catch (SQLException error) {
                            if (!isUniqueViolation(error)) {
                                throw error;
                            }
                            rollback(connection, error);
                            if (attempt + 1 < MAX_RESOURCE_WRITE_GATE_INSERT_ATTEMPTS) {
                                continue;
                            }
                            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                                    "Concurrent resource write gate creation");
                        }
                        gateVersion = lockResourceWriteGate(connection, tenantId);
                        if (gateVersion == null) {
                            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                                    "Resource write gate disappeared: " + tenantId);
                        }
                    }

                    Instant now = Instant.now();
                    Instant expiresAt;
                    try {
                        expiresAt = now.plus(ttl);
                    } catch (ArithmeticException ignored) {
                        connection.commit();
                        return Optional.empty();
                    }
                    for (ResourceWriteLock current : findResourceWriteLocks(connection, tenantId)) {
                        if (!current.expiresAt().isAfter(now)) {
                            if (deleteResourceWriteLock(connection, current) != 1) {
                                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                                        "Expired resource write lock disappeared: " + tenantId);
                            }
                        } else if (resourceWritesConflict(current, resourceType, resourceId)) {
                            connection.commit();
                            return Optional.empty();
                        }
                    }

                    long fencingToken;
                    try {
                        fencingToken = Math.incrementExact(gateVersion);
                    } catch (ArithmeticException error) {
                        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                                "Resource write fencing token exhausted: " + tenantId);
                    }
                    ResourceWriteLock acquired = new ResourceWriteLock(tenantId, resourceType, resourceId,
                            ownerId, fencingToken, expiresAt);
                    insertResourceWriteLock(connection, acquired);
                    try (PreparedStatement statement = connection.prepareStatement("""
                            UPDATE sa_resource_write_gates SET version = ?
                            WHERE tenant_id = ? AND version = ?
                            """)) {
                        statement.setLong(1, fencingToken);
                        statement.setString(2, tenantId);
                        statement.setLong(3, gateVersion);
                        if (statement.executeUpdate() != 1) {
                            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                                    "Resource write gate version conflict: " + tenantId);
                        }
                    }
                    connection.commit();
                    return Optional.of(acquired);
                } catch (SQLException error) {
                    rollback(connection, error);
                    if (isAvailabilityFailure(error)) {
                        storageDegraded = true;
                        markStorageDegraded();
                    }
                    throw storageFailure("acquire resource write", error);
                } catch (RuntimeException error) {
                    rollback(connection, error);
                    if (error instanceof SuperAgentException agentError
                            && agentError.getCode() == ErrorCode.SESSION_STORE_UNAVAILABLE) {
                        markStorageDegraded();
                    }
                    throw error;
                }
            } catch (SQLException error) {
                storageDegraded = true;
                markStorageDegraded();
                throw storageFailure("acquire resource write", error);
            }
        }
        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Concurrent resource write gate creation");
    }

    @Override
    public boolean renewResourceWrite(ResourceWriteLock lock, Duration ttl) {
        if (!validResourceWriteLock(lock) || !validTtl(ttl)) {
            return false;
        }
        return inTransaction(connection -> {
            if (lockResourceWriteGate(connection, lock.tenantId()) == null) {
                return false;
            }
            ResourceWriteLock current = findResourceWriteLock(connection, lock).orElse(null);
            Instant now = Instant.now();
            if (!matches(current, lock) || !current.expiresAt().isAfter(now)) {
                return false;
            }
            Instant expiresAt;
            try {
                expiresAt = now.plus(ttl);
            } catch (ArithmeticException ignored) {
                return false;
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE sa_resource_write_locks SET expires_at = ?
                    WHERE tenant_id = ? AND resource_type = ? AND resource_id = ?
                      AND owner_id = ? AND fencing_token = ? AND expires_at = ?
                    """)) {
                statement.setString(1, expiresAt.toString());
                bindResourceWriteKey(statement, lock, 2);
                statement.setString(5, lock.ownerId());
                statement.setLong(6, lock.fencingToken());
                statement.setString(7, current.expiresAt().toString());
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public boolean releaseResourceWrite(ResourceWriteLock lock) {
        if (!validResourceWriteLock(lock)) {
            return false;
        }
        return inTransaction(connection -> {
            Long gateVersion = lockResourceWriteGate(connection, lock.tenantId());
            if (gateVersion == null) {
                return false;
            }
            if (deleteResourceWriteLock(connection, lock) == 1) {
                return true;
            }
            Instant now = Instant.now();
            for (ResourceWriteLock active : findResourceWriteLocks(connection, lock.tenantId())) {
                if (active.expiresAt().isAfter(now)
                        && resourceWritesConflict(active, lock.resourceType(), lock.resourceId())) {
                    return false;
                }
            }
            return lock.fencingToken() <= gateVersion;
        });
    }

    @Override
    public Run requestRunCancellation(String runId, String reason) {
        return requestRunCancellation(runId, reason, new AuditRedactor(null));
    }

    @Override
    public Run requestRunCancellation(String runId, String reason, AuditRedactor redactor) {
        return inTransaction(connection -> {
            RunPair pair = lockRunWithParent(connection, runId);
            Run run = pair.run();
            if (run == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            }
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN
                    || run.status() == RunStatus.CANCEL_REQUESTED) {
                return run;
            }
            List<Approval> pending = lockPendingApprovals(connection, runId);
            if (pending.size() > Long.MAX_VALUE - 1 - run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            List<EventDraft> drafts = new ArrayList<>();
            drafts.add(new EventDraft("run.cancel_requested", runId,
                    redactor.redactMap(Map.of("reason", cancellationReason(reason)))));
            Map<String, Approval> expired = new LinkedHashMap<>();
            for (Approval approval : pending) {
                Approval decision = withApprovalStatus(approval, Approval.ApprovalStatus.EXPIRED, "Run cancelled");
                drafts.add(ApprovalManager.decisionDraft(decision, redactor));
                expired.put(approval.approvalId(), decision);
            }
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, drafts);
            if (mirror != null && pair.parent().sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + mirror.runId());
            }
            for (Map.Entry<String, Approval> entry : expired.entrySet()) {
                compareAndUpdateApproval(connection, entry.getKey(), Approval.ApprovalStatus.PENDING, entry.getValue());
            }
            Run current = run;
            for (EventDraft draft : drafts) {
                AgentEvent event = appendEventRow(connection, current, draft.type(), draft.traceId(), draft.payload());
                current = withSequence(current, event);
            }
            if (mirror != null) {
                Run parent = pair.parent();
                for (EventDraft draft : mirror.drafts()) {
                    AgentEvent event = appendEventRow(connection, parent, draft.type(), draft.traceId(), draft.payload());
                    parent = withSequence(parent, event);
                }
            }
            updateRunStatus(connection, current, RunStatus.CANCEL_REQUESTED, current.sequence(), current.updatedAt(), null);
            return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), RunStatus.CANCEL_REQUESTED,
                    run.request(), run.configFingerprint(), current.sequence(), run.createdAt(), current.updatedAt(), null);
        });
    }

    @Override
    public List<Run> listRuns(String sessionId) {
        String sql = """
                SELECT run_id, session_id, parent_run_id, agent_id, status, request_json,
                       config_fingerprint, sequence, created_at, updated_at, error_json
                FROM sa_runs WHERE session_id = ? ORDER BY created_at, run_id
                """;
        return inTransaction(connection -> {
            List<Run> runs = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        runs.add(readRun(rows));
                    }
                }
            }
            return List.copyOf(runs);
        });
    }

    @Override
    public AgentEvent appendEvent(String runId, String type, String traceId, Map<String, Object> payload,
                                   RunLease lease) {
        return inTransaction(connection -> {
            Run run = lockRun(connection, runId);
            if (lease != null) {
                verifyActiveLease(connection, runId, lease, run);
            }
            if (run == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            }
            return appendEventRow(connection, run, type, traceId, payload);
        });
    }

    @Override
    public boolean supportsAtomicEventMirroring() { return true; }

    @Override
    public AgentEvent appendEventWithMirror(String runId, String type, String traceId, Map<String, Object> payload,
                                            EventMirror mirror, RunLease lease, RunLease mirrorLease) {
        if (runId.equals(mirror.runId())) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "An event cannot mirror itself");
        }
        return inTransaction(connection -> {
            Run run;
            Run mirrorRun;
            if (runId.compareTo(mirror.runId()) <= 0) {
                run = lockRun(connection, runId);
                mirrorRun = lockRun(connection, mirror.runId());
            } else {
                mirrorRun = lockRun(connection, mirror.runId());
                run = lockRun(connection, runId);
            }
            if (lease != null) verifyActiveLease(connection, runId, lease, run);
            if (mirrorLease != null) verifyActiveLease(connection, mirror.runId(), mirrorLease, mirrorRun);
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            if (mirrorRun == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            if (run.sequence() == Long.MAX_VALUE || mirrorRun.sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            AgentEvent event = appendEventRow(connection, run, type, traceId, payload);
            Run mirrorCurrent = mirrorRun;
            for (EventDraft draft : mirror.drafts()) {
                AgentEvent mirrored = appendEventRow(connection, mirrorCurrent, draft.type(), draft.traceId(), draft.payload());
                mirrorCurrent = withSequence(mirrorCurrent, mirrored);
            }
            return event;
        });
    }

    private AgentEvent appendEventRow(Connection connection, Run run, String type, String traceId,
                                      Map<String, Object> payload) throws SQLException {
        if (run.sequence() == Long.MAX_VALUE) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
        }
        long sequence = run.sequence() + 1;
        Instant timestamp = Instant.now();
        AgentEvent event = newEvent(run, sequence, type, traceId, payload);
        insertEvent(connection, event);
        String updateRun = """
                UPDATE sa_runs SET sequence = ?, updated_at = ?
                WHERE run_id = ? AND sequence = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(updateRun)) {
            statement.setLong(1, sequence);
            statement.setString(2, timestamp.toString());
            statement.setString(3, run.runId());
            statement.setLong(4, run.sequence());
            if (statement.executeUpdate() != 1) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            }
        }
        return event;
    }

    private Run withSequence(Run run, AgentEvent event) {
        return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), run.status(),
                run.request(), run.configFingerprint(), event.sequence(), run.createdAt(), event.timestamp(), run.error());
    }

    @Override
    public boolean supportsAtomicRunEvents() { return true; }

    @Override
    public Run saveRunAndEvents(Run run, List<EventDraft> drafts, RunLease lease) {
        return inTransaction(connection -> {
            Run current = lockRun(connection, run.runId());
            if (lease != null) verifyActiveLease(connection, run.runId(), lease, current);
            if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId());
            if (isTerminal(current.status())) return current;
            if (current.sequence() != run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            }
            if (drafts.size() > Long.MAX_VALUE - current.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
            }
            long sequence = current.sequence();
            Instant timestamp = Instant.now();
            for (EventDraft draft : drafts) {
                AgentEvent event = newEvent(current, ++sequence, draft.type(), draft.traceId(), draft.payload());
                insertEvent(connection, event);
                timestamp = event.timestamp();
            }
            String sql = """
                    UPDATE sa_runs SET status = ?, sequence = ?, updated_at = ?, error_json = ?
                    WHERE run_id = ? AND sequence = ? AND status = ?
                    """;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, run.status().name());
                statement.setLong(2, sequence);
                statement.setString(3, timestamp.toString());
                statement.setString(4, errorJson(run.error()));
                statement.setString(5, run.runId());
                statement.setLong(6, current.sequence());
                statement.setString(7, current.status().name());
                if (statement.executeUpdate() != 1) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run state conflict: " + run.runId());
                }
            }
            return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), run.status(),
                    run.request(), run.configFingerprint(), sequence, run.createdAt(), timestamp, run.error());
        });
    }

    @Override
    public Run saveRunAndEventsWithMirror(Run run, List<EventDraft> drafts, EventMirror mirror,
                                          RunLease lease, RunLease mirrorLease) {
        if (run.runId().equals(mirror.runId())) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run events cannot mirror themselves");
        }
        return inTransaction(connection -> {
            Run current;
            Run mirrorRun;
            if (run.runId().compareTo(mirror.runId()) <= 0) {
                current = lockRun(connection, run.runId());
                mirrorRun = lockRun(connection, mirror.runId());
            } else {
                mirrorRun = lockRun(connection, mirror.runId());
                current = lockRun(connection, run.runId());
            }
            if (lease != null) verifyActiveLease(connection, run.runId(), lease, current);
            if (mirrorLease != null) verifyActiveLease(connection, mirror.runId(), mirrorLease, mirrorRun);
            if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId());
            if (mirrorRun == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + mirror.runId());
            if (isTerminal(current.status())) return current;
            if (current.sequence() != run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + run.runId());
            }
            if (drafts.size() > Long.MAX_VALUE - current.sequence()
                    || mirror.drafts().size() > Long.MAX_VALUE - mirrorRun.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + run.runId());
            }
            long sequence = current.sequence();
            long mirrorSequence = mirrorRun.sequence();
            Instant timestamp = Instant.now();
            Instant mirrorTimestamp = Instant.now();
            for (EventDraft draft : drafts) {
                AgentEvent event = newEvent(current, ++sequence, draft.type(), draft.traceId(), draft.payload());
                insertEvent(connection, event);
                timestamp = event.timestamp();
            }
            for (EventDraft draft : mirror.drafts()) {
                AgentEvent event = newEvent(mirrorRun, ++mirrorSequence, draft.type(), draft.traceId(), draft.payload());
                insertEvent(connection, event);
                mirrorTimestamp = event.timestamp();
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE sa_runs SET sequence = ?, updated_at = ? WHERE run_id = ? AND sequence = ?
                    """)) {
                statement.setLong(1, mirrorSequence);
                statement.setString(2, mirrorTimestamp.toString());
                statement.setString(3, mirrorRun.runId());
                statement.setLong(4, mirrorRun.sequence());
                if (statement.executeUpdate() != 1) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence conflict: " + mirrorRun.runId());
                }
            }
            String sql = """
                    UPDATE sa_runs SET status = ?, sequence = ?, updated_at = ?, error_json = ?
                    WHERE run_id = ? AND sequence = ? AND status = ?
                    """;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, run.status().name());
                statement.setLong(2, sequence);
                statement.setString(3, timestamp.toString());
                statement.setString(4, errorJson(run.error()));
                statement.setString(5, run.runId());
                statement.setLong(6, current.sequence());
                statement.setString(7, current.status().name());
                if (statement.executeUpdate() != 1) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run state conflict: " + run.runId());
                }
            }
            return new Run(run.runId(), run.sessionId(), run.parentRunId(), run.agentId(), run.status(),
                    run.request(), run.configFingerprint(), sequence, run.createdAt(), timestamp, run.error());
        });
    }

    @Override
    public List<AgentEvent> eventsAfter(String runId, long after) {
        String sql = """
                SELECT event_id, run_id, schema_version, sequence, event_type, event_timestamp, trace_id, payload_json,
                       session_id, agent_id, parent_run_id, child_run_id, parent_tool_call_id, payload_hash
                FROM sa_events WHERE run_id = ? AND sequence > ? ORDER BY sequence
                """;
        return inTransaction(connection -> {
            List<AgentEvent> events = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, runId);
                statement.setLong(2, after);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        events.add(readEvent(rows));
                    }
                }
            }
            return List.copyOf(events);
        });
    }

    @Override
    public Approval createApproval(Approval approval) {
        return inTransaction(connection -> {
            Run run = lockRun(connection, approval.runId());
            requireApprovalCreation(run, approval);
            if (approvalExists(connection, approval.approvalId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval already exists: " + approval.approvalId());
            }
            insertApproval(connection, approval);
            return approval;
        });
    }

    @Override
    public Approval createApprovalWithEvent(Approval approval, EventDraft requestEvent) {
        ApprovalManager.validateRequestEvent(approval, requestEvent);
        return inTransaction(connection -> {
            RunPair pair = lockRunWithParent(connection, approval.runId());
            Run run = pair.run();
            requireApprovalCreation(run, approval);
            if (approvalExists(connection, approval.approvalId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval already exists: " + approval.approvalId());
            }
            insertApproval(connection, approval);
            appendEventRow(connection, run, requestEvent.type(), requestEvent.traceId(), requestEvent.payload());
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, List.of(requestEvent));
            if (mirror != null) {
                Run parent = pair.parent();
                for (EventDraft draft : mirror.drafts()) {
                    AgentEvent event = appendEventRow(connection, parent, draft.type(), draft.traceId(), draft.payload());
                    parent = withSequence(parent, event);
                }
            }
            return approval;
        });
    }

    private void requireApprovalCreation(Run run, Approval approval) {
        if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + approval.runId());
        if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN
                || run.status() == RunStatus.CANCEL_REQUESTED) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot create an approval: " + approval.runId());
        }
    }

    private void insertApproval(Connection connection, Approval approval) throws SQLException {
        String sql = """
                INSERT INTO sa_approvals
                    (approval_id, run_id, tool_call_id, tool_name, action_hash, status, expires_at, reason,
                     requested_by_json, agent_id, resource_type, resource_id, decided_by_json, decision_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindApproval(statement, approval);
            statement.executeUpdate();
        }
    }

    @Override
    public Optional<Approval> getApproval(String approvalId) {
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_APPROVAL)) {
                statement.setString(1, approvalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(readApproval(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Approval updateApproval(Approval approval) {
        String sql = """
                UPDATE sa_approvals
                SET run_id = ?, tool_call_id = ?, tool_name = ?, action_hash = ?, status = ?,
                    expires_at = ?, reason = ?, requested_by_json = ?, agent_id = ?, resource_type = ?,
                    resource_id = ?, decided_by_json = ?, decision_reason = ?
                WHERE approval_id = ?
                """;
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, approval.runId());
                statement.setString(2, approval.toolCallId());
                statement.setString(3, approval.toolName());
                statement.setString(4, approval.actionHash());
                statement.setString(5, approval.status().name());
                statement.setString(6, approval.expiresAt() == null ? null : approval.expiresAt().toString());
                statement.setString(7, approval.reason());
                statement.setString(8, approval.requestedBy() == null ? null : canonicalJson(approval.requestedBy()));
                statement.setString(9, approval.agentId());
                statement.setString(10, approval.resourceType());
                statement.setString(11, approval.resourceId());
                statement.setString(12, approval.decidedBy() == null ? null : canonicalJson(approval.decidedBy()));
                statement.setString(13, approval.decisionReason());
                statement.setString(14, approval.approvalId());
                if (statement.executeUpdate() == 1) {
                    return approval;
                }
            }
            throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approval.approvalId());
        });
    }

    @Override
    public Approval compareAndUpdateApproval(String approvalId, Approval.ApprovalStatus expected, Approval updated) {
        return inTransaction(connection -> compareAndUpdateApproval(connection, approvalId, expected, updated));
    }

    private Approval compareAndUpdateApproval(Connection connection, String approvalId,
                                               Approval.ApprovalStatus expected, Approval updated) throws SQLException {
        String sql = """
                UPDATE sa_approvals
                SET run_id = ?, tool_call_id = ?, tool_name = ?, action_hash = ?, status = ?,
                    expires_at = ?, reason = ?, requested_by_json = ?, agent_id = ?, resource_type = ?,
                    resource_id = ?, decided_by_json = ?, decision_reason = ?
                WHERE approval_id = ? AND status = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, updated.runId());
            statement.setString(2, updated.toolCallId());
            statement.setString(3, updated.toolName());
            statement.setString(4, updated.actionHash());
            statement.setString(5, updated.status().name());
            statement.setString(6, updated.expiresAt() == null ? null : updated.expiresAt().toString());
            statement.setString(7, updated.reason());
            statement.setString(8, updated.requestedBy() == null ? null : canonicalJson(updated.requestedBy()));
            statement.setString(9, updated.agentId());
            statement.setString(10, updated.resourceType());
            statement.setString(11, updated.resourceId());
            statement.setString(12, updated.decidedBy() == null ? null : canonicalJson(updated.decidedBy()));
            statement.setString(13, updated.decisionReason());
            statement.setString(14, approvalId);
            statement.setString(15, expected.name());
            if (statement.executeUpdate() == 1) return updated;
        }
        if (!approvalExists(connection, approvalId)) {
            throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
        }
        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval state conflict: " + approvalId);
    }

    @Override
    public boolean supportsAtomicApprovalLifecycle() { return true; }

    @Override
    public Approval compareAndUpdateApprovalWithEvent(String approvalId, Approval.ApprovalStatus expected,
                                                       Approval updated, EventDraft decisionEvent) {
        ApprovalManager.validateDecisionEvent(updated, decisionEvent);
        return inTransaction(connection -> {
            RunPair pair = lockRunWithParent(connection, updated.runId());
            Run run = pair.run();
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + updated.runId());
            if (run.status() != RunStatus.WAITING_APPROVAL) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is not waiting for approval: " + run.runId());
            }
            Approval current = lockApproval(connection, approvalId);
            if (current == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
            if (!current.runId().equals(updated.runId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval run mismatch: " + approvalId);
            }
            if (current.status() != expected) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval state conflict: " + approvalId);
            }
            Approval decided = compareAndUpdateApproval(connection, approvalId, expected, updated);
            AgentEvent event = appendEventRow(connection, run, decisionEvent.type(), decisionEvent.traceId(), decisionEvent.payload());
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, List.of(decisionEvent));
            if (mirror != null) {
                Run parent = pair.parent();
                for (EventDraft draft : mirror.drafts()) {
                    AgentEvent mirrored = appendEventRow(connection, parent, draft.type(), draft.traceId(), draft.payload());
                    parent = withSequence(parent, mirrored);
                }
            }
            if (!hasPendingApproval(connection, run.runId())) {
                updateRunStatus(connection, withSequence(run, event), RunStatus.RUNNING, event.sequence(), event.timestamp());
            }
            return decided;
        });
    }

    @Override
    public Approval consumeApproval(String approvalId, String actionHash) {
        return inTransaction(connection -> {
            Approval candidate;
            try (PreparedStatement statement = connection.prepareStatement(SELECT_APPROVAL)) {
                statement.setString(1, approvalId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
                    candidate = readApproval(rows);
                }
            }
            Run run = lockRun(connection, candidate.runId());
            Approval approval = lockApproval(connection, approvalId);
            if (approval == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId);
            if (!approval.actionHash().equals(actionHash)) {
                throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval action hash mismatch");
            }
            if (approval.status() == Approval.ApprovalStatus.CONSUMED) return approval;
            if (approval.status() != Approval.ApprovalStatus.APPROVED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Approval is not approved: " + approvalId);
            }
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval run not found: " + approval.runId());
            if (run.status() != RunStatus.WAITING_APPROVAL && run.status() != RunStatus.RUNNING) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot consume an approval: " + run.runId());
            }
            if (!Instant.now().isBefore(approval.expiresAt())) {
                throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval expired: " + approvalId);
            }
            return compareAndUpdateApproval(connection, approvalId, Approval.ApprovalStatus.APPROVED,
                    withApprovalStatus(approval, Approval.ApprovalStatus.CONSUMED, approval.decisionReason()));
        });
    }

    @Override
    public List<Approval> expireRunApprovals(String runId, String reason) {
        return expireRunApprovals(runId, reason, new AuditRedactor(null));
    }

    @Override
    public List<Approval> expireRunApprovals(String runId, String reason, AuditRedactor redactor) {
        return expireRunApprovals(runId, reason, redactor, null);
    }

    @Override
    public List<Approval> expireRunApprovals(String runId, String reason, AuditRedactor redactor, RunLease lease) {
        return inTransaction(connection -> {
            RunPair pair = lockRunWithParent(connection, runId);
            Run run = pair.run();
            if (run == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId);
            if (lease != null) verifyActiveLease(connection, runId, lease, run);
            List<Approval> pending = lockPendingApprovals(connection, runId);
            if (pending.isEmpty()) return List.of();
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot expire approvals: " + runId);
            }
            if (pending.size() > Long.MAX_VALUE - run.sequence()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + runId);
            }
            List<EventDraft> drafts = new ArrayList<>();
            List<Approval> expired = new ArrayList<>();
            for (Approval approval : pending) {
                Approval decision = withApprovalStatus(approval, Approval.ApprovalStatus.EXPIRED, reason);
                drafts.add(ApprovalManager.decisionDraft(decision, redactor));
                expired.add(decision);
            }
            SessionStore.EventMirror mirror = SessionStore.toolEventMirror(run, drafts);
            if (mirror != null && pair.parent().sequence() > Long.MAX_VALUE - mirror.drafts().size()) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run sequence exhausted: " + mirror.runId());
            }
            for (Approval approval : expired) {
                compareAndUpdateApproval(connection, approval.approvalId(), Approval.ApprovalStatus.PENDING, approval);
            }
            Run current = run;
            for (EventDraft draft : drafts) {
                AgentEvent event = appendEventRow(connection, current, draft.type(), draft.traceId(), draft.payload());
                current = withSequence(current, event);
            }
            if (mirror != null) {
                Run parent = pair.parent();
                for (EventDraft draft : mirror.drafts()) {
                    AgentEvent event = appendEventRow(connection, parent, draft.type(), draft.traceId(), draft.payload());
                    parent = withSequence(parent, event);
                }
            }
            if (run.status() == RunStatus.WAITING_APPROVAL) {
                updateRunStatus(connection, current, RunStatus.RUNNING, current.sequence(), current.updatedAt());
            }
            return expired;
        });
    }

    @Override
    public List<Approval> listApprovals(String runId) {
        String sql = """
                SELECT approval_id, run_id, tool_call_id, tool_name, action_hash, status, expires_at, reason,
                       requested_by_json, agent_id, resource_type, resource_id, decided_by_json, decision_reason
                FROM sa_approvals WHERE run_id = ? ORDER BY approval_id
                """;
        return inTransaction(connection -> {
            List<Approval> approvals = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        approvals.add(readApproval(rows));
                    }
                }
            }
            return List.copyOf(approvals);
        });
    }

    @Override
    public Optional<ToolExecution> getToolExecution(String runId, String toolCallId) {
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_TOOL_EXECUTION)) {
                statement.setString(1, runId);
                statement.setString(2, toolCallId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(readToolExecution(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, RunLease lease) {
        return saveToolExecution(execution, lease, null);
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, RunLease lease, Instant deadline) {
        return inTransaction(connection -> {
            Run run = lockRun(connection, execution.runId());
            if (run == null) {
                throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + execution.runId());
            }
            if (lease != null) {
                verifyActiveLease(connection, execution.runId(), lease, run);
                if (isTerminal(run.status())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
                }
            }
            ToolExecution current = findToolExecution(connection, execution.runId(), execution.toolCallId())
                    .orElse(null);
            admitToolDispatch(connection, run, lease, execution, current);
            String resultJson = canonicalResultJson(execution.resultJson());
            int updated = updateToolExecution(connection, UPDATE_TOOL_EXECUTION, execution, resultJson);
            if (updated == 0) {
                try (PreparedStatement statement = connection.prepareStatement(INSERT_TOOL_EXECUTION)) {
                    bindToolExecution(statement, execution, resultJson);
                    statement.executeUpdate();
                }
            }
            updateToolOutcome(connection, execution, lease, deadline);
            return execution;
        });
    }

    private static final String UPDATE_TOOL_EXECUTION = """
            UPDATE sa_tool_executions_v2
            SET run_id = ?, capability_id = ?, name = ?, arguments_json = ?, idempotency_key = ?,
                dispatch_phase = ?, status = ?, result_json = ?, created_at = ?, updated_at = ?
            WHERE run_id = ? AND tool_call_id = ?
            """;

    private static final String INSERT_TOOL_EXECUTION = """
            INSERT INTO sa_tool_executions_v2
                (run_id, tool_call_id, capability_id, name, arguments_json, idempotency_key,
                 dispatch_phase, status, result_json, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    @Override
    public List<ToolExecution> listToolExecutions(String runId) {
        String sql = """
                SELECT tool_call_id, run_id, capability_id, name, arguments_json, idempotency_key,
                       dispatch_phase, status, result_json, created_at, updated_at
                FROM sa_tool_executions_v2 WHERE run_id = ? ORDER BY created_at, tool_call_id
                """;
        return inTransaction(connection -> {
            List<ToolExecution> executions = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        executions.add(readToolExecution(rows));
                    }
                }
            }
            return List.copyOf(executions);
        });
    }

    @Override
    public boolean supportsBusinessIdempotency() { return true; }

    @Override
    public Optional<BusinessIdempotencyRecord> getBusinessIdempotency(ToolIdempotency idempotency) {
        return inTransaction(connection -> findToolIdempotency(connection, idempotency, false));
    }

    @Override
    public Optional<BusinessIdempotencyRecord> getBusinessIdempotencyByOwner(String runId, String toolCallId) {
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_TOOL_IDEMPOTENCY_BY_OWNER)) {
                statement.setString(1, runId);
                statement.setString(2, toolCallId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(readToolIdempotency(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public ToolIdempotencyReservation reserveToolExecution(ToolExecution execution, ToolIdempotency idempotency,
                                                              RunLease lease) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    Run run = lockRun(connection, execution.runId());
                    verifyActiveLease(connection, execution.runId(), lease, run);
                    if (isTerminal(run.status())) {
                        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
                    }
                    BusinessIdempotencyRecord existing = findToolIdempotency(connection, idempotency, true)
                            .orElse(null);
                    if (existing != null) {
                        requireMatchingRequest(existing, idempotency);
                        ToolExecution saved = execution;
                        if (isTerminal(existing.status())) {
                            saved = replayExecution(execution, existing);
                            saveToolExecutionRow(connection, saved);
                            connection.commit();
                            return new ToolIdempotencyReservation(saved, existing, false);
                        }
                        ToolExecution current = findToolExecution(connection, execution.runId(), execution.toolCallId())
                                .orElse(null);
                        boolean retryIntent = execution.runId().equals(existing.ownerRunId())
                                && execution.toolCallId().equals(existing.ownerToolCallId()) && current != null
                                && current.dispatchPhase() == ToolExecution.DispatchPhase.INTENT_PERSISTED
                                && current.status() == ToolExecution.ExecutionStatus.PENDING;
                        connection.commit();
                        return new ToolIdempotencyReservation(execution, existing, retryIntent);
                    }
                    Instant now = Instant.now();
                    BusinessIdempotencyRecord reserved = new BusinessIdempotencyRecord(
                            idempotency.tenantId(), idempotency.capabilityId(), idempotency.idempotencyScopeHash(),
                            idempotency.businessKey(), idempotency.requestHash(), BusinessIdempotencyRecord.Status.IN_PROGRESS,
                            null, execution.runId(), execution.toolCallId(), now, now, now.plus(idempotency.retention()));
                    insertToolIdempotency(connection, reserved);
                    saveToolExecutionRow(connection, execution);
                    connection.commit();
                    return new ToolIdempotencyReservation(execution, reserved, true);
                } catch (SQLException error) {
                    rollback(connection, error);
                    if (isUniqueViolation(error) && attempt == 0) continue;
                    if (isForeignKeyViolation(error)) {
                        throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + execution.runId());
                    }
                    throw storageFailure("reserve tool execution", error);
                } catch (RuntimeException error) {
                    rollback(connection, error);
                    throw error;
                }
            } catch (SQLException error) {
                throw storageFailure("reserve tool execution", error);
            }
        }
        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Concurrent tool idempotency reservation");
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency, RunLease lease) {
        return saveToolExecution(execution, idempotency, lease, null);
    }

    @Override
    public ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency,
                                            RunLease lease, Instant deadline) {
        String sql = """
                UPDATE sa_tool_idempotency
                SET status = ?, result_json = ?, updated_at = ?
                WHERE tenant_id = ? AND capability_id = ? AND idempotency_scope_hash = ? AND business_key = ?
                """;
        return inTransaction(connection -> {
            Run run = lockRun(connection, execution.runId());
            verifyActiveLease(connection, execution.runId(), lease, run);
            if (isTerminal(run.status())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
            }
            BusinessIdempotencyRecord existing = findToolIdempotency(connection, idempotency, true)
                    .orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                            "Tool idempotency reservation is missing"));
            requireMatchingRequest(existing, idempotency);
            if (!execution.runId().equals(existing.ownerRunId())
                    || !execution.toolCallId().equals(existing.ownerToolCallId())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Tool idempotency record belongs to another call");
            }
            ToolExecution current = findToolExecution(connection, execution.runId(), execution.toolCallId())
                    .orElse(null);
            admitToolDispatch(connection, run, lease, execution, current);
            saveToolExecutionRow(connection, execution);
            BusinessIdempotencyRecord.Status status = idempotencyStatus(execution);
            String resultJson = status == BusinessIdempotencyRecord.Status.IN_PROGRESS
                    ? null : canonicalResultJson(execution.resultJson());
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, status.name());
                statement.setString(2, resultJson);
                statement.setString(3, Instant.now().toString());
                bindToolIdempotencyKey(statement, idempotency, 4);
                if (statement.executeUpdate() != 1) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Tool idempotency record disappeared");
                }
            }
            updateToolOutcome(connection, execution, lease, deadline);
            return execution;
        });
    }

    @Override
    public boolean supportsToolOutcomeOutbox() { return true; }

    @Override
    public Optional<ToolOutcomeRecord> getToolOutcome(String runId, String toolCallId) {
        return inTransaction(connection -> findToolOutcome(connection, runId, toolCallId, false));
    }

    @Override
    public List<ToolOutcomeRecord> listPendingToolOutcomes(int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("Tool outcome limit must be between 1 and 1000");
        }
        return inTransaction(connection -> {
            List<ToolOutcomeRecord> outcomes = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT run_id, session_id, tool_call_id, capability_id, name, idempotency_key,
                           request_hash, fencing_token, deadline, status, result_json, created_at, updated_at
                    FROM sa_tool_outcomes
                    WHERE status = 'PENDING'
                    ORDER BY deadline, created_at, run_id, tool_call_id
                    """)) {
                statement.setMaxRows(limit);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        outcomes.add(readToolOutcome(rows));
                    }
                }
            }
            return List.copyOf(outcomes);
        });
    }

    @Override
    public ToolExecution reconcileToolExecution(ToolExecution execution, String expectedRequestHash,
                                                 RunLease lease) {
        return inTransaction(connection -> {
            Run run = lockRun(connection, execution.runId());
            verifyActiveLease(connection, execution.runId(), lease, run);
            if (isTerminal(run.status())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + execution.runId());
            }
            ToolOutcomeRecord outcome = findToolOutcome(connection, execution.runId(), execution.toolCallId(), true)
                    .orElseThrow(() -> new SuperAgentException(ErrorCode.TOOL_NOT_FOUND,
                            "Tool outcome not found: " + execution.toolCallId()));
            if (!outcome.requestHash().equals(expectedRequestHash)) {
                throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                        "Tool outcome request does not match the dispatched request");
            }
            ToolExecution saved = findToolExecution(connection, execution.runId(), execution.toolCallId(), true)
                    .orElseThrow(() -> new SuperAgentException(ErrorCode.TOOL_NOT_FOUND,
                            "Tool execution not found: " + execution.toolCallId()));
            String resultJson = canonicalResultJson(execution.resultJson());
            if (saved.dispatchPhase() == ToolExecution.DispatchPhase.RESULT_PERSISTED) {
                if (outcome.status() != ToolOutcomeRecord.Status.RESOLVED
                        || !Objects.equals(canonicalResultJson(saved.resultJson()), resultJson)
                        || saved.status() != execution.status()) {
                    throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                            "Tool outcome was already reconciled with a different result");
                }
                return saved;
            }
            if (outcome.status() != ToolOutcomeRecord.Status.PENDING
                    || saved.dispatchPhase() != ToolExecution.DispatchPhase.DISPATCH_STARTED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                        "Tool execution is not awaiting reconciliation: " + execution.toolCallId());
            }
            if (execution.dispatchPhase() != ToolExecution.DispatchPhase.RESULT_PERSISTED
                    || execution.status() != ToolExecution.ExecutionStatus.SUCCEEDED
                    && execution.status() != ToolExecution.ExecutionStatus.FAILED) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                        "Reconciled tool execution must contain a persisted result");
            }
            Instant now = Instant.now();
            ToolExecution reconciled = new ToolExecution(saved.toolCallId(), saved.runId(), saved.capabilityId(),
                    saved.name(), saved.arguments(), saved.idempotencyKey(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                    execution.status(), resultJson, saved.createdAt(), now);
            updateToolExecution(connection, UPDATE_TOOL_EXECUTION, reconciled, resultJson);
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE sa_tool_outcomes
                    SET status = 'RESOLVED', result_json = ?, updated_at = ?
                    WHERE run_id = ? AND tool_call_id = ? AND status = 'PENDING'
                    """)) {
                statement.setString(1, resultJson);
                statement.setString(2, now.toString());
                statement.setString(3, execution.runId());
                statement.setString(4, execution.toolCallId());
                if (statement.executeUpdate() != 1) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                            "Concurrent tool outcome reconciliation");
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE sa_tool_idempotency
                    SET status = ?, result_json = ?, updated_at = ?
                    WHERE owner_run_id = ? AND owner_tool_call_id = ?
                    """)) {
                statement.setString(1, execution.status() == ToolExecution.ExecutionStatus.SUCCEEDED
                        ? BusinessIdempotencyRecord.Status.SUCCEEDED.name()
                        : BusinessIdempotencyRecord.Status.FAILED.name());
                statement.setString(2, resultJson);
                statement.setString(3, now.toString());
                statement.setString(4, execution.runId());
                statement.setString(5, execution.toolCallId());
                statement.executeUpdate();
            }
            return reconciled;
        });
    }

    @Override
    public boolean supportsRetention() { return true; }

    @Override
    public SessionRetention.Result runRetention(SessionRetention.Policy policy, Instant now, int batchSize) {
        if (policy == null || now == null) throw new IllegalArgumentException("Retention policy and time are required");
        SessionRetention.validateBatchSize(batchSize);
        return inTransaction(connection -> {
            lockRetentionGate(connection);
            int archived = archiveSessions(connection, policy, now, batchSize);
            int delivered = deleteRetentionRows(connection, """
                    SELECT d.event_id, d.consumer
                    FROM sa_event_deliveries d
                    JOIN sa_events e ON e.event_id = d.event_id
                    JOIN sa_runs r ON r.run_id = e.run_id
                    JOIN sa_sessions s ON s.session_id = r.session_id
                    WHERE s.archived_at IS NOT NULL AND d.status = 'DELIVERED'
                      AND d.delivered_at IS NOT NULL AND d.delivered_at <= ?
                      AND (d.lease_owner IS NULL OR d.lease_expires_at <= ?)
                    ORDER BY d.delivered_at, d.event_id, d.consumer
                    """, batchSize, List.of(now.minus(policy.deliveredRetention()).toString(), now.toString()),
                    (current, rows) -> delete(current, "DELETE FROM sa_event_deliveries WHERE event_id = ? AND consumer = ?",
                            rows.getString("event_id"), rows.getString("consumer")));
            int dead = deleteRetentionRows(connection, """
                    SELECT d.event_id, d.consumer
                    FROM sa_event_deliveries d
                    JOIN sa_events e ON e.event_id = d.event_id
                    JOIN sa_runs r ON r.run_id = e.run_id
                    JOIN sa_sessions s ON s.session_id = r.session_id
                    WHERE s.archived_at IS NOT NULL AND d.status = 'DEAD'
                      AND d.updated_at IS NOT NULL AND d.updated_at <= ?
                      AND (d.lease_owner IS NULL OR d.lease_expires_at <= ?)
                    ORDER BY d.updated_at, d.event_id, d.consumer
                    """, batchSize, List.of(now.minus(policy.deadLetterRetention()).toString(), now.toString()),
                    (current, rows) -> delete(current, "DELETE FROM sa_event_deliveries WHERE event_id = ? AND consumer = ?",
                            rows.getString("event_id"), rows.getString("consumer")));
            int inbox = deleteRetentionRows(connection, """
                    SELECT i.event_id, i.consumer
                    FROM sa_event_inbox i
                    JOIN sa_events e ON e.event_id = i.event_id
                    JOIN sa_runs r ON r.run_id = e.run_id
                    JOIN sa_sessions s ON s.session_id = r.session_id
                    WHERE s.archived_at IS NOT NULL AND i.processed_at <= ?
                    ORDER BY i.processed_at, i.event_id, i.consumer
                    """, batchSize, List.of(now.minus(policy.inboxRetention()).toString()),
                    (current, rows) -> delete(current, "DELETE FROM sa_event_inbox WHERE event_id = ? AND consumer = ?",
                            rows.getString("event_id"), rows.getString("consumer")));
            int outcomes = deleteRetentionRows(connection, """
                    SELECT o.run_id, o.tool_call_id
                    FROM sa_tool_outcomes o
                    JOIN sa_runs r ON r.run_id = o.run_id
                    JOIN sa_sessions s ON s.session_id = r.session_id
                    JOIN sa_tool_executions_v2 t ON t.run_id = o.run_id AND t.tool_call_id = o.tool_call_id
                    WHERE s.archived_at IS NOT NULL AND r.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                      AND o.status = 'RESOLVED' AND o.updated_at IS NOT NULL AND o.updated_at <= ?
                      AND t.dispatch_phase = 'RESULT_PERSISTED' AND t.status IN ('SUCCEEDED', 'FAILED')
                    ORDER BY o.updated_at, o.run_id, o.tool_call_id
                    """, batchSize, List.of(now.minus(policy.resolvedToolOutcomeRetention()).toString()),
                    (current, rows) -> delete(current, "DELETE FROM sa_tool_outcomes WHERE run_id = ? AND tool_call_id = ?",
                            rows.getString("run_id"), rows.getString("tool_call_id")));
            SessionRetention.Result purged = purgeSessions(connection, policy, now, batchSize);
            return new SessionRetention.Result(archived, purged.sessionsPurged(), delivered, dead, inbox,
                    purged.outboxRecordsDeleted(), outcomes);
        });
    }

    private int archiveSessions(Connection connection, SessionRetention.Policy policy, Instant now, int batchSize)
            throws SQLException {
        int archived = 0;
        Instant cutoff = now.minus(policy.archiveAfter());
        String sql = """
                SELECT s.session_id
                FROM sa_sessions s
                WHERE s.archived_at IS NULL AND s.created_at <= ?
                  AND NOT EXISTS (
                      SELECT 1 FROM sa_runs r WHERE r.session_id = s.session_id
                        AND r.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM sa_resource_write_locks w WHERE w.expires_at > ?
                  )
                ORDER BY s.created_at, s.session_id
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setFetchSize(batchSize);
            statement.setString(1, cutoff.toString());
            statement.setString(2, now.toString());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next() && archived < batchSize) {
                    Session session = lockSession(connection, rows.getString("session_id"));
                    if (session == null || session.isArchived() || session.createdAt().isAfter(cutoff)) continue;
                    if (hasActiveResourceWrite(connection, now)
                            || !retentionGraphSafe(connection, session.sessionId(), cutoff, now, policy, false)) continue;
                    try (PreparedStatement update = connection.prepareStatement("""
                            UPDATE sa_sessions SET archived_at = ?
                            WHERE session_id = ? AND archived_at IS NULL
                            """)) {
                        update.setString(1, now.toString());
                        update.setString(2, session.sessionId());
                        archived += update.executeUpdate();
                    }
                }
            }
        }
        return archived;
    }

    private SessionRetention.Result purgeSessions(Connection connection, SessionRetention.Policy policy,
                                                   Instant now, int batchSize) throws SQLException {
        int purged = 0;
        int outboxDeleted = 0;
        Instant cutoff = now.minus(policy.purgeAfter());
        String sql = """
                SELECT s.session_id
                FROM sa_sessions s
                WHERE s.archived_at IS NOT NULL AND s.archived_at <= ?
                  AND NOT EXISTS (
                      SELECT 1 FROM sa_runs r WHERE r.session_id = s.session_id
                        AND r.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM sa_resource_write_locks w WHERE w.expires_at > ?
                  )
                ORDER BY s.session_id
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setFetchSize(batchSize);
            statement.setString(1, cutoff.toString());
            statement.setString(2, now.toString());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next() && purged < batchSize) {
                    String candidate = rows.getString("session_id");
                    RetentionGraph graph = retentionGraph(connection, candidate);
                    if (!graph.complete() || graph.sessionIds().size() > batchSize - purged
                            || hasActiveResourceWrite(connection, now)) continue;
                    boolean safe = true;
                    for (String sessionId : graph.sessionIds()) {
                        Session session = lockSession(connection, sessionId);
                        safe &= session != null && session.isArchived() && !session.archivedAt().isAfter(cutoff);
                    }
                    List<String> runIds = graph.runIds().stream().sorted().toList();
                    for (String runId : runIds) {
                        if (lockRun(connection, runId) == null) {
                            safe = false;
                            continue;
                        }
                        lockApprovals(connection, runId);
                        Run run = readRun(connection, runId);
                        safe &= run != null && runRetentionSafe(connection, run, null, now, policy, true)
                                && runPurgeDataReady(connection, run, policy, now);
                    }
                    if (!safe) continue;
                    for (String runId : runIds) outboxDeleted += purgeRun(connection, runId);
                    for (String sessionId : graph.sessionIds()) {
                        delete(connection, "DELETE FROM sa_session_idempotency WHERE session_id = ?", sessionId);
                        delete(connection, "DELETE FROM sa_sessions WHERE session_id = ?", sessionId);
                    }
                    purged += graph.sessionIds().size();
                }
            }
        }
        return new SessionRetention.Result(0, purged, 0, 0, 0, outboxDeleted, 0);
    }

    private boolean retentionGraphSafe(Connection connection, String sessionId, Instant activityCutoff,
                                       Instant now, SessionRetention.Policy policy, boolean purge) throws SQLException {
        RetentionGraph graph = retentionGraph(connection, sessionId);
        if (!graph.complete()) return false;
        for (String runId : graph.runIds()) {
            Run run = readRun(connection, runId);
            if (run == null || !runRetentionSafe(connection, run, activityCutoff, now, policy, purge)) return false;
        }
        return true;
    }

    private RetentionGraph retentionGraph(Connection connection, String sessionId) throws SQLException {
        Set<String> runIds = new LinkedHashSet<>();
        Set<String> sessionIds = new HashSet<>();
        sessionIds.add(sessionId);
        List<String> pending = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT run_id FROM sa_runs WHERE session_id = ?")) {
            statement.setString(1, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) pending.add(rows.getString("run_id"));
            }
        }
        boolean complete = true;
        for (int index = 0; index < pending.size(); index++) {
            String runId = pending.get(index);
            if (!runIds.add(runId)) continue;
            Run run = readRun(connection, runId);
            if (run == null) {
                complete = false;
                continue;
            }
            sessionIds.add(run.sessionId());
            if (run.parentRunId() != null && !runIds.contains(run.parentRunId())) pending.add(run.parentRunId());
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT run_id FROM sa_runs WHERE parent_run_id = ?")) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String child = rows.getString("run_id");
                        if (!runIds.contains(child)) pending.add(child);
                    }
                }
            }
        }
        return new RetentionGraph(Set.copyOf(runIds), Set.copyOf(sessionIds), complete);
    }

    private boolean runRetentionSafe(Connection connection, Run run, Instant activityCutoff, Instant now,
                                     SessionRetention.Policy policy, boolean purge) throws SQLException {
        if (!SessionRetention.isTerminal(run.status())) return false;
        if (!purge && run.updatedAt().isAfter(activityCutoff)) return false;
        if (exists(connection, "SELECT 1 FROM sa_run_leases WHERE run_id = ? AND expires_at > ?",
                run.runId(), now.toString())) return false;
        if (exists(connection, "SELECT 1 FROM sa_approvals WHERE run_id = ? AND status IN ('PENDING', 'APPROVED')",
                run.runId())) return false;
        if (exists(connection, """
                SELECT 1 FROM sa_tool_executions_v2 WHERE run_id = ?
                  AND (dispatch_phase <> 'RESULT_PERSISTED' OR status NOT IN ('SUCCEEDED', 'FAILED'))
                """, run.runId())) return false;
        if (exists(connection, "SELECT 1 FROM sa_tool_outcomes WHERE run_id = ? AND status = 'PENDING'",
                run.runId())) return false;
        return !exists(connection, """
                SELECT 1 FROM sa_tool_idempotency WHERE owner_run_id = ?
                  AND status IN ('IN_PROGRESS', 'UNKNOWN')
                """, run.runId());
    }

    private boolean runPurgeDataReady(Connection connection, Run run, SessionRetention.Policy policy, Instant now)
            throws SQLException {
        String sql = """
                SELECT 1 FROM sa_runs r WHERE r.run_id = ? AND (
                    EXISTS (SELECT 1 FROM sa_tool_idempotency i WHERE i.owner_run_id = r.run_id AND i.expires_at > ?)
                    OR EXISTS (SELECT 1 FROM sa_tool_outcomes o WHERE o.run_id = r.run_id AND o.status = 'RESOLVED'
                               AND (o.updated_at IS NULL OR o.updated_at > ?))
                    OR EXISTS (SELECT 1 FROM sa_events e JOIN sa_event_outbox x ON x.event_id = e.event_id
                               WHERE e.run_id = r.run_id AND (x.created_at IS NULL OR x.created_at > ?))
                    OR EXISTS (SELECT 1 FROM sa_events e JOIN sa_event_deliveries d ON d.event_id = e.event_id
                               WHERE e.run_id = r.run_id AND (
                                   d.status = 'PENDING'
                                   OR (d.lease_owner IS NOT NULL AND (d.lease_expires_at IS NULL OR d.lease_expires_at > ?))
                                   OR (d.status = 'DEAD' AND (d.updated_at IS NULL OR d.updated_at > ?))
                                   OR (d.status = 'DELIVERED' AND (d.delivered_at IS NULL OR d.delivered_at > ?))
                               ))
                    OR EXISTS (SELECT 1 FROM sa_events e JOIN sa_event_inbox i ON i.event_id = e.event_id
                               WHERE e.run_id = r.run_id AND (i.processed_at IS NULL OR i.processed_at > ?))
                )
                """;
        return !exists(connection, sql, run.runId(), now.toString(),
                now.minus(policy.resolvedToolOutcomeRetention()).toString(),
                now.minus(policy.outboxRetention()).toString(), now.toString(),
                now.minus(policy.deadLetterRetention()).toString(),
                now.minus(policy.deliveredRetention()).toString(),
                now.minus(policy.inboxRetention()).toString());
    }

    private void lockApprovals(Connection connection, String runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT approval_id FROM sa_approvals WHERE run_id = ? ORDER BY approval_id FOR UPDATE")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    // Consume the locked rows before rechecking approval state.
                }
            }
        }
    }

    private int purgeRun(Connection connection, String runId) throws SQLException {
        int outbox = 0;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT x.event_id FROM sa_event_outbox x JOIN sa_events e ON e.event_id = x.event_id WHERE e.run_id = ?")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String eventId = rows.getString("event_id");
                    delete(connection, "DELETE FROM sa_event_inbox WHERE event_id = ?", eventId);
                    delete(connection, "DELETE FROM sa_event_deliveries WHERE event_id = ?", eventId);
                    delete(connection, "DELETE FROM sa_event_outbox WHERE event_id = ?", eventId);
                    outbox++;
                }
            }
        }
        delete(connection, "DELETE FROM sa_events WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_run_leases WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_run_checkpoints WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_approvals WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_tool_executions WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_tool_executions_v2 WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_tool_outcomes WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_tool_idempotency WHERE owner_run_id = ?", runId);
        delete(connection, "DELETE FROM sa_run_idempotency WHERE run_id = ?", runId);
        delete(connection, "DELETE FROM sa_runs WHERE run_id = ?", runId);
        return outbox;
    }

    private int deleteRetentionRows(Connection connection, String sql, int limit, List<Object> parameters,
                                    RetentionRowConsumer consumer) throws SQLException {
        int deleted = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setMaxRows(limit);
            for (int index = 0; index < parameters.size(); index++) {
                statement.setObject(index + 1, parameters.get(index));
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) deleted += consumer.delete(connection, rows);
            }
        }
        return deleted;
    }

    private int delete(Connection connection, String sql, String... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) statement.setString(index + 1, parameters[index]);
            return statement.executeUpdate();
        }
    }

    private boolean exists(Connection connection, String sql, String... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) statement.setString(index + 1, parameters[index]);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    static void lockRetentionGate(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT gate_id FROM sa_retention_gate WHERE gate_id = 'default' FOR UPDATE")) {
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE,
                            "Retention gate is missing; apply migration V5");
                }
            }
        }
    }

    private boolean hasActiveResourceWrite(Connection connection, Instant now) throws SQLException {
        return exists(connection, "SELECT 1 FROM sa_resource_write_locks WHERE expires_at > ?", now.toString());
    }

    private record RetentionGraph(Set<String> runIds, Set<String> sessionIds, boolean complete) { }

    @FunctionalInterface
    private interface RetentionRowConsumer {
        int delete(Connection connection, ResultSet row) throws SQLException;
    }

    @Override
    public int deleteExpiredBusinessIdempotency(Instant cutoff) {
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    DELETE FROM sa_tool_idempotency
                    WHERE expires_at <= ? AND status IN ('SUCCEEDED', 'FAILED')
                    """)) {
                statement.setString(1, cutoff.toString());
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public void saveCheckpoint(RunCheckpoint checkpoint, RunLease lease) {
        String insert = """
                INSERT INTO sa_run_checkpoints
                    (run_id, config_fingerprint, agent_id, depth, next_step, messages_json,
                     pending_tool_calls_json, next_tool_index, usage_json, deadline, selected_skills_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String update = """
                UPDATE sa_run_checkpoints
                SET config_fingerprint = ?, agent_id = ?, depth = ?, next_step = ?, messages_json = ?,
                    pending_tool_calls_json = ?, next_tool_index = ?, usage_json = ?, deadline = ?, selected_skills_json = ?
                WHERE run_id = ?
                """;
        inTransaction(connection -> {
            if (lease != null) {
                Run run = lockRun(connection, checkpoint.runId());
                verifyActiveLease(connection, checkpoint.runId(), lease, run);
                if (isTerminal(run.status())) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is terminal: " + checkpoint.runId());
                }
            }
            int updated;
            try (PreparedStatement statement = connection.prepareStatement(update)) {
                statement.setString(1, checkpoint.configFingerprint());
                statement.setString(2, checkpoint.agentId());
                statement.setInt(3, checkpoint.depth());
                statement.setInt(4, checkpoint.nextStep());
                statement.setString(5, canonicalJson(checkpoint.messages()));
                statement.setString(6, canonicalJson(checkpoint.pendingToolCalls()));
                statement.setInt(7, checkpoint.nextToolIndex());
                statement.setString(8, canonicalJson(checkpoint.usage()));
                statement.setString(9, checkpoint.deadline().toString());
                statement.setString(10, canonicalJson(checkpoint.selectedSkills()));
                statement.setString(11, checkpoint.runId());
                updated = statement.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement statement = connection.prepareStatement(insert)) {
                    statement.setString(1, checkpoint.runId());
                    statement.setString(2, checkpoint.configFingerprint());
                    statement.setString(3, checkpoint.agentId());
                    statement.setInt(4, checkpoint.depth());
                    statement.setInt(5, checkpoint.nextStep());
                    statement.setString(6, canonicalJson(checkpoint.messages()));
                    statement.setString(7, canonicalJson(checkpoint.pendingToolCalls()));
                    statement.setInt(8, checkpoint.nextToolIndex());
                    statement.setString(9, canonicalJson(checkpoint.usage()));
                    statement.setString(10, checkpoint.deadline().toString());
                    statement.setString(11, canonicalJson(checkpoint.selectedSkills()));
                    statement.executeUpdate();
                }
            }
            return null;
        });
    }

    @Override
    public Optional<RunCheckpoint> getCheckpoint(String runId) {
        return inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_CHECKPOINT)) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    return Optional.of(new RunCheckpoint(runId, rows.getString("config_fingerprint"),
                            rows.getString("agent_id"), rows.getInt("depth"), rows.getInt("next_step"),
                            readValue(rows.getString("messages_json"), new TypeReference<List<ModelMessage>>() { }),
                            readValue(rows.getString("pending_tool_calls_json"), new TypeReference<List<ModelToolCall>>() { }),
                            rows.getInt("next_tool_index"), readMap(rows.getString("usage_json")),
                            Instant.parse(rows.getString("deadline")),
                            readValue(rows.getString("selected_skills_json"), new TypeReference<List<String>>() { })));
                }
            }
        });
    }

    @Override
    public void deleteCheckpoint(String runId, RunLease lease) {
        inTransaction(connection -> {
            if (lease != null) {
                Run run = lockRun(connection, runId);
                verifyActiveLease(connection, runId, lease, run);
            }
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM sa_run_checkpoints WHERE run_id = ?")) {
                statement.setString(1, runId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public List<Run> listNonTerminalRuns() {
        String sql = """
                SELECT run_id, session_id, parent_run_id, agent_id, status, request_json,
                       config_fingerprint, sequence, created_at, updated_at, error_json
                FROM sa_runs
                WHERE status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                ORDER BY created_at, run_id
                """;
        return inTransaction(connection -> {
            List<Run> runs = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql);
                 ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    runs.add(readRun(rows));
                }
            }
            return List.copyOf(runs);
        });
    }

    @Override
    public boolean isHealthy() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT 1")) {
            if (!rows.next()) {
                storageDegraded = true;
                markStorageDegraded();
                return false;
            }
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE sa_storage_health SET status = 'OK', updated_at = ?, detail = NULL
                    WHERE namespace = 'super_agent'
                    """)) {
                update.setString(1, Instant.now().toString());
                update.executeUpdate();
            }
            storageDegraded = false;
            return true;
        } catch (SQLException error) {
            storageDegraded = true;
            markStorageDegraded();
            return false;
        }
    }

    private void ensureStorageHealthy(Connection connection) throws SQLException {
        if (storageDegraded) {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE sa_storage_health SET status = 'DEGRADED', updated_at = ?, detail = ?
                    WHERE namespace = 'super_agent' AND status = 'OK'
                    """)) {
                statement.setString(1, Instant.now().toString());
                statement.setString(2, "A session store connection failed");
                statement.executeUpdate();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM sa_storage_health WHERE namespace = 'super_agent'");
             ResultSet rows = statement.executeQuery()) {
            if (rows.next() && "DEGRADED".equals(rows.getString(1))) {
                throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Session storage is degraded");
            }
        }
    }

    private void markStorageDegraded() {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement update = connection.prepareStatement("""
                     UPDATE sa_storage_health SET status = 'DEGRADED', updated_at = ?, detail = ? WHERE namespace = 'super_agent'
                     """)) {
            update.setString(1, Instant.now().toString());
            update.setString(2, "A session store connection failed");
            if (update.executeUpdate() == 0) {
                try (PreparedStatement insert = connection.prepareStatement("""
                         INSERT INTO sa_storage_health (namespace, status, updated_at, detail)
                         VALUES ('super_agent', 'DEGRADED', ?, ?)
                         """)) {
                    insert.setString(1, Instant.now().toString());
                    insert.setString(2, "A session store connection failed");
                    insert.executeUpdate();
                }
            }
        } catch (SQLException ignored) {
        }
    }

    private static boolean isAvailabilityFailure(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            if (current.getSQLState() != null && current.getSQLState().startsWith("08")) return true;
        }
        return false;
    }

    private void initializeSchema() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            for (String ddl : DDL) {
                statement.execute(ddl);
            }
            if (!columnExists(connection, "sa_sessions", "archived_at")) {
                statement.execute("ALTER TABLE sa_sessions ADD COLUMN archived_at VARCHAR(64)");
            }
            try (PreparedStatement gateStatement = connection.prepareStatement("""
                    INSERT INTO sa_retention_gate (gate_id, updated_at)
                    SELECT 'default', ?
                    WHERE NOT EXISTS (SELECT 1 FROM sa_retention_gate WHERE gate_id = 'default')
                    """)) {
                gateStatement.setString(1, Instant.now().toString());
                gateStatement.executeUpdate();
            }
            try (PreparedStatement healthStatement = connection.prepareStatement("""
                    INSERT INTO sa_storage_health (namespace, status, updated_at, detail)
                    SELECT 'super_agent', 'OK', ?, NULL
                    WHERE NOT EXISTS (SELECT 1 FROM sa_storage_health WHERE namespace = 'super_agent')
                    """)) {
                healthStatement.setString(1, Instant.now().toString());
                healthStatement.executeUpdate();
            }
            if (!columnExists(connection, "sa_runs", "last_fencing_token")) {
                statement.execute(MIGRATE_LEGACY_RUN_FENCING);
            }
            statement.execute("UPDATE sa_runs SET last_fencing_token = 0 WHERE last_fencing_token IS NULL");
            statement.execute(MIGRATE_LEGACY_TOOL_EXECUTIONS);
            for (String migration : MIGRATE_LEGACY_APPROVALS) {
                statement.execute(migration);
            }
            for (String migration : MIGRATE_LEGACY_EVENT_ENVELOPE) {
                statement.execute(migration);
            }
            statement.execute("""
                    UPDATE sa_events e SET session_id = (SELECT r.session_id FROM sa_runs r WHERE r.run_id = e.run_id),
                        agent_id = (SELECT r.agent_id FROM sa_runs r WHERE r.run_id = e.run_id),
                        parent_run_id = (SELECT r.parent_run_id FROM sa_runs r WHERE r.run_id = e.run_id)
                    WHERE e.session_id IS NULL
                    """);
            createIndexIfMissing(connection, statement, "idx_sa_run_leases_owner_id", "sa_run_leases", "owner_id");
            createIndexIfMissing(connection, statement, "idx_sa_run_leases_expires_at", "sa_run_leases", "expires_at");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_sa_tool_outcomes_pending"
                    + " ON sa_tool_outcomes (status, deadline, created_at, run_id, tool_call_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_sa_sessions_archived_at ON sa_sessions (archived_at, session_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_sa_event_deliveries_delivered_at"
                    + " ON sa_event_deliveries (status, delivered_at, event_id, consumer)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_sa_event_deliveries_dead_updated_at"
                    + " ON sa_event_deliveries (status, updated_at, event_id, consumer)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_sa_event_inbox_processed_at"
                    + " ON sa_event_inbox (processed_at, event_id, consumer)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_sa_tool_outcomes_retention"
                    + " ON sa_tool_outcomes (status, updated_at, session_id, run_id, tool_call_id)");
        } catch (SQLException error) {
            throw storageFailure("initialize schema", error);
        }
    }

    private Run readRun(Connection connection, String runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_RUN)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readRun(rows) : null;
            }
        }
    }

    private RunPair lockRunWithParent(Connection connection, String runId) throws SQLException {
        Run candidate = readRun(connection, runId);
        if (candidate == null) return new RunPair(null, null);
        if (candidate.parentRunId() == null) return new RunPair(lockRun(connection, runId), null);
        if (runId.equals(candidate.parentRunId())) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cannot be its own parent: " + runId);
        }
        Run run;
        Run parent;
        if (runId.compareTo(candidate.parentRunId()) <= 0) {
            run = lockRun(connection, runId);
            parent = lockRun(connection, candidate.parentRunId());
        } else {
            parent = lockRun(connection, candidate.parentRunId());
            run = lockRun(connection, runId);
        }
        if (parent == null) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + candidate.parentRunId());
        return new RunPair(run, parent);
    }

    private record RunPair(Run run, Run parent) { }

    private Session lockSession(Connection connection, String sessionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_SESSION_FOR_UPDATE)) {
            statement.setString(1, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readSession(rows) : null;
            }
        }
    }

    private Run lockRun(Connection connection, String runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_RUN_FOR_UPDATE)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readRun(rows) : null;
            }
        }
    }

    private RunLease lockLease(Connection connection, String runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_LEASE_FOR_UPDATE)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                return new RunLease(rows.getString("run_id"), rows.getString("owner_id"),
                        rows.getLong("fencing_token"), Instant.parse(rows.getString("expires_at")));
            }
        }
    }

    private Long lockResourceWriteGate(Connection connection, String tenantId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT version FROM sa_resource_write_gates WHERE tenant_id = ? FOR UPDATE
                """)) {
            statement.setString(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong("version") : null;
            }
        }
    }

    private void insertResourceWriteGate(Connection connection, String tenantId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO sa_resource_write_gates (tenant_id, version) VALUES (?, 0)
                """)) {
            statement.setString(1, tenantId);
            statement.executeUpdate();
        }
    }

    private List<ResourceWriteLock> findResourceWriteLocks(Connection connection, String tenantId)
            throws SQLException {
        List<ResourceWriteLock> locks = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT tenant_id, resource_type, resource_id, owner_id, fencing_token, expires_at
                FROM sa_resource_write_locks WHERE tenant_id = ?
                ORDER BY resource_type, resource_id, owner_id
                """)) {
            statement.setString(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    locks.add(readResourceWriteLock(rows));
                }
            }
        }
        return List.copyOf(locks);
    }

    private Optional<ResourceWriteLock> findResourceWriteLock(Connection connection, ResourceWriteLock lock)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT tenant_id, resource_type, resource_id, owner_id, fencing_token, expires_at
                FROM sa_resource_write_locks
                WHERE tenant_id = ? AND resource_type = ? AND resource_id = ? AND owner_id = ?
                """)) {
            bindResourceWriteKey(statement, lock, 1);
            statement.setString(4, lock.ownerId());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readResourceWriteLock(rows)) : Optional.empty();
            }
        }
    }

    private ResourceWriteLock readResourceWriteLock(ResultSet rows) throws SQLException {
        return new ResourceWriteLock(rows.getString("tenant_id"), rows.getString("resource_type"),
                rows.getString("resource_id"), rows.getString("owner_id"), rows.getLong("fencing_token"),
                Instant.parse(rows.getString("expires_at")));
    }

    private void insertResourceWriteLock(Connection connection, ResourceWriteLock lock) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO sa_resource_write_locks
                    (tenant_id, resource_type, resource_id, owner_id, fencing_token, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            bindResourceWriteKey(statement, lock, 1);
            statement.setString(4, lock.ownerId());
            statement.setLong(5, lock.fencingToken());
            statement.setString(6, lock.expiresAt().toString());
            statement.executeUpdate();
        }
    }

    private int deleteResourceWriteLock(Connection connection, ResourceWriteLock lock) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM sa_resource_write_locks
                WHERE tenant_id = ? AND resource_type = ? AND resource_id = ?
                  AND owner_id = ? AND fencing_token = ?
                """)) {
            bindResourceWriteKey(statement, lock, 1);
            statement.setString(4, lock.ownerId());
            statement.setLong(5, lock.fencingToken());
            return statement.executeUpdate();
        }
    }

    private static void bindResourceWriteKey(PreparedStatement statement, ResourceWriteLock lock, int start)
            throws SQLException {
        statement.setString(start, lock.tenantId());
        statement.setString(start + 1, lock.resourceType());
        statement.setString(start + 2, lock.resourceId());
    }

    private static boolean resourceWritesConflict(ResourceWriteLock current, String resourceType,
                                                   String resourceId) {
        return "*".equals(current.resourceType()) || "*".equals(current.resourceId())
                || "*".equals(resourceType) || "*".equals(resourceId)
                || current.resourceType().equals(resourceType) && current.resourceId().equals(resourceId);
    }

    private void verifyActiveLease(Connection connection, String runId, RunLease lease, Run run)
            throws SQLException {
        RunLease current = lockLease(connection, runId);
        Instant now = Instant.now();
        if (run == null || lease == null || !runId.equals(lease.runId())
                || !matches(current, lease) || !current.expiresAt().isAfter(now)) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run lease is stale or lost: " + runId);
        }
    }

    private long nextFencingToken(Connection connection, String runId) throws SQLException {
        long previous;
        try (PreparedStatement statement = connection.prepareStatement(SELECT_FENCING_TOKEN)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run disappeared: " + runId);
                }
                previous = rows.getLong("last_fencing_token");
            }
        }
        long next;
        try {
            next = Math.incrementExact(previous);
        } catch (ArithmeticException error) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run fencing token exhausted: " + runId);
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE sa_runs SET last_fencing_token = ? WHERE run_id = ? AND last_fencing_token = ?
                """)) {
            statement.setLong(1, next);
            statement.setString(2, runId);
            statement.setLong(3, previous);
            if (statement.executeUpdate() != 1) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run fencing token conflict: " + runId);
            }
        }
        return next;
    }

    private void insertLease(Connection connection, RunLease lease) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO sa_run_leases (run_id, owner_id, fencing_token, expires_at)
                VALUES (?, ?, ?, ?)
                """)) {
            statement.setString(1, lease.runId());
            statement.setString(2, lease.ownerId());
            statement.setLong(3, lease.fencingToken());
            statement.setString(4, lease.expiresAt().toString());
            statement.executeUpdate();
        }
    }

    private void updateLease(Connection connection, RunLease lease, RunLease expected) throws SQLException {
        String sql = """
                UPDATE sa_run_leases
                SET owner_id = ?, fencing_token = ?, expires_at = ?
                WHERE run_id = ? AND owner_id = ? AND fencing_token = ? AND expires_at = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, lease.ownerId());
            statement.setLong(2, lease.fencingToken());
            statement.setString(3, lease.expiresAt().toString());
            statement.setString(4, lease.runId());
            statement.setString(5, expected.ownerId());
            statement.setLong(6, expected.fencingToken());
            statement.setString(7, expected.expiresAt().toString());
            if (statement.executeUpdate() != 1) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run lease update conflict: " + lease.runId());
            }
        }
    }

    private AgentEvent newEvent(Run run, long sequence, String type, String traceId, Map<String, Object> payload) {
        String canonical = canonicalJson(payload);
        String hash;
        try {
            hash = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Hash failed");
        }
        return AgentEvent.of(run, sequence, type, traceId, payload, hash);
    }

    private void insertEvent(Connection connection, AgentEvent event) throws SQLException {
        String sql = """
                INSERT INTO sa_events
                    (event_id, run_id, schema_version, sequence, event_type, event_timestamp, trace_id, payload_json,
                     session_id, agent_id, parent_run_id, child_run_id, parent_tool_call_id, payload_hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, event.eventId());
            statement.setString(2, event.runId());
            statement.setInt(3, event.schemaVersion());
            statement.setLong(4, event.sequence());
            statement.setString(5, event.type());
            statement.setString(6, event.timestamp().toString());
            statement.setString(7, event.traceId());
            statement.setString(8, canonicalJson(event.payload()));
            statement.setString(9, event.sessionId());
            statement.setString(10, event.agentId());
            statement.setString(11, event.parentRunId());
            statement.setString(12, event.childRunId());
            statement.setString(13, event.parentToolCallId());
            statement.setString(14, event.payloadHash());
            statement.executeUpdate();
        }
        JdbcEventDeliveryStore.insertOutbox(connection, event, mapper);
    }

    private static boolean matches(ResourceWriteLock current, ResourceWriteLock expected) {
        return current != null && expected != null
                && current.tenantId().equals(expected.tenantId())
                && current.resourceType().equals(expected.resourceType())
                && current.resourceId().equals(expected.resourceId())
                && current.ownerId().equals(expected.ownerId())
                && current.fencingToken() == expected.fencingToken();
    }

    private static boolean validResourceWriteLock(ResourceWriteLock lock) {
        return lock != null && validResourceIdentifier(lock.tenantId())
                && validResourceIdentifier(lock.resourceType()) && validResourceIdentifier(lock.resourceId())
                && validResourceIdentifier(lock.ownerId()) && lock.fencingToken() > 0
                && lock.expiresAt() != null;
    }

    private static boolean validResourceIdentifier(String value) {
        return value != null && !value.isBlank() && value.length() <= 255;
    }

    private static boolean matches(RunLease current, RunLease expected) {
        return current != null && expected != null && current.runId().equals(expected.runId())
                && current.ownerId().equals(expected.ownerId()) && current.fencingToken() == expected.fencingToken();
    }

    private static boolean validLease(RunLease lease) {
        return lease != null && validRunId(lease.runId()) && validOwner(lease.ownerId())
                && lease.fencingToken() > 0 && lease.expiresAt() != null;
    }

    private static boolean validRunId(String runId) {
        return runId != null && !runId.isBlank();
    }

    private static boolean validOwner(String ownerId) {
        return ownerId != null && !ownerId.isBlank() && ownerId.length() <= 255;
    }

    private static boolean validTtl(Duration ttl) {
        return ttl != null && !ttl.isZero() && !ttl.isNegative();
    }

    private static String cancellationReason(String reason) {
        String value = reason == null || reason.isBlank() ? "cancellation requested" : reason;
        return CANCELLATION_REDACTOR.redactText(value);
    }

    private static boolean isTerminal(RunStatus status) {
        return status == RunStatus.SUCCEEDED || status == RunStatus.FAILED
                || status == RunStatus.CANCELLED || status == RunStatus.TIMED_OUT;
    }

    private static boolean columnExists(Connection connection, String tableName, String columnName)
            throws SQLException {
        for (String candidate : List.of(tableName, tableName.toUpperCase(Locale.ROOT),
                tableName.toLowerCase(Locale.ROOT))) {
            try (ResultSet columns = connection.getMetaData().getColumns(null, null, candidate, null)) {
                while (columns.next()) {
                    if (columnName.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean indexExists(Connection connection, String tableName, String indexName)
            throws SQLException {
        for (String candidate : List.of(tableName, tableName.toUpperCase(Locale.ROOT),
                tableName.toLowerCase(Locale.ROOT))) {
            try (ResultSet indexes = connection.getMetaData().getIndexInfo(null, null, candidate, false, false)) {
                while (indexes.next()) {
                    String name = indexes.getString("INDEX_NAME");
                    if (name != null && name.equalsIgnoreCase(indexName)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void createIndexIfMissing(Connection connection, Statement statement, String indexName,
                                             String tableName, String columnName) throws SQLException {
        if (!indexExists(connection, tableName, indexName)) {
            statement.execute("CREATE INDEX " + indexName + " ON " + tableName + " (" + columnName + ")");
        }
    }

    private <T> T inTransaction(Transaction<T> transaction) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                ensureStorageHealthy(connection);
                T result = transaction.execute(connection);
                connection.commit();
                return result;
            } catch (SQLException error) {
                rollback(connection, error);
                if (isAvailabilityFailure(error)) {
                    storageDegraded = true;
                    markStorageDegraded();
                }
                throw storageFailure("session store operation", error);
            } catch (RuntimeException error) {
                rollback(connection, error);
                if (error instanceof SuperAgentException agentError
                        && agentError.getCode() == ErrorCode.SESSION_STORE_UNAVAILABLE) {
                    markStorageDegraded();
                }
                throw error;
            }
        } catch (SQLException error) {
            storageDegraded = true;
            markStorageDegraded();
            throw storageFailure("session store operation", error);
        }
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T execute(Connection connection) throws SQLException;
    }

    private Session findSessionByIdempotency(Connection connection, String tenantId, String idempotencyKey)
            throws SQLException {
        if (idempotencyKey == null) {
            return null;
        }
        String sql = """
                SELECT s.session_id, s.tenant_id, s.actor_json, s.created_at, s.metadata_json, s.archived_at
                FROM sa_session_idempotency i JOIN sa_sessions s ON s.session_id = i.session_id
                WHERE i.tenant_id = ? AND i.idempotency_key = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, idempotencyKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readSession(rows) : null;
            }
        }
    }

    private void insertSession(Connection connection, Session session) throws SQLException {
        String sql = """
                INSERT INTO sa_sessions (session_id, tenant_id, actor_json, created_at, metadata_json)
                VALUES (?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, session.sessionId());
            statement.setString(2, session.actor().tenantId());
            statement.setString(3, canonicalJson(session.actor()));
            statement.setString(4, session.createdAt().toString());
            statement.setString(5, canonicalJson(session.metadata()));
            statement.executeUpdate();
        }
    }

    private void insertSessionIdempotency(Connection connection, String tenantId, String idempotencyKey,
                                          String sessionId) throws SQLException {
        String sql = """
                INSERT INTO sa_session_idempotency (tenant_id, idempotency_key, session_id)
                VALUES (?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, idempotencyKey);
            statement.setString(3, sessionId);
            statement.executeUpdate();
        }
    }

    private Run findRunByIdempotency(Connection connection, String tenantId, String idempotencyKey)
            throws SQLException {
        if (idempotencyKey == null) {
            return null;
        }
        String sql = """
                SELECT r.run_id, r.session_id, r.parent_run_id, r.agent_id, r.status, r.request_json,
                       r.config_fingerprint, r.sequence, r.created_at, r.updated_at, r.error_json
                FROM sa_run_idempotency i JOIN sa_runs r ON r.run_id = i.run_id
                WHERE i.tenant_id = ? AND i.idempotency_key = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, idempotencyKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readRun(rows) : null;
            }
        }
    }

    private String findRequestHash(Connection connection, String tenantId, String idempotencyKey) throws SQLException {
        String sql = """
                SELECT request_hash FROM sa_run_idempotency
                WHERE tenant_id = ? AND idempotency_key = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, idempotencyKey);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency record disappeared");
                }
                return rows.getString(1);
            }
        }
    }

    private void insertRun(Connection connection, Run run, String requestJson) throws SQLException {
        String sql = """
                INSERT INTO sa_runs
                    (run_id, session_id, parent_run_id, agent_id, status, request_json,
                     config_fingerprint, sequence, created_at, updated_at, error_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, run.runId());
            statement.setString(2, run.sessionId());
            statement.setString(3, run.parentRunId());
            statement.setString(4, run.agentId());
            statement.setString(5, run.status().name());
            statement.setString(6, requestJson);
            statement.setString(7, run.configFingerprint());
            statement.setLong(8, run.sequence());
            statement.setString(9, run.createdAt().toString());
            statement.setString(10, run.updatedAt().toString());
            statement.setString(11, errorJson(run.error()));
            statement.executeUpdate();
        }
    }

    private void insertRunIdempotency(Connection connection, String tenantId, String idempotencyKey,
                                      String runId, String requestHash) throws SQLException {
        String sql = """
                INSERT INTO sa_run_idempotency (tenant_id, idempotency_key, run_id, request_hash)
                VALUES (?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, idempotencyKey);
            statement.setString(3, runId);
            statement.setString(4, requestHash);
            statement.executeUpdate();
        }
    }

    private Approval lockApproval(Connection connection, String approvalId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_APPROVAL_FOR_UPDATE)) {
            statement.setString(1, approvalId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readApproval(rows) : null;
            }
        }
    }

    private List<Approval> lockPendingApprovals(Connection connection, String runId) throws SQLException {
        String sql = """
                SELECT approval_id, run_id, tool_call_id, tool_name, action_hash, status, expires_at, reason,
                       requested_by_json, agent_id, resource_type, resource_id, decided_by_json, decision_reason
                FROM sa_approvals WHERE run_id = ? AND status = 'PENDING'
                ORDER BY approval_id FOR UPDATE
                """;
        List<Approval> pending = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) pending.add(readApproval(rows));
            }
        }
        return pending;
    }

    private boolean hasPendingApproval(Connection connection, String runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM sa_approvals WHERE run_id = ? AND status = 'PENDING'")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void admitToolDispatch(Connection connection, Run run, RunLease lease,
                                   ToolExecution execution, ToolExecution current) throws SQLException {
        if (!(execution.dispatchPhase() == ToolExecution.DispatchPhase.INTENT_PERSISTED && current == null
                || execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED
                && (current == null || current.dispatchPhase() != ToolExecution.DispatchPhase.DISPATCH_STARTED))) {
            return;
        }
        if (lease != null) verifyActiveLease(connection, execution.runId(), lease, run);
        if (isTerminal(run.status()) || run.status() == RunStatus.CANCEL_REQUESTED
                || run.status() == RunStatus.OUTCOME_UNKNOWN) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                    "Run cannot admit tool dispatch: " + execution.runId());
        }
        updateRunStatus(connection, run, RunStatus.DISPATCHING, run.sequence(), Instant.now());
    }

    private void updateRunStatus(Connection connection, Run run, RunStatus status, long sequence,
                                 Instant timestamp) throws SQLException {
        updateRunStatus(connection, run, status, sequence, timestamp, run.error());
    }

    private void updateRunStatus(Connection connection, Run run, RunStatus status, long sequence,
                                 Instant timestamp, SuperAgentException error) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE sa_runs SET status = ?, sequence = ?, updated_at = ?, error_json = ?
                WHERE run_id = ? AND sequence = ? AND status = ?
                """)) {
            statement.setString(1, status.name());
            statement.setLong(2, sequence);
            statement.setString(3, timestamp.toString());
            statement.setString(4, errorJson(error));
            statement.setString(5, run.runId());
            statement.setLong(6, run.sequence());
            statement.setString(7, run.status().name());
            if (statement.executeUpdate() != 1) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run state conflict: " + run.runId());
            }
        }
    }

    private static Approval withApprovalStatus(Approval approval, Approval.ApprovalStatus status, String reason) {
        return new Approval(approval.approvalId(), approval.runId(), approval.toolCallId(), approval.toolName(),
                approval.actionHash(), status, approval.expiresAt(), approval.reason(), approval.requestedBy(),
                approval.agentId(), approval.resourceType(), approval.resourceId(), approval.decidedBy(), reason);
    }

    private boolean approvalExists(Connection connection, String approvalId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM sa_approvals WHERE approval_id = ?")) {
            statement.setString(1, approvalId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private Session readSession(ResultSet rows) throws SQLException {
        String archivedAt = rows.getString("archived_at");
        return new Session(rows.getString("session_id"), readValue(rows.getString("actor_json"), Actor.class),
                Instant.parse(rows.getString("created_at")), readMap(rows.getString("metadata_json")),
                archivedAt == null ? null : Instant.parse(archivedAt));
    }

    private Run readRun(ResultSet rows) throws SQLException {
        return new Run(rows.getString("run_id"), rows.getString("session_id"), rows.getString("parent_run_id"),
                rows.getString("agent_id"), RunStatus.valueOf(rows.getString("status")),
                readValue(rows.getString("request_json"), TaskRequest.class), rows.getString("config_fingerprint"),
                rows.getLong("sequence"), Instant.parse(rows.getString("created_at")),
                Instant.parse(rows.getString("updated_at")), readError(rows.getString("error_json")));
    }

    private AgentEvent readEvent(ResultSet rows) throws SQLException {
        return new AgentEvent(rows.getInt("schema_version"), rows.getString("event_id"), rows.getString("run_id"),
                rows.getLong("sequence"), rows.getString("event_type"), Instant.parse(rows.getString("event_timestamp")),
                rows.getString("trace_id"), readMap(rows.getString("payload_json")), rows.getString("session_id"),
                rows.getString("agent_id"), rows.getString("parent_run_id"), rows.getString("child_run_id"),
                rows.getString("parent_tool_call_id"), rows.getString("payload_hash"));
    }

    private Approval readApproval(ResultSet rows) throws SQLException {
        String expiresAt = rows.getString("expires_at");
        String requestedBy = rows.getString("requested_by_json");
        String decidedBy = rows.getString("decided_by_json");
        return new Approval(rows.getString("approval_id"), rows.getString("run_id"), rows.getString("tool_call_id"),
                rows.getString("tool_name"), rows.getString("action_hash"),
                Approval.ApprovalStatus.valueOf(rows.getString("status")),
                expiresAt == null ? null : Instant.parse(expiresAt), rows.getString("reason"),
                requestedBy == null ? null : readValue(requestedBy, Actor.class), rows.getString("agent_id"),
                rows.getString("resource_type"), rows.getString("resource_id"),
                decidedBy == null ? null : readValue(decidedBy, Actor.class), rows.getString("decision_reason"));
    }

    private ToolExecution readToolExecution(ResultSet rows) throws SQLException {
        return new ToolExecution(rows.getString("tool_call_id"), rows.getString("run_id"),
                rows.getString("capability_id"), rows.getString("name"), readMap(rows.getString("arguments_json")),
                rows.getString("idempotency_key"), ToolExecution.DispatchPhase.valueOf(rows.getString("dispatch_phase")),
                ToolExecution.ExecutionStatus.valueOf(rows.getString("status")), rows.getString("result_json"),
                Instant.parse(rows.getString("created_at")), Instant.parse(rows.getString("updated_at")));
    }

    private Optional<ToolExecution> findToolExecution(Connection connection, String runId, String toolCallId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_TOOL_EXECUTION)) {
            statement.setString(1, runId);
            statement.setString(2, toolCallId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readToolExecution(rows)) : Optional.empty();
            }
        }
    }

    private Optional<BusinessIdempotencyRecord> findToolIdempotency(Connection connection,
                                                                   ToolIdempotency idempotency,
                                                                   boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                forUpdate ? SELECT_TOOL_IDEMPOTENCY_FOR_UPDATE : SELECT_TOOL_IDEMPOTENCY)) {
            bindToolIdempotencyKey(statement, idempotency, 1);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readToolIdempotency(rows)) : Optional.empty();
            }
        }
    }

    private BusinessIdempotencyRecord readToolIdempotency(ResultSet rows) throws SQLException {
        return new BusinessIdempotencyRecord(rows.getString("tenant_id"), rows.getString("capability_id"),
                rows.getString("idempotency_scope_hash"), rows.getString("business_key"), rows.getString("request_hash"),
                BusinessIdempotencyRecord.Status.valueOf(rows.getString("status")), rows.getString("result_json"),
                rows.getString("owner_run_id"), rows.getString("owner_tool_call_id"),
                Instant.parse(rows.getString("created_at")), Instant.parse(rows.getString("updated_at")),
                Instant.parse(rows.getString("expires_at")));
    }

    private void bindToolIdempotencyKey(PreparedStatement statement, ToolIdempotency idempotency, int start)
            throws SQLException {
        statement.setString(start, idempotency.tenantId());
        statement.setString(start + 1, idempotency.capabilityId());
        statement.setString(start + 2, idempotency.idempotencyScopeHash());
        statement.setString(start + 3, idempotency.businessKey());
    }

    private void insertToolIdempotency(Connection connection, BusinessIdempotencyRecord record) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO sa_tool_idempotency
                    (tenant_id, capability_id, idempotency_scope_hash, business_key, request_hash,
                     status, result_json, owner_run_id, owner_tool_call_id, created_at, updated_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, record.tenantId());
            statement.setString(2, record.capabilityId());
            statement.setString(3, record.idempotencyScopeHash());
            statement.setString(4, record.businessKey());
            statement.setString(5, record.requestHash());
            statement.setString(6, record.status().name());
            statement.setString(7, canonicalResultJson(record.resultJson()));
            statement.setString(8, record.ownerRunId());
            statement.setString(9, record.ownerToolCallId());
            statement.setString(10, record.createdAt().toString());
            statement.setString(11, record.updatedAt().toString());
            statement.setString(12, record.expiresAt().toString());
            statement.executeUpdate();
        }
    }

    private void saveToolExecutionRow(Connection connection, ToolExecution execution) throws SQLException {
        String update = """
                UPDATE sa_tool_executions_v2
                SET run_id = ?, capability_id = ?, name = ?, arguments_json = ?, idempotency_key = ?,
                    dispatch_phase = ?, status = ?, result_json = ?, created_at = ?, updated_at = ?
                WHERE run_id = ? AND tool_call_id = ?
                """;
        String resultJson = canonicalResultJson(execution.resultJson());
        int updated = updateToolExecution(connection, update, execution, resultJson);
        if (updated != 0) return;
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO sa_tool_executions_v2
                    (run_id, tool_call_id, capability_id, name, arguments_json, idempotency_key,
                     dispatch_phase, status, result_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            bindToolExecution(statement, execution, resultJson);
            statement.executeUpdate();
        }
    }

    private static ToolExecution replayExecution(ToolExecution execution, BusinessIdempotencyRecord record) {
        ToolExecution.ExecutionStatus status = record.status() == BusinessIdempotencyRecord.Status.SUCCEEDED
                ? ToolExecution.ExecutionStatus.SUCCEEDED : ToolExecution.ExecutionStatus.FAILED;
        return new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(), execution.name(),
                execution.arguments(), execution.idempotencyKey(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                status, record.resultJson(), execution.createdAt(), Instant.now());
    }

    private static BusinessIdempotencyRecord.Status idempotencyStatus(ToolExecution execution) {
        if (execution.status() == ToolExecution.ExecutionStatus.UNKNOWN) {
            return BusinessIdempotencyRecord.Status.UNKNOWN;
        }
        if (execution.dispatchPhase() != ToolExecution.DispatchPhase.RESULT_PERSISTED) {
            return BusinessIdempotencyRecord.Status.IN_PROGRESS;
        }
        return execution.status() == ToolExecution.ExecutionStatus.SUCCEEDED
                ? BusinessIdempotencyRecord.Status.SUCCEEDED : BusinessIdempotencyRecord.Status.FAILED;
    }

    private static boolean isTerminal(BusinessIdempotencyRecord.Status status) {
        return status == BusinessIdempotencyRecord.Status.SUCCEEDED
                || status == BusinessIdempotencyRecord.Status.FAILED;
    }

    private static void requireMatchingRequest(BusinessIdempotencyRecord record, ToolIdempotency idempotency) {
        if (!record.requestHash().equals(idempotency.requestHash())) {
            throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Business idempotency key reused with different arguments");
        }
    }

    private void bindApproval(PreparedStatement statement, Approval approval) throws SQLException {
        statement.setString(1, approval.approvalId());
        statement.setString(2, approval.runId());
        statement.setString(3, approval.toolCallId());
        statement.setString(4, approval.toolName());
        statement.setString(5, approval.actionHash());
        statement.setString(6, approval.status().name());
        statement.setString(7, approval.expiresAt() == null ? null : approval.expiresAt().toString());
        statement.setString(8, approval.reason());
        statement.setString(9, approval.requestedBy() == null ? null : canonicalJson(approval.requestedBy()));
        statement.setString(10, approval.agentId());
        statement.setString(11, approval.resourceType());
        statement.setString(12, approval.resourceId());
        statement.setString(13, approval.decidedBy() == null ? null : canonicalJson(approval.decidedBy()));
        statement.setString(14, approval.decisionReason());
    }

    private Optional<ToolExecution> findToolExecution(Connection connection, String runId, String toolCallId,
                                                       boolean forUpdate) throws SQLException {
        String sql = """
                SELECT tool_call_id, run_id, capability_id, name, arguments_json, idempotency_key,
                       dispatch_phase, status, result_json, created_at, updated_at
                FROM sa_tool_executions_v2 WHERE run_id = ? AND tool_call_id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, toolCallId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readToolExecution(rows)) : Optional.empty();
            }
        }
    }

    private Optional<ToolOutcomeRecord> findToolOutcome(Connection connection, String runId, String toolCallId,
                                                         boolean forUpdate) throws SQLException {
        String sql = """
                SELECT run_id, session_id, tool_call_id, capability_id, name, idempotency_key,
                       request_hash, fencing_token, deadline, status, result_json, created_at, updated_at
                FROM sa_tool_outcomes WHERE run_id = ? AND tool_call_id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, toolCallId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readToolOutcome(rows)) : Optional.empty();
            }
        }
    }

    private ToolOutcomeRecord readToolOutcome(ResultSet rows) throws SQLException {
        return new ToolOutcomeRecord(rows.getString("run_id"), rows.getString("session_id"),
                rows.getString("tool_call_id"), rows.getString("capability_id"), rows.getString("name"),
                rows.getString("idempotency_key"), rows.getString("request_hash"), rows.getLong("fencing_token"),
                Instant.parse(rows.getString("deadline")), ToolOutcomeRecord.Status.valueOf(rows.getString("status")),
                rows.getString("result_json"), Instant.parse(rows.getString("created_at")),
                Instant.parse(rows.getString("updated_at")));
    }

    private void updateToolOutcome(Connection connection, ToolExecution execution, RunLease lease, Instant deadline)
            throws SQLException {
        ToolOutcomeRecord existing = findToolOutcome(connection, execution.runId(), execution.toolCallId(), true)
                .orElse(null);
        Instant now = execution.updatedAt();
        if (execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED) {
            String requestHash = toolOutcomeRequestHash(execution);
            if (existing != null && (!existing.requestHash().equals(requestHash)
                    || existing.status() == ToolOutcomeRecord.Status.RESOLVED)) {
                throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Tool dispatch request changed");
            }
            if (existing == null) {
                Run run = lockRun(connection, execution.runId());
                if (run == null) {
                    throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + execution.runId());
                }
                String insert = """
                        INSERT INTO sa_tool_outcomes
                            (run_id, session_id, tool_call_id, capability_id, name, idempotency_key,
                             request_hash, fencing_token, deadline, status, result_json, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', NULL, ?, ?)
                        """;
                try (PreparedStatement statement = connection.prepareStatement(insert)) {
                    statement.setString(1, execution.runId());
                    statement.setString(2, run.sessionId());
                    statement.setString(3, execution.toolCallId());
                    statement.setString(4, execution.capabilityId());
                    statement.setString(5, execution.name());
                    statement.setString(6, execution.idempotencyKey());
                    statement.setString(7, requestHash);
                    statement.setLong(8, lease == null ? 0 : lease.fencingToken());
                    statement.setString(9, (deadline == null ? now.plusSeconds(20) : deadline).toString());
                    statement.setString(10, now.toString());
                    statement.setString(11, now.toString());
                    statement.executeUpdate();
                }
            }
            return;
        }
        if (existing == null || execution.dispatchPhase() != ToolExecution.DispatchPhase.RESULT_PERSISTED) return;
        String resultJson = canonicalResultJson(execution.resultJson());
        if (existing.status() == ToolOutcomeRecord.Status.RESOLVED
                && !Objects.equals(canonicalResultJson(existing.resultJson()), resultJson)) {
            throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Tool outcome was already reconciled with a different result");
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE sa_tool_outcomes
                SET status = 'RESOLVED', result_json = ?, updated_at = ?
                WHERE run_id = ? AND tool_call_id = ? AND status = 'PENDING'
                """)) {
            statement.setString(1, resultJson);
            statement.setString(2, now.toString());
            statement.setString(3, execution.runId());
            statement.setString(4, execution.toolCallId());
            statement.executeUpdate();
        }
    }

    private String toolOutcomeRequestHash(ToolExecution execution) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("capabilityId", execution.capabilityId());
        request.put("name", execution.name());
        request.put("arguments", execution.arguments());
        request.put("idempotencyKey", execution.idempotencyKey());
        return McpJsonRpc.fingerprint(mapper, request);
    }

    private int updateToolExecution(Connection connection, String sql, ToolExecution execution, String resultJson)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, execution.runId());
            statement.setString(2, execution.capabilityId());
            statement.setString(3, execution.name());
            statement.setString(4, canonicalJson(execution.arguments()));
            statement.setString(5, execution.idempotencyKey());
            statement.setString(6, execution.dispatchPhase().name());
            statement.setString(7, execution.status().name());
            statement.setString(8, resultJson);
            statement.setString(9, execution.createdAt().toString());
            statement.setString(10, execution.updatedAt().toString());
            statement.setString(11, execution.runId());
            statement.setString(12, execution.toolCallId());
            return statement.executeUpdate();
        }
    }

    private void bindToolExecution(PreparedStatement statement, ToolExecution execution, String resultJson)
            throws SQLException {
        statement.setString(1, execution.runId());
        statement.setString(2, execution.toolCallId());
        statement.setString(3, execution.capabilityId());
        statement.setString(4, execution.name());
        statement.setString(5, canonicalJson(execution.arguments()));
        statement.setString(6, execution.idempotencyKey());
        statement.setString(7, execution.dispatchPhase().name());
        statement.setString(8, execution.status().name());
        statement.setString(9, resultJson);
        statement.setString(10, execution.createdAt().toString());
        statement.setString(11, execution.updatedAt().toString());
    }

    private String canonicalJson(Object value) {
        try {
            return mapper.writeValueAsString(canonicalize(mapper.valueToTree(canonicalizeValue(value))));
        } catch (JsonProcessingException | IllegalArgumentException error) {
            SuperAgentException failure = new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Unable to serialize canonical JSON");
            failure.initCause(error);
            throw failure;
        }
    }

    private Object canonicalizeValue(Object value) {
        if (value instanceof Actor actor) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("tenantId", actor.tenantId());
            fields.put("userId", actor.userId());
            fields.put("roles", actor.roles().stream().sorted().toList());
            fields.put("serviceId", actor.serviceId());
            return fields;
        }
        if (value instanceof TaskRequest request) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("entryAgent", request.entryAgent());
            fields.put("sessionId", request.sessionId());
            fields.put("message", request.message());
            fields.put("context", request.context());
            fields.put("model", request.model());
            fields.put("thinking", request.thinking());
            fields.put("authorizationMode", request.authorizationMode());
            fields.put("idempotencyKey", request.idempotencyKey());
            fields.put("actor", request.actor());
            return fields;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> fields = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("Canonical JSON object keys must be strings");
                }
                fields.put(key, canonicalizeValue(entry.getValue()));
            }
            return fields;
        }
        if (value instanceof Set<?> set) {
            return set.stream().map(this::canonicalizeValue)
                    .sorted((left, right) -> canonicalJson(left).compareTo(canonicalJson(right))).toList();
        }
        if (value instanceof Collection<?> collection) {
            return collection.stream().map(this::canonicalizeValue).toList();
        }
        if (value != null && value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            List<Object> values = new ArrayList<>(length);
            for (int index = 0; index < length; index++) {
                values.add(canonicalizeValue(java.lang.reflect.Array.get(value, index)));
            }
            return values;
        }
        return value;
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            com.fasterxml.jackson.databind.node.ObjectNode sorted = mapper.createObjectNode();
            for (String name : names) {
                sorted.set(name, canonicalize(node.get(name)));
            }
            return sorted;
        }
        if (node.isArray()) {
            com.fasterxml.jackson.databind.node.ArrayNode sorted = mapper.createArrayNode();
            node.forEach(child -> sorted.add(canonicalize(child)));
            return sorted;
        }
        return node;
    }

    private String canonicalResultJson(String value) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Tool result JSON is blank");
        }
        try {
            JsonNode result = mapper.readTree(value);
            if (result == null) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Tool result JSON is empty");
            }
            return canonicalJson(result);
        } catch (JsonProcessingException error) {
            SuperAgentException failure = new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Tool result is not valid JSON");
            failure.initCause(error);
            throw failure;
        }
    }

    private String errorJson(SuperAgentException error) {
        if (error == null) {
            return null;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("code", error.getCode().name());
        value.put("message", error.getMessage());
        value.put("retryable", error.isRetryable());
        value.put("details", error.getDetails());
        return canonicalJson(value);
    }

    private SuperAgentException readError(String json) {
        if (json == null) {
            return null;
        }
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (JsonProcessingException error) {
            throw storageFailure("read run error", error);
        }
        String code = node.path("code").asText(null);
        if (code == null) {
            throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Stored run error has no code");
        }
        ErrorCode errorCode;
        try {
            errorCode = ErrorCode.valueOf(code);
        } catch (IllegalArgumentException error) {
            throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Stored run error has an unknown code");
        }
        Map<String, Object> details;
        try {
            details = node.hasNonNull("details")
                    ? mapper.convertValue(node.get("details"), MAP_TYPE) : Map.of();
        } catch (IllegalArgumentException error) {
            throw storageFailure("read run error details", error);
        }
        return new SuperAgentException(errorCode, node.path("message").asText(null),
                node.path("retryable").asBoolean(false), details);
    }

    private <T> T readValue(String json, Class<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (JsonProcessingException error) {
            throw storageFailure("read JSON", error);
        }
    }

    private <T> T readValue(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (JsonProcessingException error) {
            throw storageFailure("read JSON", error);
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null) {
            return Map.of();
        }
        try {
            Map<String, Object> value = mapper.readValue(json, MAP_TYPE);
            return value == null ? Map.of() : value;
        } catch (JsonProcessingException error) {
            throw storageFailure("read JSON map", error);
        }
    }

    private String hash(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "SHA-256 is unavailable");
        }
    }

    private static boolean isUniqueViolation(SQLException error) {
        return "23505".equals(error.getSQLState());
    }

    private static boolean isForeignKeyViolation(SQLException error) {
        return "23503".equals(error.getSQLState()) || "23506".equals(error.getSQLState());
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            failure.addSuppressed(rollbackError);
        }
    }

    private static SuperAgentException storageFailure(String operation, Exception error) {
        SuperAgentException failure = new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE,
                "Unable to " + operation);
        failure.initCause(error);
        return failure;
    }
}
