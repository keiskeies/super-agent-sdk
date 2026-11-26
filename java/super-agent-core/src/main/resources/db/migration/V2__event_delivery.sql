ALTER TABLE sa_events ADD COLUMN session_id VARCHAR(255);
ALTER TABLE sa_events ADD COLUMN agent_id VARCHAR(255);
ALTER TABLE sa_events ADD COLUMN parent_run_id VARCHAR(255);
ALTER TABLE sa_events ADD COLUMN child_run_id VARCHAR(255);
ALTER TABLE sa_events ADD COLUMN parent_tool_call_id VARCHAR(255);
ALTER TABLE sa_events ADD COLUMN payload_hash VARCHAR(255);

-- Run metadata is authoritative for the envelope fields that can be recovered.
-- Child/tool ancestry and payload hashes cannot be inferred safely and remain NULL.
UPDATE sa_events
SET session_id = (
        SELECT r.session_id FROM sa_runs r WHERE r.run_id = sa_events.run_id
    ),
    agent_id = (
        SELECT r.agent_id FROM sa_runs r WHERE r.run_id = sa_events.run_id
    ),
    parent_run_id = (
        SELECT r.parent_run_id FROM sa_runs r WHERE r.run_id = sa_events.run_id
    );

CREATE TABLE sa_event_outbox (
    event_id VARCHAR(255) PRIMARY KEY,
    topic VARCHAR(255) NOT NULL,
    aggregate_id VARCHAR(255) NOT NULL,
    payload_json TEXT NOT NULL,
    created_at VARCHAR(64) NOT NULL
);

CREATE TABLE sa_event_deliveries (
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
    CONSTRAINT fk_sa_event_deliveries_outbox
        FOREIGN KEY (event_id) REFERENCES sa_event_outbox (event_id),
    CONSTRAINT ck_sa_event_deliveries_status
        CHECK (status IN ('PENDING', 'DELIVERED', 'DEAD'))
);

CREATE TABLE sa_event_inbox (
    consumer VARCHAR(255) NOT NULL,
    event_id VARCHAR(255) NOT NULL,
    processed_at VARCHAR(64) NOT NULL,
    PRIMARY KEY (consumer, event_id),
    CONSTRAINT fk_sa_event_inbox_outbox
        FOREIGN KEY (event_id) REFERENCES sa_event_outbox (event_id)
);

CREATE INDEX idx_sa_event_outbox_created_at
    ON sa_event_outbox (created_at, event_id);
CREATE INDEX idx_sa_event_deliveries_status_lease
    ON sa_event_deliveries (status, lease_expires_at, event_id, consumer);
CREATE INDEX idx_sa_event_deliveries_consumer_status
    ON sa_event_deliveries (consumer, status, lease_expires_at);
CREATE INDEX idx_sa_event_inbox_event_id
    ON sa_event_inbox (event_id);
