ALTER TABLE crm_store_master
    DROP CHECK crm_store_master_chk_2,
    ADD CONSTRAINT ck_store_archive_state CHECK (record_status IN ('ACTIVE','SUSPENDED','CLOSED','MERGED','DELETED'));

CREATE INDEX ix_store_lead_history ON crm_store_event(tenant_id,object_type,object_id,occurred_at,id);
