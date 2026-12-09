ALTER TABLE crm_visit ADD COLUMN recording_silent_duration_ms BIGINT NULL;
ALTER TABLE crm_visit_appeal
    ADD COLUMN recording_review_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN reviewed_recording_version CHAR(64) NULL;
