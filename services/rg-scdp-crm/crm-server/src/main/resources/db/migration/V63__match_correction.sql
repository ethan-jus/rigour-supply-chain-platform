CREATE TABLE crm_match_correction_preview (
 tenant_id VARCHAR(64) NOT NULL, token_hash CHAR(64) NOT NULL, actor_id VARCHAR(64) NOT NULL,
 plan_hash CHAR(64) NOT NULL, expires_at DATETIME(6) NOT NULL, consumed_at DATETIME(6),
 PRIMARY KEY(tenant_id,token_hash), KEY ix_correction_preview_expiry(expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_correction_guard (
 tenant_id VARCHAR(64) NOT NULL, object_key CHAR(64) NOT NULL, pending_id CHAR(36),
 revision BIGINT NOT NULL DEFAULT 0, PRIMARY KEY(tenant_id,object_key),
 KEY ix_correction_pending(tenant_id,pending_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_correction (
 tenant_id VARCHAR(64) NOT NULL, id CHAR(36) NOT NULL, stream_key CHAR(64) NOT NULL,
 request_id CHAR(36) NOT NULL, actor_id VARCHAR(64) NOT NULL, request_hash CHAR(64) NOT NULL,
 decision_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, previous_id CHAR(36),
 direction VARCHAR(16) NOT NULL, kind VARCHAR(16) NOT NULL, source_code VARCHAR(16) NOT NULL,
 identity_id BIGINT NOT NULL, old_store BIGINT NOT NULL, new_store BIGINT NOT NULL,
 current_store BIGINT NOT NULL, current_person BIGINT NOT NULL, effective_ms BIGINT NOT NULL, previous_ms BIGINT NOT NULL,
 old_person BIGINT NOT NULL, new_person BIGINT NOT NULL, from_ms BIGINT NOT NULL, until_ms BIGINT NOT NULL,
 reason VARCHAR(500) NOT NULL, revision BIGINT NOT NULL, version BIGINT NOT NULL DEFAULT 1,
 plan_hash CHAR(64) NOT NULL, after_hash CHAR(64) NOT NULL, snapshot_hash CHAR(64) NOT NULL,
 state VARCHAR(16) NOT NULL, created_at DATETIME(6) NOT NULL, closed_at DATETIME(6),
 PRIMARY KEY(tenant_id,id), UNIQUE KEY uk_correction_request(tenant_id,request_id),
 UNIQUE KEY uk_correction_revision(tenant_id,stream_key,revision),
 KEY ix_corrected_store(tenant_id,new_store,decision_id), KEY ix_corrected_decision(tenant_id,decision_id,revision),
 FOREIGN KEY(tenant_id,decision_id) REFERENCES crm_match_person_decision(tenant_id,request_id),
 FOREIGN KEY(tenant_id,previous_id) REFERENCES crm_match_correction(tenant_id,id),
 FOREIGN KEY(tenant_id,identity_id) REFERENCES crm_wecom_identity(tenant_id,id),
 FOREIGN KEY(tenant_id,old_store,old_person) REFERENCES crm_store_contact(tenant_id,store_id,contact_id),
 FOREIGN KEY(tenant_id,new_store,new_person) REFERENCES crm_store_contact(tenant_id,store_id,contact_id),
 CHECK(from_ms<until_ms), CHECK(state IN ('PENDING','DISPATCHING','PARTIAL','DEAD','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_correction_exclusion (
 tenant_id VARCHAR(64) NOT NULL, correction_id CHAR(36) NOT NULL, identity_id BIGINT NOT NULL,
 store_id BIGINT NOT NULL, contact_id BIGINT NOT NULL, added_ms BIGINT NOT NULL, released_by CHAR(36),
 PRIMARY KEY(tenant_id,correction_id), KEY ix_correction_excluded(tenant_id,identity_id,store_id,contact_id,added_ms),
 FOREIGN KEY(tenant_id,correction_id) REFERENCES crm_match_correction(tenant_id,id),
 FOREIGN KEY(tenant_id,released_by) REFERENCES crm_match_correction(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_effect_outbox (
 tenant_id VARCHAR(64) NOT NULL, correction_id CHAR(36) NOT NULL, target VARCHAR(12) NOT NULL,
 revision BIGINT NOT NULL, from_ms BIGINT NOT NULL, until_ms BIGINT NOT NULL, payload VARBINARY(4096) NOT NULL,
 digest CHAR(64) NOT NULL, state VARCHAR(12) NOT NULL, attempts INT NOT NULL DEFAULT 0,
 next_at DATETIME(6) NOT NULL, lease_id CHAR(36), ack_at DATETIME(6), receipt CHAR(64),
 PRIMARY KEY(tenant_id,correction_id,target,revision,from_ms,until_ms),
 KEY ix_effect_schedule(state,next_at), FOREIGN KEY(tenant_id,correction_id) REFERENCES crm_match_correction(tenant_id,id),
 CHECK(target IN ('CRM','SALES')), CHECK(state IN ('PENDING','SENDING','DEAD','ACK'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_effect_replay (
 tenant_id VARCHAR(64) NOT NULL, correction_id CHAR(36) NOT NULL, version BIGINT NOT NULL,
 actor_id VARCHAR(64) NOT NULL, reason VARCHAR(500) NOT NULL, replayed_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,correction_id,version),
 FOREIGN KEY(tenant_id,correction_id) REFERENCES crm_match_correction(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_effect_inbox (
 tenant_id VARCHAR(64) NOT NULL, stream_key CHAR(64) NOT NULL, revision BIGINT NOT NULL,
 correction_id CHAR(36) NOT NULL, digest CHAR(64) NOT NULL, applied_at DATETIME(6) NOT NULL,
 PRIMARY KEY(tenant_id,stream_key,revision), UNIQUE KEY uk_effect_once(tenant_id,correction_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_match_correction_referral (
 tenant_id VARCHAR(64) NOT NULL, decision_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 revision_hash CHAR(64) NOT NULL, submitted_by VARCHAR(64) NOT NULL, submitted_at DATETIME(6) NOT NULL,
 kind VARCHAR(16) NOT NULL, resolved_by CHAR(36),
 PRIMARY KEY(tenant_id,decision_id,revision_hash),
 FOREIGN KEY(tenant_id,decision_id) REFERENCES crm_match_person_decision(tenant_id,request_id),
 FOREIGN KEY(tenant_id,resolved_by) REFERENCES crm_match_correction(tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
