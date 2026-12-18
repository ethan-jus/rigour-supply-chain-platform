-- 只读台账的历史证据。独立于冻结归属、工资、回款和订单原始记录。
CREATE TABLE order_register_history_department (
    tenant_id VARCHAR(64) NOT NULL,
    order_id BIGINT NOT NULL,
    employee_code VARCHAR(50) NULL,
    order_date DATETIME(6) NOT NULL,
    department_id BIGINT NOT NULL,
    department_name VARCHAR(160) NOT NULL,
    basis VARCHAR(24) NOT NULL,
    evidence_key VARCHAR(128) NOT NULL,
    captured_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id, order_id),
    KEY ix_history_department (tenant_id, department_id, order_id),
    CHECK (basis IN ('PUBLISHED_DEPARTMENT','PUBLISHED_CITY'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
