ALTER TABLE wecom_scope_head ADD read_sequence BIGINT NOT NULL DEFAULT 0,
 ADD read_due DATETIME(6) NULL;
CREATE INDEX ix_snapshot_read ON wecom_snapshot_run(tenant_id,scope_key,employee_key,binding_revision,state,finished_at);
