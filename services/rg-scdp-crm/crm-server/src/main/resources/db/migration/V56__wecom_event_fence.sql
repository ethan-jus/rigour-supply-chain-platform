CREATE TABLE crm_wecom_fence (
 tenant_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL, generation BIGINT NOT NULL, paused BOOLEAN NOT NULL,
 updated_at DATETIME(6) NOT NULL, PRIMARY KEY(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_grant (
 tenant_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL, employee_key CHAR(64) NOT NULL,
 generation BIGINT NOT NULL, binding_revision BIGINT NOT NULL, expires_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,scope_key,employee_key),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES crm_wecom_fence(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_delivery (
 tenant_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL, event_id CHAR(36) NOT NULL,
 command_hash CHAR(64) NOT NULL, applied_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,scope_key,event_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES crm_wecom_fence(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- Once this tenant has an acknowledged fence, a configuration rollback cannot reopen legacy writes.
CREATE TABLE crm_wecom_cutover (
 tenant_id CHAR(36) NOT NULL PRIMARY KEY, fenced BOOLEAN NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
