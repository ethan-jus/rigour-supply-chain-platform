SET @app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
SET @page=(SELECT id FROM iam_resource WHERE application_id=@app AND resource_code='SUPPLY_CHAIN.PAGE.CRM_STORE_LEADS' AND deleted_at IS NULL);
SET @revoke=UNHEX(MD5('crm:lead:revoke'));
SET @central=UNHEX(MD5('crm:lead:review-all'));

START TRANSACTION;
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
VALUES(@revoke,@app,@page,'SUPPLY_CHAIN.ACTION.CRM_LEAD_REVOKE','BUTTON','crm:lead:revoke','撤销门店提报通过',6,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(@central,@app,@page,'SUPPLY_CHAIN.ACTION.CRM_LEAD_CENTRAL_REVIEW','BUTTON','crm:lead:review-all','跨部门审核门店提报',7,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT package_version_id,added.id,UTC_TIMESTAMP(6) FROM iam_package_resource
CROSS JOIN (SELECT @revoke id UNION ALL SELECT @central) added WHERE resource_id=@page;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status)
SELECT p.tenant_id,@app,r.id,p.id,r.id,'BUTTON',r.display_name,r.sort_order,FALSE,p.status
FROM iam_app_menu_node p JOIN iam_resource r ON r.id IN (@revoke,@central)
WHERE p.application_id=@app AND p.resource_id=@page AND p.deleted_at IS NULL;

-- City managers already holding fieldwork access also need the lead page. The review action checks HR leadership.
INSERT IGNORE INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
SELECT a.tenant_id,@app,a.id,p.id FROM iam_app_role a
JOIN iam_app_menu_node p ON p.tenant_id=a.tenant_id AND p.application_id=a.application_id AND p.resource_id=@page
WHERE a.application_id=@app AND a.role_code IN ('CITY_MANGER','CITY_MANAGER') AND a.data_scope_mode='DEPARTMENT'
  AND a.status='ACTIVE' AND a.deleted_at IS NULL AND p.status='ACTIVE' AND p.deleted_at IS NULL;
INSERT IGNORE INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
SELECT a.tenant_id,@app,a.id,n.id FROM iam_app_role a
JOIN iam_app_role_grant g ON g.tenant_id=a.tenant_id AND g.application_id=a.application_id AND g.role_id=a.id
JOIN iam_app_menu_node p ON p.tenant_id=a.tenant_id AND p.application_id=a.application_id AND p.id=g.menu_node_id AND p.resource_id=@page
JOIN iam_app_menu_node n ON n.tenant_id=p.tenant_id AND n.application_id=p.application_id AND n.parent_id=p.id
JOIN iam_resource r ON r.id=n.resource_id AND r.permission_code='crm:lead:review'
WHERE a.application_id=@app AND a.data_scope_mode IN ('DEPARTMENT','SELF') AND a.status='ACTIVE' AND a.deleted_at IS NULL
  AND p.status='ACTIVE' AND p.deleted_at IS NULL AND n.status='ACTIVE' AND n.deleted_at IS NULL;
INSERT IGNORE INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
SELECT a.tenant_id,@app,a.id,n.id FROM iam_app_role a JOIN iam_app_menu_node n
ON n.tenant_id=a.tenant_id AND n.application_id=a.application_id AND n.resource_id IN (@revoke,@central)
WHERE a.application_id=@app AND a.protected_role=TRUE AND a.role_code='SUPPLY_BOOTSTRAP_ADMIN'
  AND a.deleted_at IS NULL AND n.deleted_at IS NULL;
INSERT INTO iam_role_resource(tenant_id,role_id,resource_id,status,created_at,updated_at)
SELECT g.tenant_id,g.role_id,added.id,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_role_resource g JOIN iam_role r ON r.id=g.role_id AND r.tenant_id=g.tenant_id
CROSS JOIN (SELECT @revoke id UNION ALL SELECT @central) added
WHERE g.resource_id=@page AND g.status='ACTIVE' AND r.role_code='TENANT_SUPER_ADMIN' AND r.role_type='SYSTEM' AND r.deleted_at IS NULL;
-- Preserve explicitly scoped risk reviewers. A general salesperson role with a review button does not qualify.
INSERT IGNORE INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
SELECT a.tenant_id,@app,a.id,n.id FROM iam_app_role a
JOIN iam_app_menu_node n ON n.tenant_id=a.tenant_id AND n.application_id=a.application_id AND n.resource_id=@central
JOIN iam_app_role_grant g ON g.tenant_id=a.tenant_id AND g.application_id=a.application_id AND g.role_id=a.id
JOIN iam_app_menu_node granted ON granted.tenant_id=g.tenant_id AND granted.application_id=g.application_id AND granted.id=g.menu_node_id
JOIN iam_resource r ON r.id=granted.resource_id
WHERE a.application_id=@app AND a.data_scope_mode IN ('ALL','CUSTOM') AND a.status='ACTIVE' AND a.deleted_at IS NULL
  AND n.status='ACTIVE' AND n.deleted_at IS NULL AND granted.status='ACTIVE' AND granted.deleted_at IS NULL
  AND r.permission_code IN ('crm:lead:review','sales:risk:write') AND r.status='ACTIVE' AND r.deleted_at IS NULL
GROUP BY a.tenant_id,a.id,n.id HAVING COUNT(DISTINCT r.permission_code)=2;
UPDATE iam_app_settings SET version=version+1,updated_at=UTC_TIMESTAMP(6) WHERE application_id=@app;
UPDATE iam_tenant SET policy_version=policy_version+1,version=version+1 WHERE id IN (SELECT tenant_id FROM iam_app_settings WHERE application_id=@app);
COMMIT;
