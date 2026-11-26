ALTER TABLE sa_sessions ADD COLUMN archived_at VARCHAR(64);

CREATE TABLE sa_retention_gate (
    gate_id VARCHAR(64) PRIMARY KEY,
    updated_at VARCHAR(64) NOT NULL,
    CONSTRAINT ck_sa_retention_gate_singleton CHECK (gate_id = 'default')
);

INSERT INTO sa_retention_gate (gate_id, updated_at)
VALUES ('default', '1970-01-01T00:00:00Z');

CREATE INDEX idx_sa_sessions_archived_at ON sa_sessions (archived_at, session_id);
CREATE INDEX idx_sa_event_deliveries_delivered_at
    ON sa_event_deliveries (status, delivered_at, event_id, consumer);
CREATE INDEX idx_sa_event_deliveries_dead_updated_at
    ON sa_event_deliveries (status, updated_at, event_id, consumer);
CREATE INDEX idx_sa_event_inbox_processed_at ON sa_event_inbox (processed_at, event_id, consumer);
CREATE INDEX idx_sa_tool_outcomes_retention
    ON sa_tool_outcomes (status, updated_at, session_id, run_id, tool_call_id);
