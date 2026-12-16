ALTER TABLE sales_visit ADD COLUMN offline_checkout TINYINT NOT NULL DEFAULT 0 COMMENT '离线签退，待人工复核';
