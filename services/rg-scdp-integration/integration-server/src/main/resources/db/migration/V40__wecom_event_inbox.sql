CREATE TABLE wecom_event_stream (
 tenant_id CHAR(36) NOT NULL, identity_key CHAR(64) NOT NULL, employee_key CHAR(64) NOT NULL,
 high_seq BIGINT NOT NULL DEFAULT 0, watermark BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(tenant_id,identity_key,employee_key), CHECK(watermark<=high_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_event_inbox (
 tenant_id CHAR(36) NOT NULL, identity_key CHAR(64) NOT NULL, event_id CHAR(36) NOT NULL,
 route_id CHAR(64) NOT NULL, scope_key CHAR(64), source_key CHAR(64) NOT NULL, payload_digest CHAR(64) NOT NULL,
 kind VARCHAR(64) NOT NULL, change_type VARCHAR(64) NOT NULL, event_time BIGINT NOT NULL,
 received_at DATETIME(6) NOT NULL, employee_key CHAR(64) NOT NULL, external_key CHAR(64) NOT NULL,
 generation BIGINT NOT NULL, binding_revision BIGINT NOT NULL, stream_seq BIGINT NOT NULL,
 ciphertext BLOB NOT NULL, key_version VARCHAR(32) NOT NULL, uncertain BOOLEAN NOT NULL,
 state VARCHAR(32) NOT NULL, attempt INT NOT NULL DEFAULT 0, next_attempt_at DATETIME(6) NOT NULL,
 lease_id CHAR(36), lease_until DATETIME(6), error_code VARCHAR(48), finished_at DATETIME(6),
 revision BIGINT NOT NULL DEFAULT 1, duplicates BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(tenant_id,event_id), UNIQUE KEY uk_event_source(tenant_id,identity_key,source_key),
 UNIQUE KEY uk_event_seq(tenant_id,identity_key,employee_key,stream_seq),
 KEY ix_event_chain(tenant_id,identity_key,employee_key,external_key,stream_seq,state),
 KEY ix_event_due(tenant_id,identity_key,state,next_attempt_at),
 KEY ix_event_lease(tenant_id,identity_key,state,lease_until),
 KEY ix_event_ops(tenant_id,scope_key,received_at,event_id),
 FOREIGN KEY(tenant_id,identity_key,employee_key) REFERENCES wecom_event_stream(tenant_id,identity_key,employee_key),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_event_attempt (
 tenant_id CHAR(36) NOT NULL, id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL,
 attempt INT NOT NULL, actor_id CHAR(36), request_id CHAR(36), command_hash CHAR(64),
 lease_id CHAR(36), outcome VARCHAR(48) NOT NULL, evidence VARCHAR(256), created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,id), UNIQUE KEY uk_event_command(tenant_id,request_id),
 KEY ix_attempt(tenant_id,event_id,created_at),
 FOREIGN KEY(tenant_id,event_id) REFERENCES wecom_event_inbox(tenant_id,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_event_conflict (
 tenant_id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL, payload_digest CHAR(64) NOT NULL,
 ciphertext BLOB NOT NULL, key_version VARCHAR(32) NOT NULL, created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,event_id,payload_digest),
 FOREIGN KEY(tenant_id,event_id) REFERENCES wecom_event_inbox(tenant_id,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scope_notice (
 tenant_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL, generation BIGINT NOT NULL,
 paused BOOLEAN NOT NULL, created_at DATETIME(6) NOT NULL, acknowledged_at DATETIME(6),
 attempt INT NOT NULL DEFAULT 0, next_attempt_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,scope_key,generation), KEY ix_notice_due(acknowledged_at,next_attempt_at),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

INSERT INTO wecom_scope_notice(tenant_id,scope_key,generation,paused,created_at,next_attempt_at)
SELECT tenant_id,scope_key,generation,paused,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM wecom_scope_head WHERE generation>0;

CREATE TABLE wecom_refresh_request (
 tenant_id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL, generation BIGINT NOT NULL,
 scope_key CHAR(64) NOT NULL, binding_revision BIGINT NOT NULL,
 job_id CHAR(36) NOT NULL, state VARCHAR(32) NOT NULL, created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,event_id,generation), UNIQUE KEY uk_refresh(tenant_id,job_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key),
 FOREIGN KEY(tenant_id,event_id) REFERENCES wecom_event_inbox(tenant_id,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
