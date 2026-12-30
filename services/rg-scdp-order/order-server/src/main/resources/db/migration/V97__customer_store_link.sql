-- CRM 核定关系在订单服务的只读投影。每个客户至多有一家当前门店，不维护第二份门店档案。
CREATE TABLE order_customer_store_link (
    tenant_id VARCHAR(64) NOT NULL,
    customer_id BIGINT NOT NULL,
    link_id CHAR(36) NOT NULL,
    batch_id CHAR(36) NOT NULL,
    store_id BIGINT NOT NULL,
    store_name VARCHAR(200) NOT NULL,
    effective_from BIGINT NOT NULL,
    effective_to BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    PRIMARY KEY (tenant_id,customer_id),
    UNIQUE KEY uk_order_store_link (tenant_id,link_id),
    KEY ix_order_store_batch (tenant_id,batch_id),
    CHECK (effective_from>=0 AND effective_from<effective_to AND status IN ('ACTIVE','REVOKED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- store_link_id 非空表示仅归店，不能走授权提单、私海保护期或成交事实投递。
ALTER TABLE order_sales_order
    ADD COLUMN store_link_id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL,
    ADD KEY ix_order_store_link (tenant_id,store_link_id),
    ADD CONSTRAINT ck_order_customer_store_link CHECK (
        store_link_id IS NULL OR (store_id IS NOT NULL
        AND ownership_id IS NULL AND store_request_id IS NULL AND store_submission_status IS NULL
        AND store_effective_at IS NULL AND crm_fact_revision=0)
    );
