-- 仅存真实打卡点的成功逆地理结果，不把“门店附近”提示写成设备地址或变更考勤证据。
CREATE TABLE sales_punch_address_history (
    tenant_id BINARY(16) NOT NULL,
    punch_id BINARY(16) NOT NULL,
    sales_profile_id BINARY(16) NOT NULL,
    longitude DECIMAL(10,7) NOT NULL,
    latitude DECIMAL(10,7) NOT NULL,
    received_at DATETIME(6) NOT NULL,
    formatted_address VARCHAR(1024) NOT NULL,
    resolved_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id, punch_id),
    INDEX ix_punch_address_exact (tenant_id, sales_profile_id, longitude, latitude, received_at),
    CONSTRAINT fk_punch_address_event FOREIGN KEY (punch_id) REFERENCES sales_punch_event(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='个人打卡 GCJ02 地址快照，仅限已授权的原员工轨迹查询';
