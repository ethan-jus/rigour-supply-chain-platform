ALTER TABLE crm_store_lead ADD COLUMN submitter_department_id BIGINT NULL,
    ADD INDEX ix_lead_department_queue (tenant_id,submitter_department_id,status_code,submitted_at);
