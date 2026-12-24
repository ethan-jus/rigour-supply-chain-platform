-- Never infer missing generation or relationship data for selections made before cutover.
ALTER TABLE sales_visit_wecom_selection
 ADD scope_generation BIGINT, ADD account_hash CHAR(64), ADD cutoff_ms BIGINT, ADD added_ms BIGINT;
ALTER TABLE sales_visit_wecom_outbox
 ADD next_attempt DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 ADD attempts INT NOT NULL DEFAULT 0, ADD receipt_hash CHAR(64),
 ADD KEY ix_selection_due(tenant_id,state,next_attempt,selection_id);
