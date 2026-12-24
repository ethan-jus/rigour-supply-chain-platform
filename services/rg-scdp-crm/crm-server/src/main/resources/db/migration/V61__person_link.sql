CREATE TABLE crm_match_selection_head (
 tenant_id VARCHAR(64) NOT NULL, selection_id CHAR(36) NOT NULL, revision BIGINT NOT NULL DEFAULT 0,
 conflict_digest CHAR(64), blocked BOOLEAN NOT NULL DEFAULT FALSE, PRIMARY KEY(tenant_id,selection_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_selection_inbox (
 tenant_id VARCHAR(64) NOT NULL, selection_id CHAR(36) NOT NULL, revision BIGINT NOT NULL,
 digest CHAR(64) NOT NULL, visit_id BIGINT NOT NULL, capture_id CHAR(36) NOT NULL,
 ownership_id BIGINT NOT NULL, store_id BIGINT NOT NULL, actor_id CHAR(36) NOT NULL,
 employee_id VARCHAR(64) NOT NULL, scope_key CHAR(64) NOT NULL, generation BIGINT NOT NULL,
 binding_revision BIGINT NOT NULL, identity_id BIGINT NOT NULL, source_type VARCHAR(16) NOT NULL,
 event_id CHAR(36), added_ms BIGINT NOT NULL, evidence CHAR(64) NOT NULL, cutoff_ms BIGINT NOT NULL,
 account_hash CHAR(64) NOT NULL, state VARCHAR(20) NOT NULL, received_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,selection_id,revision),
 KEY ix_inbox_store(tenant_id,store_id,state,selection_id),
 FOREIGN KEY(tenant_id,selection_id) REFERENCES crm_match_selection_head(tenant_id,selection_id),
 CHECK(state IN ('PENDING','QUARANTINED','CONFIRMED','SUPERSEDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_person_decision (
 tenant_id VARCHAR(64) NOT NULL, request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 actor_id VARCHAR(64) NOT NULL, command_hash CHAR(64) NOT NULL, version_hash CHAR(64) NOT NULL,
 identity_id BIGINT NOT NULL, contact_id BIGINT NOT NULL, store_id BIGINT NOT NULL,
 selection_id CHAR(36), selection_revision BIGINT, scope_key CHAR(64) NOT NULL, generation BIGINT NOT NULL,
 employee_id VARCHAR(64) NOT NULL, binding_revision BIGINT NOT NULL, added_at DATETIME(6) NOT NULL,
 reason VARCHAR(500) NOT NULL, confirmed_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,request_id), UNIQUE KEY uk_decision_selection(tenant_id,selection_id,selection_revision),
 FOREIGN KEY(tenant_id,selection_id,selection_revision) REFERENCES crm_match_selection_inbox(tenant_id,selection_id,revision),
 FOREIGN KEY(tenant_id,identity_id) REFERENCES crm_wecom_identity(tenant_id,id),
 FOREIGN KEY(tenant_id,store_id,contact_id) REFERENCES crm_store_contact(tenant_id,store_id,contact_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_identity_history (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, identity_id BIGINT NOT NULL,
 identity_scope VARBINARY(768) NOT NULL, identity_key CHAR(64) NOT NULL, contact_id BIGINT NOT NULL,
 started_at DATETIME(6) NOT NULL, ended_at DATETIME(6),
 current_identity BIGINT GENERATED ALWAYS AS (IF(ended_at IS NULL,identity_id,NULL)) STORED,
 PRIMARY KEY(tenant_id,id), UNIQUE KEY uk_person_current(tenant_id,current_identity),
 FOREIGN KEY(tenant_id,identity_id) REFERENCES crm_wecom_identity(tenant_id,id),
 FOREIGN KEY(tenant_id,contact_id) REFERENCES crm_contact_person(tenant_id,id),
 CHECK(ended_at IS NULL OR ended_at>=started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_assignment (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, contact_id BIGINT NOT NULL, store_id BIGINT NOT NULL,
 started_at DATETIME(6) NOT NULL, ended_at DATETIME(6),
 current_store BIGINT GENERATED ALWAYS AS (IF(ended_at IS NULL,store_id,NULL)) STORED,
 PRIMARY KEY(tenant_id,id), UNIQUE KEY uk_assignment(tenant_id,contact_id,current_store),
 FOREIGN KEY(tenant_id,store_id,contact_id) REFERENCES crm_store_contact(tenant_id,store_id,contact_id),
 CHECK(ended_at IS NULL OR ended_at>=started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
