CREATE TABLE sales_visit_wecom_selection (
 tenant_id BINARY(16) NOT NULL, selection_id CHAR(36) NOT NULL, capture_id BINARY(16) NOT NULL,
 visit_id VARCHAR(64) NOT NULL, ownership_id VARCHAR(64) NOT NULL, store_id VARCHAR(64) NOT NULL,
 employee_id VARCHAR(64) NOT NULL, scope_key CHAR(64) NOT NULL, binding_revision BIGINT NOT NULL,
 crm_identity_id VARCHAR(64) NOT NULL, source_type VARCHAR(20) NOT NULL, integration_candidate_id CHAR(36),
 actor_id CHAR(36) NOT NULL, request_id CHAR(36) NOT NULL, evidence_version CHAR(64) NOT NULL,
 selected_at DATETIME(6) NOT NULL, revision BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,selection_id), UNIQUE KEY uk_visit_choice(tenant_id,capture_id,visit_id,crm_identity_id),
 UNIQUE KEY uk_visit_request(tenant_id,actor_id,request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TABLE sales_visit_wecom_outbox (
 tenant_id BINARY(16) NOT NULL, selection_id CHAR(36) NOT NULL, revision BIGINT NOT NULL, state VARCHAR(16) NOT NULL,
 PRIMARY KEY(tenant_id,selection_id,revision), KEY ix_selection_delivery(state,tenant_id),
 FOREIGN KEY(tenant_id,selection_id) REFERENCES sales_visit_wecom_selection(tenant_id,selection_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TABLE sales_visit_wecom_watch (
 tenant_id BINARY(16) NOT NULL, capture_id BINARY(16) NOT NULL, cutoff_ms BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,capture_id), KEY ix_watch_end(cutoff_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
