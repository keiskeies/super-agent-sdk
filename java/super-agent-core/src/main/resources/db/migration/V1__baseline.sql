CREATE TABLE sa_sessions (
    session_id VARCHAR(255) PRIMARY KEY,
    tenant_id VARCHAR(255) NOT NULL,
    actor_json TEXT NOT NULL,
    created_at VARCHAR(64) NOT NULL,
    metadata_json TEXT NOT NULL
);

CREATE TABLE sa_session_idempotency (
    tenant_id VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    session_id VARCHAR(255) NOT NULL,
    PRIMARY KEY (tenant_id, idempotency_key),
    CONSTRAINT fk_sa_session_idempotency_session
        FOREIGN KEY (session_id) REFERENCES sa_sessions (session_id)
);

CREATE TABLE sa_runs (
    run_id VARCHAR(255) PRIMARY KEY,
    session_id VARCHAR(255) NOT NULL,
    parent_run_id VARCHAR(255),
    agent_id VARCHAR(255) NOT NULL,
    status VARCHAR(32) NOT NULL,
    request_json TEXT NOT NULL,
    config_fingerprint VARCHAR(255),
    sequence BIGINT NOT NULL,
    last_fencing_token BIGINT NOT NULL DEFAULT 0,
    created_at VARCHAR(64) NOT NULL,
    updated_at VARCHAR(64) NOT NULL,
    error_json TEXT,
    CONSTRAINT ck_sa_runs_sequence CHECK (sequence >= 0),
    CONSTRAINT ck_sa_runs_fencing_token CHECK (last_fencing_token >= 0),
    CONSTRAINT fk_sa_runs_session
        FOREIGN KEY (session_id) REFERENCES sa_sessions (session_id)
);

