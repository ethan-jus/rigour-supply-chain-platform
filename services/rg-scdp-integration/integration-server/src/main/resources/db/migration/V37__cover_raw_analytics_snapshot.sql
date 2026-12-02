-- BI 每页校验来源版本并按 id 翻页；覆盖实际投影，避免反复回表读取大体积原始报文。
ALTER TABLE integration_raw_landing
    ADD INDEX idx_integration_raw_analytics (tenant_id, id, received_at, source_system, source_object_type, source_id),
    ALGORITHM=INPLACE, LOCK=NONE;
