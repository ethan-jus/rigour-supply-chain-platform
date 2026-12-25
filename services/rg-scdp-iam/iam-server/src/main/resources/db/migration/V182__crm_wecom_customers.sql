-- Install the opt-in wecom. Never create a role grant.
DROP TEMPORARY TABLE IF EXISTS p182_check, p182_packages, p182_tenants;
CREATE TEMPORARY TABLE p182_check (ok INT NOT NULL, CONSTRAINT ck_p182_catalog CHECK(ok=1));
CREATE TEMPORARY TABLE p182_packages (id BINARY(16) PRIMARY KEY, changed BOOLEAN NOT NULL);
CREATE TEMPORARY TABLE p182_tenants (id BINARY(16) PRIMARY KEY, root_node BINARY(16), changed BOOLEAN NOT NULL);
START TRANSACTION;
SET @now182=UTC_TIMESTAMP(6);
SET @app182=(SELECT id FROM iam_application WHERE CAST(app_code AS BINARY)='SUPPLY_CHAIN'
 AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE);
SET @crm182=(SELECT r.id FROM iam_resource r JOIN iam_resource_ui u ON u.resource_id=r.id
 JOIN iam_resource p ON p.id=r.parent_id AND p.application_id=r.application_id
 WHERE r.application_id=@app182 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.MENU.CRM'
 AND r.resource_type='MENU' AND r.status='ACTIVE' AND r.deleted_at IS NULL
 AND CAST(u.route_key AS BINARY)='supply.crm.menu' AND u.visible=1 AND p.resource_type='APPLICATION'
 AND CAST(p.resource_code AS BINARY)='SUPPLY_CHAIN.ROOT' AND p.status='ACTIVE' AND p.deleted_at IS NULL FOR UPDATE);
