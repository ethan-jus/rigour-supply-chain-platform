SET @tenant=CONVERT(@tenant USING utf8mb4) COLLATE utf8mb4_general_ci;
-- Both result sets must be empty for @tenant before enabling writes.
SELECT p.store_id,p.contact_id,COUNT(r.role_code) AS role_count
FROM crm_store_contact p LEFT JOIN crm_store_contact_role r
  ON r.tenant_id=p.tenant_id AND r.store_id=p.store_id AND r.contact_id=p.contact_id
WHERE p.tenant_id=@tenant
GROUP BY p.tenant_id,p.store_id,p.contact_id,p.role_name
HAVING COUNT(r.role_code)=0 OR MIN(r.sort_order)<>0 OR MAX(r.sort_order)+1<>COUNT(r.role_code)
    OR COUNT(DISTINCT BINARY r.role_name)<>COUNT(r.role_code)
    OR COUNT(DISTINCT r.role_code)<>COUNT(r.role_code)
    OR BINARY MAX(IF(r.sort_order=0,r.role_name,NULL))<>BINARY REGEXP_REPLACE(p.role_name,'^[[:space:]]+|[[:space:]]+$','');
SELECT r.store_id,r.contact_id
FROM crm_store_contact_role r LEFT JOIN crm_store_contact p
  ON p.tenant_id=r.tenant_id AND p.store_id=r.store_id AND p.contact_id=r.contact_id
WHERE r.tenant_id=@tenant AND (p.contact_id IS NULL OR BINARY p.tenant_id<>BINARY r.tenant_id);
