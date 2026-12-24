CREATE TABLE sales_match_effect_inbox (
 tenant_id VARCHAR(64) NOT NULL, stream_key CHAR(64) NOT NULL, revision BIGINT NOT NULL,
 correction_id CHAR(36) NOT NULL, digest CHAR(64) NOT NULL, applied_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,stream_key,revision), UNIQUE KEY uk_effect_once(tenant_id,correction_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
