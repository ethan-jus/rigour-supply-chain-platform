ALTER TABLE crm_store_lead ADD COLUMN storefront_photo_request_id VARCHAR(64) NULL;

CREATE TABLE crm_store_lead_photo (
    tenant_id VARCHAR(64) NOT NULL,
    lead_id BIGINT NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    media_type VARCHAR(32) NOT NULL,
    content MEDIUMBLOB NOT NULL,
    PRIMARY KEY (tenant_id, lead_id, request_id),
    CONSTRAINT fk_store_lead_photo FOREIGN KEY (tenant_id, lead_id) REFERENCES crm_store_lead (tenant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
