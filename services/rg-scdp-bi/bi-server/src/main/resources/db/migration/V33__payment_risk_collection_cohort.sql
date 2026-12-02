CREATE TABLE bi_collection_cohort (
    tenant_id VARCHAR(64) NOT NULL, recognized_on DATE NOT NULL,
    ready BOOLEAN NOT NULL DEFAULT FALSE, locked_at DATETIME(6),
    PRIMARY KEY (tenant_id, recognized_on)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE bi_collection_member (
    tenant_id VARCHAR(64) NOT NULL, recognized_on DATE NOT NULL, order_id BIGINT NOT NULL,
    order_no VARCHAR(50), customer_name VARCHAR(200), order_day DATE NOT NULL,
    owner_name VARCHAR(100), region_name VARCHAR(160), risk_level VARCHAR(8) NOT NULL,
    opening_amount DECIMAL(24,6) NOT NULL,
    PRIMARY KEY (tenant_id, recognized_on, order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE VIEW bi_order_entered_cash AS
SELECT a.tenant_id,a.order_id,a.id,p.created_time entered_at,a.amount
  FROM bi_cash_application a JOIN bi_cash_receipt r
    ON r.tenant_id=a.tenant_id AND r.id=UNHEX(a.cash_key)
  JOIN bi_source_order_order_payment_record p
    ON p.tenant_id COLLATE utf8mb4_general_ci=a.tenant_id AND p.id=a.id AND p.order_id=a.order_id
 WHERE a.verified=1 AND r.verified=1 AND p.deleted=0 AND p.created_time IS NOT NULL;
