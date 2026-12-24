-- V61 crm_match_assignment is a person's employment interval. Dispatch history has its own key.
CREATE TABLE crm_match_case (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, group_key CHAR(64) NOT NULL,
 kind VARCHAR(16) NOT NULL, city CHAR(6) NOT NULL, source_code VARCHAR(24) NOT NULL,
 store_id BIGINT NOT NULL, identity_id BIGINT NOT NULL, candidate_id BIGINT,
 selection_id CHAR(36), selection_revision BIGINT, parent_id CHAR(36),
 from_ms BIGINT NOT NULL, until_ms BIGINT NOT NULL, fingerprint CHAR(64) NOT NULL,
 state VARCHAR(20) NOT NULL, reason VARCHAR(40) NOT NULL, revision BIGINT NOT NULL,
 created_at DATETIME(6) NOT NULL, decided_at DATETIME(6),
 PRIMARY KEY(tenant_id,id), UNIQUE KEY uk_review_group(tenant_id,group_key),
 KEY ix_review_city(tenant_id,city,state,id), KEY ix_review_store(tenant_id,store_id,state,id),
 FOREIGN KEY(tenant_id,store_id) REFERENCES crm_store_master(tenant_id,id),
 FOREIGN KEY(tenant_id,identity_id) REFERENCES crm_wecom_identity(tenant_id,id),
 FOREIGN KEY(tenant_id,selection_id,selection_revision) REFERENCES crm_match_selection_inbox(tenant_id,selection_id,revision),
 FOREIGN KEY(tenant_id,parent_id) REFERENCES crm_match_case(tenant_id,id),
 CHECK (from_ms<until_ms), CHECK(state IN ('OPEN','HELD','OPERATIONS','CONFIRMED','EXCLUDED','REPLACED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_evidence (
 tenant_id VARCHAR(64) NOT NULL, case_id CHAR(36) NOT NULL, reference_key CHAR(64) NOT NULL,
 selection_id CHAR(36), selection_revision BIGINT, fingerprint CHAR(64) NOT NULL, recorded_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,case_id,reference_key,fingerprint),
 KEY ix_review_reference(tenant_id,selection_id,selection_revision),
 FOREIGN KEY(tenant_id,case_id) REFERENCES crm_match_case(tenant_id,id),
 FOREIGN KEY(tenant_id,selection_id,selection_revision) REFERENCES crm_match_selection_inbox(tenant_id,selection_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_assignment (
 tenant_id VARCHAR(64) NOT NULL, case_id CHAR(36) NOT NULL, revision BIGINT NOT NULL,
 employee_id VARCHAR(64), route VARCHAR(24) NOT NULL, started_at DATETIME(6) NOT NULL, ended_at DATETIME(6),
 current_case CHAR(36) GENERATED ALWAYS AS (IF(ended_at IS NULL,case_id,NULL)) STORED,
 PRIMARY KEY(tenant_id,case_id,revision), UNIQUE KEY uk_review_seat(tenant_id,current_case),
 KEY ix_review_employee(tenant_id,employee_id,current_case),
 FOREIGN KEY(tenant_id,case_id) REFERENCES crm_match_case(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_negative (
 tenant_id VARCHAR(64) NOT NULL, negative_key CHAR(64) NOT NULL, case_id CHAR(36) NOT NULL,
 revision BIGINT NOT NULL, source_code VARCHAR(24) NOT NULL, source_key CHAR(64) NOT NULL, kind VARCHAR(16) NOT NULL,
 store_id BIGINT NOT NULL, candidate_id BIGINT, identity_domain VARBINARY(768) NOT NULL, identity_key CHAR(64) NOT NULL,
 from_ms BIGINT NOT NULL, until_ms BIGINT NOT NULL, fingerprint CHAR(64) NOT NULL,
 rejected_at DATETIME(6) NOT NULL, released_at DATETIME(6), release_reason VARCHAR(48),
 current_key CHAR(64) GENERATED ALWAYS AS (IF(released_at IS NULL,negative_key,NULL)) STORED,
 PRIMARY KEY(tenant_id,case_id,revision), UNIQUE KEY uk_review_negative(tenant_id,current_key),
 FOREIGN KEY(tenant_id,case_id) REFERENCES crm_match_case(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_request (
 tenant_id VARCHAR(64) NOT NULL, request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 actor_id VARCHAR(64) NOT NULL, command_hash CHAR(64) NOT NULL, result_json JSON, created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_preview (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, actor_id VARCHAR(64) NOT NULL, request_digest CHAR(64) NOT NULL,
 impact_digest CHAR(64) NOT NULL, expires_at DATETIME(6) NOT NULL, consumed_at DATETIME(6),
 PRIMARY KEY(tenant_id,id), KEY ix_review_expiry(tenant_id,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_decision (
 tenant_id VARCHAR(64) NOT NULL, case_id CHAR(36) NOT NULL, revision BIGINT NOT NULL,
 request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 action_code VARCHAR(24) NOT NULL, reason VARCHAR(500) NOT NULL, actor_id VARCHAR(64) NOT NULL,
 fingerprint CHAR(64) NOT NULL, decided_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,case_id,revision), FOREIGN KEY(tenant_id,case_id) REFERENCES crm_match_case(tenant_id,id),
 FOREIGN KEY(tenant_id,request_id) REFERENCES crm_match_case_request(tenant_id,request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_case_parent (
 tenant_id VARCHAR(64) NOT NULL, child_id CHAR(36) NOT NULL, parent_id CHAR(36) NOT NULL,
 PRIMARY KEY(tenant_id,child_id,parent_id),
 FOREIGN KEY(tenant_id,child_id) REFERENCES crm_match_case(tenant_id,id),
 FOREIGN KEY(tenant_id,parent_id) REFERENCES crm_match_case(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
