CREATE TABLE crm_temporary_checkin_history (
 tenant_id VARCHAR(64) NOT NULL,
 submission_id CHAR(32) NOT NULL,
 store_id BIGINT NOT NULL,
 salesperson_id BIGINT NOT NULL,
 employee_code VARCHAR(128) NOT NULL,
 salesperson_name VARCHAR(128) NOT NULL,
 old_store_id CHAR(32) NOT NULL,
 old_salesperson_id CHAR(32) NOT NULL,
 poi_id VARCHAR(128) NOT NULL,
 store_name_snapshot VARCHAR(256) NOT NULL,
 submitted_at DATETIME(6) NOT NULL,
 located_at DATETIME(6),
 visit_result TEXT,
 longitude DECIMAL(10,7),
 latitude DECIMAL(10,7),
 accuracy_meters DECIMAL(14,3),
 import_batch VARCHAR(64) NOT NULL,
 imported_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (tenant_id,submission_id),
 KEY ix_temp_history_store (tenant_id,store_id,submitted_at,submission_id),
 FOREIGN KEY (tenant_id,store_id) REFERENCES crm_store_master (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='临时打卡历史记录';

CREATE TABLE crm_temporary_checkin_attachment (
 tenant_id VARCHAR(64) NOT NULL,
 submission_id CHAR(32) NOT NULL,
 attachment_id VARCHAR(32) NOT NULL,
 media_type VARCHAR(16) NOT NULL,
 object_key VARCHAR(1024) NOT NULL,
 content_type VARCHAR(128) NOT NULL,
 size_bytes BIGINT UNSIGNED NOT NULL,
 sha256 CHAR(64) NOT NULL,
 PRIMARY KEY (tenant_id,submission_id,attachment_id),
 FOREIGN KEY (tenant_id,submission_id) REFERENCES crm_temporary_checkin_history (tenant_id,submission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='临时打卡历史附件';
