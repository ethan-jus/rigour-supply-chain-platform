-- 一行对应一笔有效回款贡献，随订单服务完整快照替换，可反映撤销、重新结清和归属更正。
CREATE TABLE IF NOT EXISTS bi_settlement_contribution (
 id BIGINT NOT NULL,tenant_id VARCHAR(64) NOT NULL,order_id BIGINT NOT NULL,
 owner_code VARCHAR(64),owner_name VARCHAR(128),department_id BIGINT,settled_at DATETIME(6) NOT NULL,
 contribution DECIMAL(24,6) NOT NULL,needs_review TINYINT NOT NULL,refund_at DATETIME(6),
 PRIMARY KEY(tenant_id,id),KEY idx_settlement_period(tenant_id,settled_at,owner_code),
 KEY idx_settlement_order(tenant_id,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
