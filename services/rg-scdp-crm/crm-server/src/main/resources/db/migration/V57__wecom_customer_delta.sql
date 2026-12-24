-- Fail before altering existing tables if a live interval is ambiguous. Never remove history.
CREATE TEMPORARY TABLE wecom_active_check (
 tenant_id VARCHAR(64) NOT NULL, identity_id BIGINT NOT NULL, employee_id VARCHAR(64) NOT NULL,
 PRIMARY KEY(tenant_id,identity_id,employee_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
INSERT INTO wecom_active_check SELECT tenant_id,identity_id,employee_id FROM crm_wecom_relation WHERE active=1;
DROP TEMPORARY TABLE wecom_active_check;

ALTER TABLE crm_wecom_relation
 ADD active_flag TINYINT GENERATED ALWAYS AS (IF(active=1,1,NULL)) STORED,
 ADD UNIQUE KEY uk_wecom_active(tenant_id,identity_id,employee_id,active_flag),
 ADD auth_scope CHAR(64), ADD binding_revision BIGINT, ADD observation_version BIGINT NOT NULL DEFAULT 0,
 ADD last_event_seq BIGINT NOT NULL DEFAULT 0, ADD ended_at DATETIME(6), ADD end_basis VARCHAR(48), ADD source_type VARCHAR(32);

ALTER TABLE crm_wecom_identity
 ADD identity_scope VARCHAR(192), ADD external_userid VARCHAR(192), ADD avatar_url VARCHAR(2048),
 ADD identity_scope_bytes VARBINARY(768) GENERATED ALWAYS AS (CAST(identity_scope AS BINARY)) STORED,
 ADD external_userid_bytes VARBINARY(768) GENERATED ALWAYS AS (CAST(external_userid AS BINARY)) STORED,
 ADD UNIQUE KEY uk_wecom_original(tenant_id,identity_scope_bytes,external_userid_bytes),
 ADD observation_version BIGINT NOT NULL DEFAULT 0, ADD name_version BIGINT NOT NULL DEFAULT 0,
 ADD avatar_version BIGINT NOT NULL DEFAULT 0, ADD observed_at DATETIME(6), ADD avatar_observed_at DATETIME(6);

CREATE TABLE crm_wecom_relation_detail (
 tenant_id VARCHAR(64) NOT NULL, identity_id BIGINT NOT NULL, employee_id VARCHAR(64) NOT NULL,
 added_at DATETIME(6) NOT NULL, key_version VARCHAR(32) NOT NULL, ciphertext MEDIUMBLOB NOT NULL,
 PRIMARY KEY(tenant_id,identity_id,employee_id,added_at),
 FOREIGN KEY(tenant_id,identity_id,employee_id,added_at) REFERENCES crm_wecom_relation(tenant_id,identity_id,employee_id,added_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_delta_receipt (
 tenant_id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL,
 refresh_id CHAR(36) NOT NULL, revision BIGINT NOT NULL, command_hash CHAR(64) NOT NULL,
 PRIMARY KEY(tenant_id,event_id),
 FOREIGN KEY(tenant_id,scope_key) REFERENCES crm_wecom_fence(tenant_id,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_delta_rejection (
 tenant_id CHAR(36) NOT NULL, event_id CHAR(36) NOT NULL, scope_key CHAR(64) NOT NULL,
 command_hash CHAR(64) NOT NULL, reason VARCHAR(48) NOT NULL, rejected_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,event_id,scope_key,command_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
