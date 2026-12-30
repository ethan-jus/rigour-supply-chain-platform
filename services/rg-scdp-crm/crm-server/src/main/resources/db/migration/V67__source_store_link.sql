-- 分店标识只来自已签名的试算清单。旧批次的空标识表示整个账号。
ALTER TABLE crm_match_source
    ADD COLUMN branch_key VARCHAR(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '',
    DROP INDEX uk_match_interval,
    ADD UNIQUE KEY uk_match_branch_interval (tenant_id,run_id,binding_id,branch_key,from_ms,until_ms);

CREATE TABLE crm_source_store_link (
    tenant_id VARCHAR(64) NOT NULL,
    id CHAR(36) NOT NULL,
    connector_id BINARY(16) NOT NULL,
    source_system VARCHAR(32) NOT NULL,
    binding_id BINARY(16) NOT NULL,
    source_object_id VARCHAR(191) NOT NULL,
    source_code VARCHAR(191) NOT NULL,
    customer_id BIGINT NOT NULL,
    customer_code VARCHAR(50) NOT NULL,
    historical_codes JSON NOT NULL,
    store_id BIGINT NOT NULL,
    branch_key VARCHAR(96) NOT NULL,
    run_id CHAR(36) NOT NULL,
    match_source_id CHAR(36) NOT NULL,
    evidence_version CHAR(64) NOT NULL,
    effective_from BIGINT NOT NULL COMMENT 'UTC epoch ms inclusive',
    effective_to BIGINT NOT NULL COMMENT 'UTC epoch ms exclusive',
    status VARCHAR(16) NOT NULL,
    revision BIGINT NOT NULL,
    approved_by CHAR(36) NOT NULL,
    approved_at DATETIME(6) NOT NULL,
    approval_reason VARCHAR(240) NOT NULL,
    revoked_by CHAR(36),
    revoked_at DATETIME(6),
    revoke_reason VARCHAR(240),
    PRIMARY KEY (tenant_id,id),
    KEY ix_link_period (tenant_id,binding_id,status,branch_key,effective_from,effective_to),
    KEY ix_link_store (tenant_id,store_id,status),
    KEY ix_link_customer (tenant_id,customer_id,status),
    KEY ix_link_code (tenant_id,source_code,status),
    FOREIGN KEY (tenant_id,store_id) REFERENCES crm_store_master(tenant_id,id),
    FOREIGN KEY (tenant_id,match_source_id) REFERENCES crm_match_source(tenant_id,id),
    CHECK (source_system='DINGHUOBAO' AND effective_from>=0 AND effective_from<effective_to),
    CHECK (status IN ('ACTIVE','REVOKED') AND revision>=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_source_store_change (
    tenant_id VARCHAR(64) NOT NULL,
    link_id CHAR(36) NOT NULL,
    revision BIGINT NOT NULL,
    before_value JSON,
    after_value JSON NOT NULL,
    actor_id CHAR(36) NOT NULL,
    reason VARCHAR(240) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id,link_id,revision),
    FOREIGN KEY (tenant_id,link_id) REFERENCES crm_source_store_link(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
