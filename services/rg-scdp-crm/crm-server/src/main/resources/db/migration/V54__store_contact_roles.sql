-- Expand only. Backfill separately after every writer understands the child table.
CREATE TABLE crm_store_contact_role (
    tenant_id VARCHAR(64) NOT NULL,
    store_id BIGINT NOT NULL,
    contact_id BIGINT NOT NULL,
    role_code VARCHAR(96) NOT NULL,
    role_name VARCHAR(50) NOT NULL,
    sort_order INT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    created_by VARCHAR(64) NOT NULL,
    updated_by VARCHAR(64) NOT NULL,
    PRIMARY KEY (tenant_id, store_id, contact_id, role_code),
    UNIQUE KEY uk_contact_role_order (tenant_id, store_id, contact_id, sort_order),
    FOREIGN KEY (tenant_id, store_id, contact_id)
        REFERENCES crm_store_contact (tenant_id, store_id, contact_id),
    CHECK (sort_order >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
