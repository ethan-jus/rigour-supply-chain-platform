-- 全国核实批次保留 run_id、来源与审计，不能伪造一条西安试算凭证。
ALTER TABLE crm_source_store_link
    MODIFY COLUMN match_source_id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL,
    ADD KEY ix_link_batch (tenant_id,run_id,status);
