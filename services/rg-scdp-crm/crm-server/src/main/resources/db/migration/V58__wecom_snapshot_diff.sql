CREATE TABLE crm_wecom_snapshot_run (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,scope_key CHAR(64) NOT NULL,employee_key CHAR(64) NOT NULL,
 epoch BIGINT NOT NULL,run_digest CHAR(64) NOT NULL,state VARCHAR(24) NOT NULL,root_digest CHAR(64) NOT NULL,
 row_count INT NOT NULL DEFAULT 0,seal_digest CHAR(64),started_at DATETIME(6) NOT NULL,finished_at DATETIME(6),
 PRIMARY KEY(tenant_id,run_id),UNIQUE KEY uk_crm_snapshot_epoch(tenant_id,scope_key,employee_key,epoch),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES crm_wecom_fence(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_snapshot_page (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,page_no INT NOT NULL,identity_key CHAR(64) NOT NULL,
 page_hash CHAR(64) NOT NULL,key_version VARCHAR(32) NOT NULL,ciphertext MEDIUMBLOB NOT NULL,
 is_removal BOOLEAN NOT NULL,version BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,run_id,page_no),UNIQUE KEY uk_crm_snapshot_id(tenant_id,run_id,identity_key),
 FOREIGN KEY(tenant_id,run_id) REFERENCES crm_wecom_snapshot_run(tenant_id,run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_snapshot_receipt (
 tenant_id CHAR(36) NOT NULL,run_id CHAR(36) NOT NULL,page_no INT NOT NULL,
 result VARCHAR(24) NOT NULL,revision BIGINT NOT NULL,applied_digest CHAR(64) NOT NULL,created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,run_id,page_no),
 FOREIGN KEY(tenant_id,run_id,page_no) REFERENCES crm_wecom_snapshot_page(tenant_id,run_id,page_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- Serializes even a proven absence with a delayed single-customer write.
CREATE TABLE crm_wecom_identity_floor (
 tenant_id CHAR(36) NOT NULL,identity_key CHAR(64) NOT NULL,revision BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,identity_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
