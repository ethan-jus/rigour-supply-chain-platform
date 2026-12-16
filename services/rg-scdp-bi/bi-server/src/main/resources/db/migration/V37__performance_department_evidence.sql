CREATE TABLE bi_hr_employee_assignment (
    tenant_id VARCHAR(64) NOT NULL,
    id BIGINT NOT NULL,
    employee_code VARCHAR(64) NOT NULL,
    department_id BIGINT NOT NULL,
    effective_from DATETIME(6) NOT NULL,
    effective_to DATETIME(6) NULL,
    PRIMARY KEY (tenant_id, id),
    KEY ix_assignment_employee_time (tenant_id, employee_code, effective_from, effective_to)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

ALTER TABLE bi_sales_order_fact
    ADD COLUMN performance_department_id BIGINT NULL COMMENT '员工任职或已冻结的业绩部门 ID',
    ADD COLUMN department_basis VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci
        NOT NULL DEFAULT 'REVIEW' COMMENT 'FROZEN/ASSIGNMENT/REVIEW，待核保留历史部门';
ALTER TABLE bi_sales_payment_fact
    ADD COLUMN performance_department_id BIGINT NULL COMMENT '员工任职或已冻结的业绩部门 ID',
    ADD COLUMN department_basis VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci
        NOT NULL DEFAULT 'REVIEW' COMMENT 'PAYMENT/REVIEW，待核保留历史部门';
