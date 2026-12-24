-- Install the opt-in directory. Never create a role grant.
DROP TEMPORARY TABLE IF EXISTS p181_check, p181_packages, p181_tenants;
CREATE TEMPORARY TABLE p181_check (ok INT NOT NULL, CONSTRAINT ck_p181_catalog CHECK(ok=1));
CREATE TEMPORARY TABLE p181_packages (id BINARY(16) PRIMARY KEY, changed BOOLEAN NOT NULL);
CREATE TEMPORARY TABLE p181_tenants (id BINARY(16) PRIMARY KEY, root_node BINARY(16), changed BOOLEAN NOT NULL);
START TRANSACTION;
SET @now181=UTC_TIMESTAMP(6);
SET @app181=(SELECT id FROM iam_application WHERE CAST(app_code AS BINARY)='SUPPLY_CHAIN'
 AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE);
SET @crm181=(SELECT r.id FROM iam_resource r JOIN iam_resource_ui u ON u.resource_id=r.id
 JOIN iam_resource p ON p.id=r.parent_id AND p.application_id=r.application_id
 WHERE r.application_id=@app181 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.MENU.CRM'
 AND r.resource_type='MENU' AND r.status='ACTIVE' AND r.deleted_at IS NULL
 AND CAST(u.route_key AS BINARY)='supply.crm.menu' AND u.visible=1 AND p.resource_type='APPLICATION'
 AND CAST(p.resource_code AS BINARY)='SUPPLY_CHAIN.ROOT' AND p.status='ACTIVE' AND p.deleted_at IS NULL FOR UPDATE);
SET @stores181=(SELECT r.id FROM iam_resource r JOIN iam_resource_ui u ON u.resource_id=r.id
 WHERE r.application_id=@app181 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.SECTION.CRM.STORES'
 AND r.resource_type='MENU' AND r.parent_id=@crm181 AND r.status='ACTIVE' AND r.deleted_at IS NULL
 AND CAST(u.route_key AS BINARY)='supply.section.crm.stores' AND u.visible=1 FOR UPDATE);
