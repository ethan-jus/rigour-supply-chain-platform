CREATE TABLE wecom_observation (
 tenant_id CHAR(36) NOT NULL, identity_key CHAR(64) NOT NULL, external_key CHAR(64) NOT NULL,
 version BIGINT NOT NULL DEFAULT 0, arrivals BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(tenant_id,identity_key,external_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_delta_outbox (
 tenant_id CHAR(36) NOT NULL, delivery_id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL,
 scope_key CHAR(64) NOT NULL, identity_key CHAR(64) NOT NULL, external_key CHAR(64) NOT NULL,
 version BIGINT NOT NULL, content_hash CHAR(64) NOT NULL, key_version VARCHAR(32) NOT NULL,
 ciphertext MEDIUMBLOB NOT NULL, created_at DATETIME(6) NOT NULL, acknowledged_at DATETIME(6),
 PRIMARY KEY(tenant_id,delivery_id), UNIQUE KEY uk_delta_version(tenant_id,identity_key,external_key,version),
 FOREIGN KEY(tenant_id,event_id) REFERENCES wecom_event_inbox(tenant_id,event_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

ALTER TABLE wecom_refresh_request
 ADD attempt INT NOT NULL DEFAULT 0, ADD lease_id CHAR(36), ADD lease_until DATETIME(6),
 ADD next_attempt_at DATETIME(6) NOT NULL DEFAULT '1970-01-01 00:00:00', ADD error_code VARCHAR(48),
 ADD KEY ix_refresh_due(tenant_id,scope_key,state,next_attempt_at);
