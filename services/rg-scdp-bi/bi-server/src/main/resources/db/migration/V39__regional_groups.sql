-- 分组随组织调整，旧填报仅留档。这里不保存企微身份或客户明细。
CREATE TABLE bi_regional_groups (
    tenant_id VARCHAR(64) NOT NULL,
    revision INT NOT NULL,
    definition TEXT NOT NULL,
    edited_by VARCHAR(64) NOT NULL,
    edited_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