SET @group181=UUID_TO_BIN('a1810000-0000-7000-8000-000000000001');
SET @page181=UUID_TO_BIN('a1810000-0000-7000-8000-000000000002');
INSERT INTO p181_check SELECT @stores181 IS NOT NULL AND NOT EXISTS (
 SELECT 1 FROM iam_resource r LEFT JOIN iam_resource_ui u ON u.resource_id=r.id
 WHERE (r.id IN (@group181,@page181) OR r.resource_code IN ('SUPPLY_CHAIN.SECTION.CRM.PEOPLE','SUPPLY_CHAIN.PAGE.CRM_PEOPLE')
 OR r.permission_code='crm:person:read' OR u.route_key IN ('supply.section.crm.people','supply.crm.people.directory')
 OR u.route_path='/supply-chain/crm/people/directory')
 AND NOT COALESCE(r.application_id=@app181 AND r.deleted_at IS NULL AND r.status='ACTIVE' AND u.visible=1 AND
 ((r.id=@group181 AND r.parent_id=@crm181 AND r.resource_type='MENU' AND r.permission_code IS NULL
 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.SECTION.CRM.PEOPLE' AND CAST(u.route_key AS BINARY)='supply.section.crm.people' AND u.route_path IS NULL)
 OR (r.id=@page181 AND r.parent_id=@group181 AND r.resource_type='PAGE' AND CAST(r.permission_code AS BINARY)='crm:person:read'
 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.PAGE.CRM_PEOPLE' AND CAST(u.route_key AS BINARY)='supply.crm.people.directory'
 AND CAST(u.route_path AS BINARY)='/supply-chain/crm/people/directory' AND u.keep_alive=0)),FALSE));

INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
SELECT @group181,@app181,@crm181,'SUPPLY_CHAIN.SECTION.CRM.PEOPLE','MENU',NULL,'客户经营',25,'ACTIVE',@now181,@now181
WHERE NOT EXISTS(SELECT 1 FROM iam_resource WHERE id=@group181);
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
SELECT @page181,@app181,@group181,'SUPPLY_CHAIN.PAGE.CRM_PEOPLE','PAGE','crm:person:read','客户管理',10,'ACTIVE',@now181,@now181
WHERE NOT EXISTS(SELECT 1 FROM iam_resource WHERE id=@page181);
INSERT INTO iam_resource_ui(resource_id,route_key,route_path,visible,keep_alive,created_at,updated_at)
SELECT @group181,'supply.section.crm.people',NULL,1,0,@now181,@now181
WHERE NOT EXISTS(SELECT 1 FROM iam_resource_ui WHERE resource_id=@group181);
INSERT INTO iam_resource_ui(resource_id,route_key,route_path,visible,keep_alive,created_at,updated_at)
SELECT @page181,'supply.crm.people.directory','/supply-chain/crm/people/directory',1,0,@now181,@now181
WHERE NOT EXISTS(SELECT 1 FROM iam_resource_ui WHERE resource_id=@page181);

INSERT INTO p181_packages
SELECT c.package_version_id,(SELECT COUNT(*) FROM iam_package_resource p
 WHERE p.package_version_id=c.package_version_id AND p.resource_id IN (@page181,@group181))<2
FROM iam_package_resource c JOIN iam_package_resource s ON s.package_version_id=c.package_version_id
 AND s.resource_id=@stores181 WHERE c.resource_id=@crm181 AND EXISTS(
 SELECT 1 FROM iam_package_resource p JOIN iam_resource r ON r.id=p.resource_id
 WHERE p.package_version_id=c.package_version_id AND r.application_id=@app181 AND r.resource_type='PAGE'
 AND r.status='ACTIVE' AND r.deleted_at IS NULL AND r.resource_code IN ('SUPPLY_CHAIN.PAGE.CRM_STORE_LIBRARY','SUPPLY_CHAIN.PAGE.CRM_STORE_MINE'));
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT p.id,r.id,@now181 FROM p181_packages p JOIN iam_resource r ON r.id IN (@page181,@group181)
WHERE NOT EXISTS(SELECT 1 FROM iam_package_resource x WHERE x.package_version_id=p.id AND x.resource_id=r.id);

INSERT INTO p181_tenants
SELECT t.id,m.id,MAX(p.changed OR g.id IS NULL OR
 (g.parent_id=m.id AND g.node_type='MENU' AND g.deleted_at IS NULL AND g.status='ACTIVE' AND g.visible=1 AND n.id IS NULL))
FROM iam_tenant t JOIN iam_tenant_subscription s ON s.tenant_id=t.id
JOIN p181_packages p ON p.id=s.package_version_id
JOIN iam_app_settings a ON a.tenant_id=t.id AND a.application_id=@app181 AND a.authorization_mode='ACTIVE'
JOIN iam_app_menu_node m ON m.tenant_id=t.id AND m.application_id=@app181 AND m.resource_id=@crm181
JOIN iam_app_menu_node d ON d.tenant_id=t.id AND d.application_id=@app181 AND d.resource_id=@stores181 AND d.parent_id=m.id
LEFT JOIN iam_app_menu_node g ON g.tenant_id=t.id AND g.application_id=@app181 AND g.resource_id=@group181
LEFT JOIN iam_app_menu_node n ON n.tenant_id=t.id AND n.application_id=@app181 AND n.resource_id=@page181
WHERE t.status='ACTIVE' AND t.deleted_at IS NULL AND s.status IN ('ACTIVE','SCHEDULED') AND s.deleted_at IS NULL
 AND s.effective_from<=@now181 AND s.effective_to>@now181
 AND m.status='ACTIVE' AND m.node_type='MENU' AND m.visible=1 AND m.deleted_at IS NULL AND m.parent_id IS NULL
 AND d.status='ACTIVE' AND d.node_type='MENU' AND d.visible=1 AND d.deleted_at IS NULL
GROUP BY t.id,m.id;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT t.id,@app181,UUID_TO_BIN(UUID()),t.root_node,@group181,'MENU','客户经营',25,1,'ACTIVE',@now181,@now181
FROM p181_tenants t WHERE NOT EXISTS(
 SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=t.id AND n.application_id=@app181 AND n.resource_id=@group181);
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT t.id,@app181,UUID_TO_BIN(UUID()),g.id,@page181,'PAGE','客户管理',10,1,'ACTIVE',@now181,@now181
FROM p181_tenants t JOIN iam_app_menu_node g ON g.tenant_id=t.id AND g.application_id=@app181
 AND g.resource_id=@group181 AND g.parent_id=t.root_node AND g.node_type='MENU'
 AND g.status='ACTIVE' AND g.deleted_at IS NULL AND g.visible=1
WHERE NOT EXISTS(SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=t.id AND n.application_id=@app181 AND n.resource_id=@page181);
UPDATE iam_app_settings a JOIN p181_tenants t ON t.id=a.tenant_id
SET a.version=a.version+1,a.updated_at=@now181 WHERE a.application_id=@app181 AND t.changed=1;
UPDATE iam_tenant a JOIN p181_tenants t ON t.id=a.id
SET a.version=a.version+1,a.policy_version=a.policy_version+1,a.updated_at=@now181 WHERE t.changed=1;
COMMIT;
DROP TEMPORARY TABLE p181_tenants,p181_packages,p181_check;
