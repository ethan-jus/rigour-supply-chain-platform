-- Independent evidence only. No customer, ownership, contact, transaction or source binding is updated.
CREATE TABLE crm_match_run (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, city CHAR(6) NOT NULL,
 source_code VARCHAR(32) NOT NULL, watermark BIGINT NOT NULL, rule_version VARCHAR(32) NOT NULL,
 area_version VARCHAR(32) NOT NULL, manifest_hash CHAR(64) NOT NULL, index_version CHAR(64) NOT NULL,
 expected INT NOT NULL, processed INT NOT NULL DEFAULT 0, state VARCHAR(16) NOT NULL,
 created_at DATETIME(6) NOT NULL, completed_at DATETIME(6),
 PRIMARY KEY(tenant_id,id),
 UNIQUE KEY uk_city_batch(tenant_id,city,source_code,watermark,rule_version),
 KEY ix_latest_match(tenant_id,city,source_code,rule_version,state,watermark),
 CHECK(processed>=0 AND processed<=expected), CHECK(state IN ('STAGING','COMPLETE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_source (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, run_id CHAR(36) NOT NULL,
 binding_id BINARY(16) NOT NULL, binding_revision BIGINT NOT NULL, payload_hash CHAR(64) NOT NULL,
 area_code CHAR(6) NOT NULL, from_ms BIGINT NOT NULL, until_ms BIGINT NOT NULL, transaction_ms BIGINT NOT NULL,
 order_count INT UNSIGNED NOT NULL, source_hash CHAR(64) NOT NULL, sealed_source MEDIUMBLOB NOT NULL,
 state VARCHAR(16) NOT NULL, reason VARCHAR(48) NOT NULL, evidence_version CHAR(64) NOT NULL,
 PRIMARY KEY(tenant_id,id),
 UNIQUE KEY uk_match_interval(tenant_id,run_id,binding_id,from_ms,until_ms),
 KEY ix_match_result(tenant_id,run_id,state,id),
 FOREIGN KEY(tenant_id,run_id) REFERENCES crm_match_run(tenant_id,id),
 CHECK(from_ms<=transaction_ms AND transaction_ms<until_ms),
 CHECK(state IN ('RECOMMEND','REVIEW','UNMATCHED','REUSE','STALE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_candidate (
 tenant_id VARCHAR(64) NOT NULL, source_id CHAR(36) NOT NULL, store_id BIGINT NOT NULL,
 evidence_version CHAR(64) NOT NULL, store_revision BIGINT NOT NULL, position_no INT NOT NULL,
 reasons VARCHAR(240) NOT NULL, distance_m INT, phone_version CHAR(64),
 PRIMARY KEY(tenant_id,source_id,store_id,evidence_version),
 UNIQUE KEY uk_match_order(tenant_id,source_id,position_no),
 FOREIGN KEY(tenant_id,source_id) REFERENCES crm_match_source(tenant_id,id),
 FOREIGN KEY(tenant_id,store_id) REFERENCES crm_store_master(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_access (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, actor_id CHAR(36) NOT NULL,
 action_code VARCHAR(40) NOT NULL, run_id CHAR(36), outcome VARCHAR(16) NOT NULL, occurred_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,id), KEY ix_match_audit(tenant_id,actor_id,occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
