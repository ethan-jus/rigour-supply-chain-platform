CREATE TABLE IF NOT EXISTS order_receipt_duplicate_decision (
    tenant_id VARCHAR(64) NOT NULL,
    connector_id CHAR(36) NOT NULL,
    receipt_no VARCHAR(128) NOT NULL,
    source_checksum CHAR(64) NOT NULL,
    retained_receipt_no VARCHAR(128) NOT NULL,
    evidence VARCHAR(500) NOT NULL,
    decided_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id,connector_id,receipt_no,source_checksum)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
