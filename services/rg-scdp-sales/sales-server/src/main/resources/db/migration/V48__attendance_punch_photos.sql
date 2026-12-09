ALTER TABLE sales_field_policy
    ADD COLUMN check_in_photo_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN check_out_photo_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN photo_rule_revision BIGINT NOT NULL DEFAULT 0;

ALTER TABLE sales_punch_event
    ADD COLUMN photo_required BOOLEAN NULL,
    ADD COLUMN photo_object_key VARCHAR(512) NULL,
    ADD COLUMN photo_media_type VARCHAR(64) NULL,
    ADD COLUMN photo_sha256 CHAR(64) NULL;
