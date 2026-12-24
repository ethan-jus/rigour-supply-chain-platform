SET @tenant=CONVERT(@tenant USING utf8mb4) COLLATE utf8mb4_general_ci;
-- Manual only. Use one connection, autocommit on, stop on any error and ROLLBACK.
-- Set @tenant, @after_store=0, @after_contact=0 before the first page.
-- Only after all legacy writers stop, while multi-write is still OFF, allow
-- @repair_seed=1 to reconcile stale rows created by this backfill alone.
DROP TEMPORARY TABLE IF EXISTS s21_page;
CREATE TEMPORARY TABLE s21_page (
    store_id BIGINT NOT NULL, contact_id BIGINT NOT NULL, name VARCHAR(50) NOT NULL,
    PRIMARY KEY(store_id,contact_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
START TRANSACTION;
INSERT INTO s21_page
SELECT store_id,contact_id,REGEXP_REPLACE(role_name,'^[[:space:]]+|[[:space:]]+$','')
FROM crm_store_contact
WHERE tenant_id=@tenant AND BINARY tenant_id=BINARY @tenant AND LENGTH(@tenant)>0
  AND (store_id>@after_store OR (store_id=@after_store AND contact_id>@after_contact))
ORDER BY store_id,contact_id LIMIT 200 FOR UPDATE;

UPDATE crm_store_contact_role r
JOIN s21_page p ON p.store_id=r.store_id AND p.contact_id=r.contact_id
LEFT JOIN crm_store_contact_role other ON other.tenant_id=r.tenant_id AND other.store_id=r.store_id
    AND other.contact_id=r.contact_id AND other.sort_order<>0
SET r.role_name=p.name, r.role_code=CONCAT('T_',UPPER(SHA2(p.name,256))), r.updated_at=UTC_TIMESTAMP(6)
WHERE @repair_seed=1 AND r.tenant_id=@tenant AND r.sort_order=0 AND other.role_code IS NULL
  AND LENGTH(p.name)>0 AND BINARY r.role_name<>BINARY p.name
  AND r.created_by='S21_BACKFILL' AND r.updated_by='S21_BACKFILL'
  AND r.role_code=CONCAT('T_',UPPER(SHA2(r.role_name,256)));

INSERT INTO crm_store_contact_role
(tenant_id,store_id,contact_id,role_code,role_name,sort_order,created_at,updated_at,created_by,updated_by)
SELECT @tenant,p.store_id,p.contact_id,CONCAT('T_',UPPER(SHA2(p.name,256))),p.name,0,
       UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'S21_BACKFILL','S21_BACKFILL'
FROM s21_page p
WHERE LENGTH(p.name)>0 AND NOT EXISTS (
    SELECT 1 FROM crm_store_contact_role r WHERE r.tenant_id=@tenant
      AND r.store_id=p.store_id AND r.contact_id=p.contact_id
);
COMMIT;
-- Persist the last pair only after success. An empty result ends this tenant.
SELECT store_id,contact_id FROM s21_page ORDER BY store_id DESC,contact_id DESC LIMIT 1;