SET @group182=UUID_TO_BIN('a1810000-0000-7000-8000-000000000001');
SET @page182=UUID_TO_BIN('a1820000-0000-7000-8000-000000000002');
INSERT INTO p182_check SELECT @crm182 IS NOT NULL AND EXISTS(
 SELECT 1 FROM iam_resource r JOIN iam_resource_ui u ON u.resource_id=r.id
 WHERE r.id=@group182 AND r.application_id=@app182 AND r.parent_id=@crm182 AND r.resource_type='MENU'
 AND r.status='ACTIVE' AND r.deleted_at IS NULL AND r.permission_code IS NULL
 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.SECTION.CRM.PEOPLE'
 AND CAST(u.route_key AS BINARY)='supply.section.crm.people' AND u.visible=1 AND u.route_path IS NULL FOR UPDATE) AND NOT EXISTS (
 SELECT 1 FROM iam_resource r LEFT JOIN iam_resource_ui u ON u.resource_id=r.id
 WHERE (r.id IN (@group182,@page182) OR r.resource_code IN ('SUPPLY_CHAIN.SECTION.CRM.PEOPLE','SUPPLY_CHAIN.PAGE.CRM_WECOM_CUSTOMERS')
 OR r.permission_code='crm:wecom-customer:read' OR u.route_key IN ('supply.section.crm.people','supply.crm.people.wecom')
 OR u.route_path='/supply-chain/crm/people/wecom')
 AND NOT COALESCE(r.application_id=@app182 AND r.deleted_at IS NULL AND r.status='ACTIVE' AND u.visible=1 AND
 ((r.id=@group182 AND r.parent_id=@crm182 AND r.resource_type='MENU' AND r.permission_code IS NULL
 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.SECTION.CRM.PEOPLE' AND CAST(u.route_key AS BINARY)='supply.section.crm.people' AND u.route_path IS NULL)
 OR (r.id=@page182 AND r.parent_id=@group182 AND r.resource_type='PAGE' AND CAST(r.permission_code AS BINARY)='crm:wecom-customer:read'
 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.PAGE.CRM_WECOM_CUSTOMERS' AND CAST(u.route_key AS BINARY)='supply.crm.people.wecom'
 AND CAST(u.route_path AS BINARY)='/supply-chain/crm/people/wecom' AND u.keep_alive=0)),FALSE));

INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
SELECT @page182,@app182,@group182,'SUPPLY_CHAIN.PAGE.CRM_WECOM_CUSTOMERS','PAGE','crm:wecom-customer:read','企微客户',20,'ACTIVE',@now182,@now182
WHERE NOT EXISTS(SELECT 1 FROM iam_resource WHERE id=@page182);
INSERT INTO iam_resource_ui(resource_id,route_key,route_path,visible,keep_alive,created_at,updated_at)
SELECT @page182,'supply.crm.people.wecom','/supply-chain/crm/people/wecom',1,0,@now182,@now182
WHERE NOT EXISTS(SELECT 1 FROM iam_resource_ui WHERE resource_id=@page182);

INSERT INTO p182_packages
SELECT c.package_version_id, NOT EXISTS(SELECT 1 FROM iam_package_resource x
 WHERE x.package_version_id=c.package_version_id AND x.resource_id=@page182)
FROM iam_package_resource c JOIN iam_package_resource g ON g.package_version_id=c.package_version_id
 AND g.resource_id=@group182 WHERE c.resource_id=@crm182;
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT id,@page182,@now182 FROM p182_packages WHERE changed=1;

INSERT INTO p182_tenants
SELECT t.id,m.id,MAX(p.changed OR n.id IS NULL)
FROM iam_tenant t JOIN iam_tenant_subscription s ON s.tenant_id=t.id
JOIN p182_packages p ON p.id=s.package_version_id
JOIN iam_app_settings a ON a.tenant_id=t.id AND a.application_id=@app182 AND a.authorization_mode='ACTIVE'
JOIN iam_app_menu_node m ON m.tenant_id=t.id AND m.application_id=@app182 AND m.resource_id=@crm182
JOIN iam_app_menu_node d ON d.tenant_id=t.id AND d.application_id=@app182 AND d.resource_id=@group182 AND d.parent_id=m.id
LEFT JOIN iam_app_menu_node n ON n.tenant_id=t.id AND n.application_id=@app182 AND n.resource_id=@page182
WHERE t.status='ACTIVE' AND t.deleted_at IS NULL AND s.status IN ('ACTIVE','SCHEDULED') AND s.deleted_at IS NULL
 AND s.effective_from<=@now182 AND s.effective_to>@now182
 AND m.status='ACTIVE' AND m.node_type='MENU' AND m.visible=1 AND m.deleted_at IS NULL AND m.parent_id IS NULL
 AND d.status='ACTIVE' AND d.node_type='MENU' AND d.visible=1 AND d.deleted_at IS NULL
GROUP BY t.id,m.id;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT t.id,@app182,UUID_TO_BIN(UUID()),g.id,@page182,'PAGE','企微客户',20,1,'ACTIVE',@now182,@now182
FROM p182_tenants t JOIN iam_app_menu_node g ON g.tenant_id=t.id AND g.application_id=@app182
 AND g.resource_id=@group182 AND g.parent_id=t.root_node AND g.node_type='MENU'
 AND g.status='ACTIVE' AND g.deleted_at IS NULL AND g.visible=1
WHERE NOT EXISTS(SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=t.id AND n.application_id=@app182 AND n.resource_id=@page182);
UPDATE iam_app_settings a JOIN p182_tenants t ON t.id=a.tenant_id
SET a.version=a.version+1,a.updated_at=@now182 WHERE a.application_id=@app182 AND t.changed=1;
UPDATE iam_tenant a JOIN p182_tenants t ON t.id=a.id
SET a.version=a.version+1,a.policy_version=a.policy_version+1,a.updated_at=@now182 WHERE t.changed=1;
COMMIT;
DROP TEMPORARY TABLE p182_tenants,p182_packages,p182_check;
