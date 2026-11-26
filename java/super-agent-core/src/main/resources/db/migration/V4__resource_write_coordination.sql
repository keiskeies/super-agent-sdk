CREATE TABLE sa_resource_write_gates (
    tenant_id VARCHAR(255) PRIMARY KEY,
    version BIGINT NOT NULL,
    CONSTRAINT ck_sa_resource_write_gates_version CHECK (version >= 0)
);

CREATE TABLE sa_resource_write_locks (
    tenant_id VARCHAR(255) NOT NULL,
    resource_type VARCHAR(255) NOT NULL,
    resource_id VARCHAR(255) NOT NULL,
    owner_id VARCHAR(255) NOT NULL,
    fencing_token BIGINT NOT NULL,
    expires_at VARCHAR(64) NOT NULL,
    PRIMARY KEY (tenant_id, resource_type, resource_id, owner_id),
    CONSTRAINT ck_sa_resource_write_locks_fencing_token CHECK (fencing_token > 0)
);
