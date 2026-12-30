-- 离职待分配客户原归属扩展 + 企微离职继承批次与逐客状态追踪表
ALTER TABLE crm_wecom_unassigned
    ADD COLUMN handover_employee_code VARCHAR(64) NULL,
    ADD COLUMN handover_name VARCHAR(128) NULL,
    ADD COLUMN handover_department_id VARCHAR(64) NULL,
    ADD COLUMN handover_department_name VARCHAR(128) NULL;

CREATE TABLE crm_wecom_transfer_batch (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    mode VARCHAR(32) NOT NULL,
    handover_userid VARCHAR(128) NULL,
    skip_existing_sales TINYINT(1) NOT NULL DEFAULT 1,
    total_count INT NOT NULL,
    accepted_count INT NOT NULL,
    failed_count INT NOT NULL,
    operator_user_id VARCHAR(64) NOT NULL,
    operator_name VARCHAR(128) NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_wecom_transfer_batch_tenant_time (tenant_id, created_at DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_transfer_item (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    batch_id BIGINT NOT NULL,
    identity_id BIGINT NOT NULL,
    external_userid VARCHAR(192) NOT NULL,
    customer_name VARCHAR(128) NULL,
    display_id VARCHAR(64) NULL,
    handover_userid VARCHAR(128) NOT NULL,
    handover_name VARCHAR(128) NULL,
    handover_department_name VARCHAR(128) NULL,
    takeover_employee_id VARCHAR(64) NULL,
    takeover_userid VARCHAR(128) NOT NULL,
    takeover_name VARCHAR(128) NULL,
    takeover_department_name VARCHAR(128) NULL,
    submit_errcode INT NOT NULL DEFAULT 0,
    submit_errmsg VARCHAR(255) NULL,
    takeover_status VARCHAR(32) NOT NULL,
    takeover_time DATETIME(6) NULL,
    last_synced_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_wecom_transfer_item_batch (tenant_id, batch_id, id),
    KEY idx_wecom_transfer_item_identity (tenant_id, identity_id, created_at DESC),
    KEY idx_wecom_transfer_item_pair (tenant_id, handover_userid, takeover_userid, takeover_status),
    CONSTRAINT fk_wecom_transfer_item_batch FOREIGN KEY (batch_id) REFERENCES crm_wecom_transfer_batch (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
