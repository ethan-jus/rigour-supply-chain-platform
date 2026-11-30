CREATE TABLE hr_payroll_salary_template_version (
    tenant_id VARCHAR(64) NOT NULL,
    id VARCHAR(36) NOT NULL,
    family_id VARCHAR(36) NOT NULL,
    version_no INT NOT NULL,
    department_id BIGINT NOT NULL,
    name VARCHAR(120) NOT NULL,
    role_code VARCHAR(30) NOT NULL,
    salary_json JSON NOT NULL,
    created_by VARCHAR(50) NOT NULL,
    created_time DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id, id),
    UNIQUE KEY uk_hr_salary_template_family_version (tenant_id, family_id, version_no),
    KEY ix_hr_salary_template_department (tenant_id, department_id, role_code, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE hr_payroll_salary_template_application (
    tenant_id VARCHAR(64) NOT NULL,
    request_id VARCHAR(80) NOT NULL,
    template_version_id VARCHAR(36) NOT NULL,
    payroll_month CHAR(7) NOT NULL,
    request_digest CHAR(64) NOT NULL,
    created_count INT NOT NULL,
    updated_count INT NOT NULL,
    created_by VARCHAR(50) NOT NULL,
    created_time DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id, request_id),
    KEY ix_hr_salary_application_template (tenant_id, template_version_id, payroll_month),
    CONSTRAINT fk_hr_salary_application_template FOREIGN KEY (tenant_id, template_version_id)
        REFERENCES hr_payroll_salary_template_version (tenant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
