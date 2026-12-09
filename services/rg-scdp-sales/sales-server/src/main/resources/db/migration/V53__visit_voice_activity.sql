ALTER TABLE sales_visit ADD COLUMN recording_no_speech_limit TINYINT UNSIGNED NULL;

ALTER TABLE sales_recording_clip
    ADD COLUMN voice_measured_ms BIGINT NULL,
    ADD COLUMN no_speech_ms BIGINT NULL,
    ADD COLUMN no_speech_ranges JSON NULL,
    ADD COLUMN voice_scan_after DATETIME(6) NULL,
    ADD COLUMN voice_scan_lease BINARY(16) NULL,
    ADD COLUMN voice_scan_attempts TINYINT UNSIGNED NOT NULL DEFAULT 0,
    ADD INDEX idx_voice_backfill (no_speech_ms, upload_status, created_at);

ALTER TABLE sales_visit_speaker_context ADD COLUMN speaker_match_revision TINYINT NOT NULL DEFAULT 1;
