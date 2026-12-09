ALTER TABLE sales_work_interruption
    ADD COLUMN location_session_id BINARY(16) NULL,
    ADD INDEX idx_interruption_session (tenant_id, location_session_id, ended_at);
