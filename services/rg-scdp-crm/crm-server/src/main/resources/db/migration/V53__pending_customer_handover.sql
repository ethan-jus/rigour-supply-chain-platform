ALTER TABLE crm_store_ownership
    ADD COLUMN handover_to VARCHAR(50) NULL COMMENT '待接收交接的员工编码，归属结束后自动失效',
    ADD INDEX ix_pending_handover(tenant_id,handover_to,ended_at);
