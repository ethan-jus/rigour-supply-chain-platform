CREATE TABLE wecom_scope_head (
 tenant_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL,
 corp_id VARCHAR(192) NOT NULL,
 corp_key VARBINARY(768) GENERATED ALWAYS AS (CAST(corp_id AS BINARY)) STORED, agent_id VARCHAR(64) NOT NULL,
 scope_id VARCHAR(64) NOT NULL, generation BIGINT NOT NULL DEFAULT 0,
 last_success_run CHAR(36), latest_attempt CHAR(36), paused BOOLEAN NOT NULL DEFAULT TRUE,
 PRIMARY KEY(tenant_id,scope_key), KEY ix_wecom_corp(tenant_id,corp_key,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scope_run (
 tenant_id CHAR(36) NOT NULL, run_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL,
 request_id CHAR(36) NOT NULL, actor_id CHAR(36) NOT NULL, command_hash CHAR(64) NOT NULL,
 generation BIGINT NOT NULL, started_at DATETIME(6) NOT NULL, finished_at DATETIME(6),
 state VARCHAR(24) NOT NULL, error_code VARCHAR(40), hr_version BIGINT, complete BOOLEAN NOT NULL DEFAULT FALSE,
 staff_count INT, roster_hash CHAR(64), approval_reason VARCHAR(256),
 PRIMARY KEY(tenant_id,run_id), UNIQUE KEY uk_scope_request(tenant_id,request_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES wecom_scope_head(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_scope_member (
 tenant_id CHAR(36) NOT NULL, run_id CHAR(36) NOT NULL, member_no INT NOT NULL,
 employee_id VARCHAR(64), employee_code VARCHAR(64), employee_name VARCHAR(128),
 department_id VARCHAR(64), department_name VARCHAR(128), employee_revision BIGINT,
 userid VARCHAR(192),
 user_key VARBINARY(768) GENERATED ALWAYS AS (CAST(userid AS BINARY)) STORED, binding_revision BIGINT NOT NULL,
 visible BOOLEAN NOT NULL, activated BOOLEAN NOT NULL, follow_enabled BOOLEAN NOT NULL,
 reason VARCHAR(32) NOT NULL, PRIMARY KEY(tenant_id,run_id,member_no),
 UNIQUE KEY uk_member_employee(tenant_id,run_id,employee_id),
 KEY ix_member_account(tenant_id,run_id,user_key),
 FOREIGN KEY(tenant_id,run_id) REFERENCES wecom_scope_run(tenant_id,run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE wecom_employee_binding (
 tenant_id CHAR(36) NOT NULL, binding_id CHAR(36) NOT NULL, corp_id VARCHAR(192) NOT NULL,
 corp_key VARBINARY(768) GENERATED ALWAYS AS (CAST(corp_id AS BINARY)) STORED,
 userid VARCHAR(192) NOT NULL,
 user_key VARBINARY(768) GENERATED ALWAYS AS (CAST(userid AS BINARY)) STORED, employee_id VARCHAR(64) NOT NULL, revision BIGINT NOT NULL,
 effective_from DATETIME(6) NOT NULL, effective_to DATETIME(6),
 live TINYINT GENERATED ALWAYS AS (IF(effective_to IS NULL,1,NULL)) STORED,
 actor_id CHAR(36) NOT NULL, request_id CHAR(36) NOT NULL, command_hash CHAR(64) NOT NULL,
 run_id CHAR(36) NOT NULL, evidence_type VARCHAR(32) NOT NULL, evidence VARCHAR(256) NOT NULL,
 PRIMARY KEY(tenant_id,binding_id), UNIQUE KEY uk_binding_request(tenant_id,request_id),
 UNIQUE KEY uk_binding_user(tenant_id,corp_key,user_key,live),
 UNIQUE KEY uk_binding_employee(tenant_id,corp_key,employee_id,live),
 FOREIGN KEY(tenant_id,run_id) REFERENCES wecom_scope_run(tenant_id,run_id),
 CHECK (CHAR_LENGTH(userid)>0 AND CHAR_LENGTH(userid)=CHAR_LENGTH(TRIM(userid)) AND NOT REGEXP_LIKE(userid,'[[:cntrl:]]')),
 CHECK (CHAR_LENGTH(corp_id)>0 AND CHAR_LENGTH(corp_id)=CHAR_LENGTH(TRIM(corp_id)) AND NOT REGEXP_LIKE(corp_id,'[[:cntrl:]]')),
 CHECK (effective_to IS NULL OR effective_to>=effective_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
