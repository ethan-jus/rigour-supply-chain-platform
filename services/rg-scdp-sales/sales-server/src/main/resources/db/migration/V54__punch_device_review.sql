ALTER TABLE sales_punch_event
    ADD COLUMN device_review_state VARCHAR(32) NULL,
    ADD COLUMN expected_device_hash VARCHAR(128) NULL,
    ADD COLUMN device_peer_punch_id BINARY(16) NULL,
    ADD COLUMN device_shared_today BOOLEAN NOT NULL DEFAULT FALSE,
    ADD INDEX ix_punch_device_pending (device_review_state,server_received_at,id),
    ADD INDEX ix_punch_device_time (tenant_id,device_id_hash,server_received_at);

CREATE TABLE sales_punch_device_binding (
    id BINARY(16) NOT NULL PRIMARY KEY,
    tenant_id BINARY(16) NOT NULL,
    sales_profile_id BINARY(16) NOT NULL,
    device_hash VARCHAR(128) NOT NULL,
    anchor_punch_id BINARY(16) NOT NULL,
    effective_from DATETIME(6) NOT NULL,
    effective_to DATETIME(6) NULL,
    active_slot TINYINT GENERATED ALWAYS AS (IF(effective_to IS NULL,1,NULL)) STORED,
    source VARCHAR(16) NOT NULL,
    actor_id BINARY(16) NULL,
    reason VARCHAR(500) NULL,
    UNIQUE KEY uk_punch_usual_profile (tenant_id,sales_profile_id,active_slot),
    UNIQUE KEY uk_punch_usual_device (tenant_id,device_hash,active_slot),
    KEY ix_punch_binding_history (tenant_id,sales_profile_id,effective_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- Orders background decisions and manual changes across service replicas.
-- Login and attendance writers never acquire this lock.
CREATE TABLE sales_punch_device_review_lock (id TINYINT NOT NULL PRIMARY KEY)
    ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
INSERT INTO sales_punch_device_review_lock (id) VALUES (1);