CREATE TABLE sa_run_leases (
    run_id VARCHAR(255) PRIMARY KEY,
    owner_id VARCHAR(255) NOT NULL,
    fencing_token BIGINT NOT NULL,
    expires_at VARCHAR(64) NOT NULL,
    CONSTRAINT ck_sa_run_leases_fencing_token CHECK (fencing_token > 0),
    CONSTRAINT fk_sa_run_leases_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE INDEX idx_sa_run_leases_owner_id ON sa_run_leases (owner_id);
CREATE INDEX idx_sa_run_leases_expires_at ON sa_run_leases (expires_at);

CREATE TABLE sa_run_idempotency (
    tenant_id VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    run_id VARCHAR(255) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    PRIMARY KEY (tenant_id, idempotency_key),
    CONSTRAINT fk_sa_run_idempotency_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE TABLE sa_events (
    event_id VARCHAR(255) PRIMARY KEY,
    run_id VARCHAR(255) NOT NULL,
    schema_version INTEGER NOT NULL,
    sequence BIGINT NOT NULL,
    event_type VARCHAR(255) NOT NULL,
    event_timestamp VARCHAR(64) NOT NULL,
    trace_id VARCHAR(255),
    payload_json TEXT NOT NULL,
    CONSTRAINT ck_sa_events_sequence CHECK (sequence > 0),
    CONSTRAINT uq_sa_events_run_sequence UNIQUE (run_id, sequence),
    CONSTRAINT fk_sa_events_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE TABLE sa_approvals (
    approval_id VARCHAR(255) PRIMARY KEY,
    run_id VARCHAR(255) NOT NULL,
    tool_call_id VARCHAR(255) NOT NULL,
    tool_name VARCHAR(255) NOT NULL,
    action_hash VARCHAR(255) NOT NULL,
    status VARCHAR(32) NOT NULL,
    expires_at VARCHAR(64),
    reason VARCHAR(1024),
    requested_by_json TEXT,
    agent_id VARCHAR(255),
    resource_type VARCHAR(255),
    resource_id VARCHAR(255),
    decided_by_json TEXT,
    decision_reason VARCHAR(1024),
    CONSTRAINT fk_sa_approvals_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE TABLE sa_tool_executions (
    run_id VARCHAR(255) NOT NULL,
    tool_call_id VARCHAR(255) PRIMARY KEY,
    capability_id VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL,
    arguments_json TEXT NOT NULL,
    idempotency_key VARCHAR(255),
    dispatch_phase VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    result_json TEXT,
    created_at VARCHAR(64) NOT NULL,
    updated_at VARCHAR(64) NOT NULL,
    CONSTRAINT fk_sa_tool_executions_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE TABLE sa_tool_executions_v2 (
    run_id VARCHAR(255) NOT NULL,
    tool_call_id VARCHAR(255) NOT NULL,
    capability_id VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL,
    arguments_json TEXT NOT NULL,
    idempotency_key VARCHAR(255),
    dispatch_phase VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    result_json TEXT,
    created_at VARCHAR(64) NOT NULL,
    updated_at VARCHAR(64) NOT NULL,
    PRIMARY KEY (run_id, tool_call_id),
    CONSTRAINT fk_sa_tool_executions_v2_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE TABLE sa_tool_idempotency (
    tenant_id VARCHAR(191) NOT NULL,
    capability_id VARCHAR(255) NOT NULL,
    idempotency_scope_hash CHAR(64) NOT NULL,
    business_key CHAR(64) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    result_json TEXT,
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
);

CREATE TABLE sa_tool_outcomes (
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
    result_json TEXT,
    created_at VARCHAR(64) NOT NULL,
    updated_at VARCHAR(64) NOT NULL,
    PRIMARY KEY (run_id, tool_call_id),
    CONSTRAINT ck_sa_tool_outcomes_status
        CHECK (status IN ('PENDING', 'RESOLVED')),
    CONSTRAINT fk_sa_tool_outcomes_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE INDEX idx_sa_tool_outcomes_pending
    ON sa_tool_outcomes (status, deadline, created_at, run_id, tool_call_id);

CREATE TABLE sa_run_checkpoints (
    run_id VARCHAR(255) PRIMARY KEY,
    config_fingerprint VARCHAR(255),
    agent_id VARCHAR(255) NOT NULL,
    depth INTEGER NOT NULL,
    next_step INTEGER NOT NULL,
    messages_json TEXT NOT NULL,
    pending_tool_calls_json TEXT NOT NULL,
    next_tool_index INTEGER NOT NULL,
    usage_json TEXT NOT NULL,
    deadline VARCHAR(64) NOT NULL,
    selected_skills_json TEXT NOT NULL DEFAULT '[]',
    CONSTRAINT fk_sa_run_checkpoints_run
        FOREIGN KEY (run_id) REFERENCES sa_runs (run_id)
);

CREATE TABLE sa_binary_files (
    id VARCHAR(64) PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    tenant_id VARCHAR(255) NOT NULL,
    session_id VARCHAR(255) NOT NULL,
    run_id VARCHAR(255),
    name VARCHAR(255) NOT NULL,
    mime_type VARCHAR(255) NOT NULL,
    size BIGINT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    content BYTEA NOT NULL,
    created_at VARCHAR(64) NOT NULL,
    expires_at VARCHAR(64) NOT NULL,
    CONSTRAINT ck_sa_binary_kind CHECK (kind IN ('ATTACHMENT', 'ARTIFACT')),
    CONSTRAINT ck_sa_binary_size CHECK (size > 0),
    CONSTRAINT ck_sa_binary_owner CHECK (
        (kind = 'ATTACHMENT' AND run_id IS NULL)
        OR (kind = 'ARTIFACT' AND run_id IS NOT NULL)
    ),
    CONSTRAINT ck_sa_binary_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_sa_binary_tenant_session
    ON sa_binary_files (tenant_id, session_id, kind, expires_at);
CREATE INDEX idx_sa_binary_run ON sa_binary_files (run_id, kind, expires_at);
CREATE INDEX idx_sa_binary_expiry ON sa_binary_files (expires_at, kind);

CREATE TABLE sa_web_credentials (
    token_hash CHAR(64) PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    actor_json TEXT NOT NULL,
    parent_origin VARCHAR(1024) NOT NULL,
    entry_agent VARCHAR(255) NOT NULL,
    context_json TEXT NOT NULL,
    session_id VARCHAR(255),
    expires_at VARCHAR(64) NOT NULL
);
