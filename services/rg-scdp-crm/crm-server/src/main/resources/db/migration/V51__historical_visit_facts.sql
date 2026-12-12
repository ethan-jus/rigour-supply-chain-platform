-- A historical submission has no CRM ownership cycle or app-verified distance.
ALTER TABLE crm_visit
    MODIFY ownership_id BIGINT NULL,
    MODIFY checkin_longitude DECIMAL(10,7) NULL,
    MODIFY checkin_latitude DECIMAL(10,7) NULL,
    MODIFY distance_meters DECIMAL(10,2) NULL,
    ADD CONSTRAINT ck_crm_visit_native_capture CHECK (
        (review_source <=> 'TEMPORARY_H5') OR
        (ownership_id IS NOT NULL AND checkin_longitude IS NOT NULL AND checkin_latitude IS NOT NULL AND distance_meters IS NOT NULL)
    );
