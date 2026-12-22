-- 设备码是随机凭据的摘要，设备凭据只保存在展示终端。
CREATE TABLE bi_regional_display_device (
  tenant_id VARCHAR(64) NOT NULL,
  device_code CHAR(20) NOT NULL,
  display_name VARCHAR(60) NOT NULL,
  bound_by VARCHAR(64) NOT NULL,
  bound_at DATETIME(6) NOT NULL,
  last_seen DATETIME(6) NULL,
  revoked_at DATETIME(6) NULL,
  revoked_by VARCHAR(64) NULL,
  PRIMARY KEY(tenant_id,device_code),
  UNIQUE KEY uk_bi_display_code(device_code),
  KEY ix_bi_display_active(revoked_at,tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 每次提交保留当日完整版本。空值代表未填，0 代表已确认无新增。
CREATE TABLE bi_display_contact_daily (
  tenant_id VARCHAR(64) NOT NULL,
  business_date DATE NOT NULL,
  revision INT NOT NULL,
  area_no TINYINT NOT NULL,
  city VARCHAR(32) NOT NULL,
  added_count INT NULL,
  updated_by VARCHAR(64) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY(tenant_id,business_date,revision,city),
  CONSTRAINT ck_display_contact_count CHECK (added_count BETWEEN 0 AND 999999)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
