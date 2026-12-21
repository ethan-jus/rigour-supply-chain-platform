-- 保留来源资金单和原额。每张已确认红冲只能核销一次，原收款可以分次退。
CREATE TABLE IF NOT EXISTS order_dhb_receipt_reversal (
    tenant_id VARCHAR(64) NOT NULL,
    connector_id CHAR(36) NOT NULL,
    reversal_no VARCHAR(128) NOT NULL,
    source_no VARCHAR(128) NOT NULL,
    order_id BIGINT NOT NULL,
    payment_id BIGINT NOT NULL,
    receipt_no VARCHAR(128) NOT NULL,
    gross_amount DECIMAL(24,6) NOT NULL,
    reversed_amount DECIMAL(24,6) NOT NULL,
    order_net_paid DECIMAL(24,6) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    applied_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id,connector_id,reversal_no),
    KEY ix_dhb_reversal_receipt (tenant_id,connector_id,receipt_no),
    KEY ix_dhb_reversal_payment (tenant_id,payment_id),
    KEY ix_dhb_reversal_order (tenant_id,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
