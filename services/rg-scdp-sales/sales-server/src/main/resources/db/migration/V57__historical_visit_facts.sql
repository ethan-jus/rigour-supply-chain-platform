-- Preserve the original employee without issuing a login or creating an attendance day.
ALTER TABLE sales_profile DROP CHECK ck_sales_profile_employee_reference,
    ADD CONSTRAINT ck_sales_profile_employee_reference_v2 CHECK (
        (employee_id IS NOT NULL AND platform_user_id IS NULL AND hr_employee_id IS NULL AND hr_employee_code IS NULL)
        OR (employee_id IS NULL AND hr_employee_id IS NOT NULL AND hr_employee_id > 0 AND hr_employee_code IS NOT NULL
            AND (platform_user_id IS NOT NULL OR status = 'HISTORY_ONLY'))
    );
ALTER TABLE sales_visit
    MODIFY work_day_id BINARY(16) NULL,
    MODIFY visit_policy_version_id BINARY(16) NULL,
    ADD CONSTRAINT ck_sales_visit_native_capture CHECK (
        (final_reason_code <=> 'TEMPORARY_H5') OR (work_day_id IS NOT NULL AND visit_policy_version_id IS NOT NULL)
    );
