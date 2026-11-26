CREATE TABLE sa_storage_health (
    namespace VARCHAR(255) PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    updated_at VARCHAR(64) NOT NULL,
    detail VARCHAR(1024),
    CONSTRAINT ck_sa_storage_health_status CHECK (status IN ('OK', 'DEGRADED'))
);

INSERT INTO sa_storage_health (namespace, status, updated_at, detail)
VALUES ('super_agent', 'OK', CAST(CURRENT_TIMESTAMP AS VARCHAR(64)), NULL);
