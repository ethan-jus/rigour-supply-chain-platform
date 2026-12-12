CREATE TABLE IF NOT EXISTS bi_operating_area_department (
    tenant_id BINARY(16) NOT NULL,
    area_id BINARY(16) NOT NULL,
    department_id BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, area_id),
    KEY ix_operating_area_department (tenant_id, department_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
