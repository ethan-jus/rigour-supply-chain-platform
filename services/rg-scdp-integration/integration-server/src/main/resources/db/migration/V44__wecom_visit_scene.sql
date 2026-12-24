CREATE TABLE wecom_scene_quota (
 tenant_id CHAR(36) NOT NULL, app_key CHAR(64) NOT NULL, next_ms BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,app_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scene_slot (
 tenant_id CHAR(36) NOT NULL, slot_key CHAR(64) NOT NULL, scope_key CHAR(64) NOT NULL,
 employee_id VARCHAR(64) NOT NULL, binding_revision BIGINT NOT NULL, store_id VARCHAR(64) NOT NULL,
 capture_id CHAR(36) NOT NULL, visit_id VARCHAR(64) NOT NULL, ownership_id VARCHAR(64) NOT NULL,
 current_id CHAR(36), ended BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY(tenant_id,slot_key), UNIQUE KEY uk_slot(tenant_id,scope_key,employee_id,binding_revision,store_id,visit_id,capture_id,ownership_id),
 KEY ix_scene_end(tenant_id,capture_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scene_config (
 tenant_id CHAR(36) NOT NULL, id CHAR(36) NOT NULL, app_key CHAR(64) NOT NULL, slot_key CHAR(64) NOT NULL,
 scope_key CHAR(64) NOT NULL, generation BIGINT NOT NULL, state_hash CHAR(64) NOT NULL,
 phase VARCHAR(20) NOT NULL, created_ms BIGINT NOT NULL, expires_ms BIGINT NOT NULL,
 lease_ms BIGINT NOT NULL, config_hash CHAR(64), receipt BLOB, activated BOOLEAN NOT NULL DEFAULT FALSE, revision BIGINT NOT NULL DEFAULT 1,
 PRIMARY KEY(tenant_id,id), UNIQUE KEY uk_scene_state(tenant_id,state_hash),
 UNIQUE KEY uk_scene_config(tenant_id,app_key,config_hash), KEY ix_scene_due(tenant_id,scope_key,phase,expires_ms),
 KEY ix_scene_usage(tenant_id,app_key,phase),
 FOREIGN KEY(tenant_id,slot_key) REFERENCES wecom_scene_slot(tenant_id,slot_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scene_request (
 tenant_id CHAR(36) NOT NULL, actor_id CHAR(36) NOT NULL, request_id CHAR(36) NOT NULL,
 slot_key CHAR(64) NOT NULL, scene_id CHAR(36) NOT NULL,
 PRIMARY KEY(tenant_id,actor_id,request_id),
 FOREIGN KEY(tenant_id,scene_id) REFERENCES wecom_scene_config(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scene_job (
 tenant_id CHAR(36) NOT NULL, scene_id CHAR(36) NOT NULL, phase VARCHAR(20) NOT NULL,
 due_ms BIGINT NOT NULL, attempts INT NOT NULL, revision BIGINT NOT NULL, reason VARCHAR(40), retried_by CHAR(36),
 PRIMARY KEY(tenant_id,scene_id), KEY ix_scene_retry(tenant_id,phase,due_ms),
 FOREIGN KEY(tenant_id,scene_id) REFERENCES wecom_scene_config(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scene_candidate (
 tenant_id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL, state_hash CHAR(64) NOT NULL,
 identity_hash CHAR(64) NOT NULL, PRIMARY KEY(tenant_id,event_id), KEY ix_scene_signal(tenant_id,state_hash,event_id),
 FOREIGN KEY(tenant_id,event_id) REFERENCES wecom_event_inbox(tenant_id,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- Serializes visit end even if its notification arrives before reservation.
CREATE TABLE wecom_scene_visit (
 tenant_id CHAR(36) NOT NULL, capture_id CHAR(36) NOT NULL, ended BOOLEAN NOT NULL,
 PRIMARY KEY(tenant_id,capture_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
