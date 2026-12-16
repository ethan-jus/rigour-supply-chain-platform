ALTER TABLE crm_visit
    DROP CHECK ck_crm_visit_native_capture,
    ADD COLUMN offline_capture TINYINT NOT NULL DEFAULT 0 COMMENT '离线采集，须人工复核',
    ADD CONSTRAINT ck_crm_visit_location CHECK (
        (review_source <=> 'TEMPORARY_H5') OR
        (ownership_id IS NOT NULL AND (
            (checkin_longitude IS NOT NULL AND checkin_latitude IS NOT NULL AND distance_meters IS NOT NULL)
            OR (offline_capture=1 AND capture_ref IS NOT NULL AND checkin_longitude IS NULL AND checkin_latitude IS NULL AND distance_meters IS NULL)
        ))
    );
