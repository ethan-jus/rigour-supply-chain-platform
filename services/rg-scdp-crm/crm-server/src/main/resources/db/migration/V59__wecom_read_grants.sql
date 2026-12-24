CREATE TABLE crm_wecom_read_head (
 tenant_id CHAR(36) NOT NULL,scope_key CHAR(64) NOT NULL,generation BIGINT NOT NULL,sequence_no BIGINT NOT NULL,
 batch_id CHAR(36) NOT NULL,digest CHAR(64) NOT NULL,identity_scope VARCHAR(192) NOT NULL,
 expires_ms BIGINT NOT NULL,verified_ms BIGINT NOT NULL,complete BOOLEAN NOT NULL,
 PRIMARY KEY(tenant_id,scope_key),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES crm_wecom_fence(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_read_employee (
 tenant_id CHAR(36) NOT NULL,scope_key CHAR(64) NOT NULL,employee_id VARCHAR(64) NOT NULL,
 binding_revision BIGINT NOT NULL,evidence JSON NOT NULL,
 PRIMARY KEY(tenant_id,scope_key,employee_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES crm_wecom_read_head(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_read_audit (
 tenant_id CHAR(36) NOT NULL,id CHAR(36) NOT NULL,actor_id VARCHAR(64) NOT NULL,
 store_id VARCHAR(64),local_id VARCHAR(64) NOT NULL,action_code VARCHAR(40) NOT NULL,
 outcome VARCHAR(32) NOT NULL,read_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,id),KEY ix_read_actor(tenant_id,actor_id,read_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- The rollback floor survives grant expiration and revocation.
CREATE TABLE crm_wecom_read_floor (
 tenant_id CHAR(36) NOT NULL,scope_key CHAR(64) NOT NULL,cutover_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
