ALTER TABLE wecom_event_stream ADD snapshot_epoch BIGINT NOT NULL DEFAULT 0;

CREATE TABLE wecom_snapshot_run (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,scope_key CHAR(64) NOT NULL,
 identity_key CHAR(64) NOT NULL,employee_key CHAR(64) NOT NULL,epoch BIGINT NOT NULL,
 generation BIGINT NOT NULL,binding_revision BIGINT NOT NULL,mode VARCHAR(16) NOT NULL,
 h0 BIGINT NOT NULL,h1 BIGINT,lease_until DATETIME(6) NOT NULL,started_at DATETIME(6) NOT NULL,
 finished_at DATETIME(6),state VARCHAR(24) NOT NULL,error_code VARCHAR(48),
 list_digest CHAR(64),row_count INT NOT NULL DEFAULT 0,root_digest CHAR(64),
 PRIMARY KEY(tenant_id,run_id),UNIQUE KEY uk_snapshot_epoch(tenant_id,identity_key,employee_key,epoch),
 KEY ix_snapshot_resume(tenant_id,scope_key,state,lease_until),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key),
 FOREIGN KEY(tenant_id,identity_key,employee_key) REFERENCES wecom_event_stream(tenant_id,identity_key,employee_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_snapshot_page (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,pass_no INT NOT NULL,page_no INT NOT NULL,
 previous_hash CHAR(64) NOT NULL,page_hash CHAR(64) NOT NULL,key_version VARCHAR(32) NOT NULL,
 ciphertext MEDIUMBLOB NOT NULL,terminal BOOLEAN NOT NULL,
 PRIMARY KEY(tenant_id,run_id,pass_no,page_no),
 FOREIGN KEY(tenant_id,run_id) REFERENCES wecom_snapshot_run(tenant_id,run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_snapshot_item (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,item_no INT NOT NULL,identity_hash CHAR(64) NOT NULL,
 external_key CHAR(64) NOT NULL,page_hash CHAR(64) NOT NULL,key_version VARCHAR(32) NOT NULL,
 ciphertext MEDIUMBLOB NOT NULL,version BIGINT NOT NULL,arrivals BIGINT NOT NULL,
 outcome VARCHAR(24),proof_hash CHAR(64),revision BIGINT,
 PRIMARY KEY(tenant_id,run_id,item_no),UNIQUE KEY uk_snapshot_item(tenant_id,run_id,identity_hash),
 KEY ix_snapshot_external(tenant_id,run_id,external_key),
 FOREIGN KEY(tenant_id,run_id) REFERENCES wecom_snapshot_run(tenant_id,run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_snapshot_replay (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,event_id CHAR(36) NOT NULL,
 stream_seq BIGINT NOT NULL,kind VARCHAR(24) NOT NULL,revision BIGINT,proof_hash CHAR(64),
 PRIMARY KEY(tenant_id,run_id,event_id),KEY ix_snapshot_gap(tenant_id,run_id,kind,stream_seq),
 FOREIGN KEY(tenant_id,run_id) REFERENCES wecom_snapshot_run(tenant_id,run_id),
 FOREIGN KEY(tenant_id,event_id) REFERENCES wecom_event_inbox(tenant_id,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
