-- One committed watermark and the account/HR mapping used by both CRM and BI.
CREATE TABLE crm_wecom_directory (
 tenant_id VARCHAR(64) PRIMARY KEY, generation BIGINT NOT NULL, roster JSON NOT NULL,
 excluded_test_code VARCHAR(64), summary JSON NOT NULL, company VARCHAR(192) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

ALTER TABLE crm_wecom_relation ADD directory_digest CHAR(64);
-- A departure date is not an addition date. Preserve completed assignments separately.
CREATE TABLE crm_wecom_unassigned (
 tenant_id VARCHAR(64) NOT NULL, identity_id BIGINT NOT NULL, handover_userid VARBINARY(256) NOT NULL,
 dimission_time DATETIME(6) NOT NULL, first_seen BIGINT NOT NULL, resolved BIGINT,
 PRIMARY KEY(tenant_id,identity_id,handover_userid,dimission_time),
 FOREIGN KEY (tenant_id,identity_id) REFERENCES crm_wecom_identity(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
