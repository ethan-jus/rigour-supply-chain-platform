-- Keep page identities and role grants. Only move stock nodes in the original hierarchy.
DROP TEMPORARY TABLE IF EXISTS crm185_plan,crm185_nodes,crm185_moves,crm185_changed;
CREATE TEMPORARY TABLE crm185_plan (
 code VARCHAR(128) PRIMARY KEY, target VARCHAR(128), label VARCHAR(128), position185 INT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
INSERT INTO crm185_plan VALUES
 ('SUPPLY_CHAIN.SECTION.CRM.PEOPLE','SUPPLY_CHAIN.MENU.CRM','客户经营',10),
 ('SUPPLY_CHAIN.SECTION.CRM.STORES','SUPPLY_CHAIN.MENU.CRM','门店管理',20),
 ('SUPPLY_CHAIN.SECTION.CRM.OPERATIONS','SUPPLY_CHAIN.MENU.CRM','经营分析',30),
 ('SUPPLY_CHAIN.SECTION.CRM.ACCOUNTS','SUPPLY_CHAIN.MENU.CRM','订货资料（过渡）',50),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_LIBRARY','SUPPLY_CHAIN.SECTION.CRM.STORES','全部门店',10),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_COOPERATED','SUPPLY_CHAIN.SECTION.CRM.STORES','合作门店',20),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_PUBLIC','SUPPLY_CHAIN.SECTION.CRM.STORES','公海门店',30),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_MINE','SUPPLY_CHAIN.SECTION.CRM.STORES','私海门店',40),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_LEADS','SUPPLY_CHAIN.SECTION.CRM.STORES','门店提报',50),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_ANALYSIS','SUPPLY_CHAIN.SECTION.CRM.OPERATIONS','门店覆盖',10),
 ('SUPPLY_CHAIN.PAGE.CRM_CUSTOMERS_LEVELS_TAGS','SUPPLY_CHAIN.SECTION.CRM.BASICS','客户类型',10),
 ('SUPPLY_CHAIN.PAGE.CRM_CUSTOMERS_PROFILES','SUPPLY_CHAIN.SECTION.CRM.ACCOUNTS','订货客户档案（旧）',10),
 ('SUPPLY_CHAIN.PAGE.CRM_CUSTOMERS_SHIPPING_ADDRESSES','SUPPLY_CHAIN.SECTION.CRM.ACCOUNTS','收货地址',20),
 ('SUPPLY_CHAIN.PAGE.CRM_CUSTOMERS_AREAS','SUPPLY_CHAIN.SECTION.CRM.ACCOUNTS','订货客户归属地区（旧）',30);
CREATE TEMPORARY TABLE crm185_nodes (
 tenant BINARY(16),id BINARY(16),parent BINARY(16),resource BINARY(16),PRIMARY KEY(tenant,id)
) ENGINE=InnoDB;
CREATE TEMPORARY TABLE crm185_moves (
 tenant BINARY(16),id BINARY(16),parent BINARY(16),label VARCHAR(128),position185 INT,shown TINYINT,PRIMARY KEY(tenant,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE crm185_changed (tenant BINARY(16) PRIMARY KEY) ENGINE=InnoDB;

START TRANSACTION;
SET @now185=UTC_TIMESTAMP(6);
SET @app185=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL FOR UPDATE);
SET @crm185=(SELECT id FROM iam_resource WHERE application_id=@app185 AND resource_code='SUPPLY_CHAIN.MENU.CRM');
SET @type185=(SELECT id FROM iam_resource WHERE application_id=@app185 AND resource_code='SUPPLY_CHAIN.PAGE.CRM_CUSTOMERS_LEVELS_TAGS');
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,display_name,sort_order,status,created_at,updated_at)
SELECT UUID_TO_BIN(UUID()),@app185,@crm185,'SUPPLY_CHAIN.SECTION.CRM.BASICS','MENU','基础资料',40,'ACTIVE',@now185,@now185
WHERE NOT EXISTS(SELECT 1 FROM iam_resource WHERE application_id=@app185 AND resource_code='SUPPLY_CHAIN.SECTION.CRM.BASICS');
SET @basic185=(SELECT id FROM iam_resource WHERE application_id=@app185 AND resource_code='SUPPLY_CHAIN.SECTION.CRM.BASICS'
 AND parent_id=@crm185 AND resource_type='MENU' AND status='ACTIVE' AND deleted_at IS NULL);
INSERT INTO iam_resource_ui(resource_id,route_key,visible,keep_alive,created_at,updated_at)
SELECT @basic185,'supply.section.crm.basics',1,0,@now185,@now185
WHERE NOT EXISTS(SELECT 1 FROM iam_resource_ui WHERE resource_id=@basic185);
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT p.package_version_id,@basic185,@now185 FROM iam_package_resource p WHERE p.resource_id=@type185
 AND NOT EXISTS(SELECT 1 FROM iam_package_resource x WHERE x.package_version_id=p.package_version_id AND x.resource_id=@basic185);

-- Snapshot before changing the template. V183 already incremented some node versions.
INSERT INTO crm185_nodes
SELECT n.tenant_id,n.id,n.parent_id,n.resource_id FROM iam_app_menu_node n
JOIN iam_resource r ON r.id=n.resource_id AND r.application_id=n.application_id
LEFT JOIN iam_app_audit a ON a.tenant_id=n.tenant_id AND a.application_id=n.application_id
 AND a.action_code IN ('MENU_UPDATE','MENU_CREATE') AND a.target_id COLLATE utf8mb4_general_ci=BIN_TO_UUID(n.id)
WHERE n.application_id=@app185 AND n.deleted_at IS NULL AND n.status='ACTIVE' AND n.visible=1
 AND r.resource_code LIKE 'SUPPLY_CHAIN.%CRM%' AND n.node_type=r.resource_type AND a.id IS NULL
 AND n.route_key IS NULL AND n.route_path IS NULL AND n.component_path IS NULL AND n.permission_code IS NULL
 AND n.icon_key IS NULL AND n.sort_order=r.sort_order AND CAST(n.display_name AS BINARY)=CAST(r.display_name AS BINARY)
FOR UPDATE;

INSERT INTO crm185_changed
SELECT n.tenant FROM crm185_nodes n
JOIN iam_app_menu_node old ON old.tenant_id=n.tenant AND old.application_id=@app185 AND old.id=n.parent
JOIN iam_resource r ON r.id=n.resource AND r.parent_id=old.resource_id
JOIN iam_app_menu_node m ON m.tenant_id=n.tenant AND m.application_id=@app185 AND m.id=old.parent_id AND m.resource_id=@crm185
WHERE n.resource=@type185 AND old.visible=1 AND old.status='ACTIVE' AND old.deleted_at IS NULL
 AND m.visible=1 AND m.status='ACTIVE' AND m.deleted_at IS NULL AND m.parent_id IS NULL
 AND NOT EXISTS(SELECT 1 FROM iam_app_menu_node x WHERE x.tenant_id=n.tenant AND x.application_id=@app185 AND x.resource_id=@basic185);
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order)
SELECT x.tenant,@app185,UUID_TO_BIN(UUID()),m.id,@basic185,'MENU','基础资料',40
FROM crm185_changed x JOIN iam_app_menu_node m ON m.tenant_id=x.tenant AND m.application_id=@app185
 AND m.resource_id=@crm185 AND m.deleted_at IS NULL;

INSERT INTO crm185_moves
SELECT n.tenant,n.id,d.id,p.label,p.position185,1
FROM crm185_nodes n JOIN iam_resource r ON r.id=n.resource
JOIN crm185_plan p ON p.code=r.resource_code COLLATE utf8mb4_general_ci
JOIN iam_resource dest ON dest.application_id=@app185 AND dest.resource_code COLLATE utf8mb4_general_ci=p.target
JOIN iam_app_menu_node d ON d.tenant_id=n.tenant AND d.application_id=@app185 AND d.resource_id=dest.id
JOIN iam_app_menu_node old ON old.tenant_id=n.tenant AND old.application_id=@app185 AND old.id=n.parent AND old.resource_id=r.parent_id
JOIN iam_app_menu_node m ON m.tenant_id=n.tenant AND m.application_id=@app185 AND m.resource_id=@crm185
LEFT JOIN iam_app_menu_node g ON g.tenant_id=n.tenant AND g.application_id=@app185 AND g.id=old.parent_id
WHERE m.parent_id IS NULL AND m.visible=1 AND m.status='ACTIVE' AND m.deleted_at IS NULL
 AND d.visible=1 AND d.status='ACTIVE' AND d.deleted_at IS NULL AND (d.id=m.id OR d.parent_id=m.id)
 AND old.visible=1 AND old.status='ACTIVE' AND old.deleted_at IS NULL
 AND (old.id=m.id OR old.parent_id=m.id OR (g.parent_id=m.id AND g.visible=1 AND g.status='ACTIVE' AND g.deleted_at IS NULL))
 AND (n.parent<>d.id OR r.display_name COLLATE utf8mb4_general_ci<>p.label OR r.sort_order<>p.position185);

UPDATE iam_app_menu_node n JOIN crm185_moves x ON x.tenant=n.tenant_id AND x.id=n.id
SET n.parent_id=x.parent,n.display_name=x.label,n.sort_order=x.position185,n.visible=x.shown,n.version=n.version+1,n.updated_at=@now185
WHERE n.application_id=@app185;
-- A remaining child, including a hidden or custom one, keeps its tab.
INSERT INTO crm185_moves
SELECT n.tenant,n.id,n.parent,r.display_name,r.sort_order,0
FROM crm185_nodes n JOIN iam_resource r ON r.id=n.resource
WHERE r.resource_code IN ('SUPPLY_CHAIN.TABS.CRM.STORES','SUPPLY_CHAIN.TABS.CRM.CUSTOMERS')
 AND NOT EXISTS(SELECT 1 FROM iam_app_menu_node c
 WHERE c.tenant_id=n.tenant AND c.application_id=@app185 AND c.parent_id=n.id AND c.deleted_at IS NULL);
INSERT INTO crm185_changed SELECT DISTINCT tenant FROM crm185_moves
 ON DUPLICATE KEY UPDATE tenant=crm185_changed.tenant;
UPDATE iam_app_menu_node n JOIN crm185_moves x ON x.tenant=n.tenant_id AND x.id=n.id
SET n.visible=0,n.version=n.version+1,n.updated_at=@now185
WHERE n.application_id=@app185 AND x.shown=0;
UPDATE iam_resource r JOIN crm185_plan p ON p.code=r.resource_code COLLATE utf8mb4_general_ci
JOIN iam_resource d ON d.application_id=@app185 AND d.resource_code COLLATE utf8mb4_general_ci=p.target
SET r.parent_id=d.id,r.display_name=p.label,r.sort_order=p.position185,r.version=r.version+1,r.updated_at=@now185
WHERE r.application_id=@app185 AND (r.parent_id<>d.id OR r.display_name COLLATE utf8mb4_general_ci<>p.label OR r.sort_order<>p.position185);
UPDATE iam_resource_ui u JOIN iam_resource r ON r.id=u.resource_id
SET u.visible=0,u.version=u.version+1,u.updated_at=@now185
WHERE r.application_id=@app185 AND r.resource_code IN ('SUPPLY_CHAIN.TABS.CRM.STORES','SUPPLY_CHAIN.TABS.CRM.CUSTOMERS')
 AND u.visible=1 AND NOT EXISTS(SELECT 1 FROM iam_resource c WHERE c.parent_id=r.id AND c.deleted_at IS NULL);
UPDATE iam_app_settings a JOIN crm185_changed x ON x.tenant=a.tenant_id
SET a.version=a.version+1,a.updated_at=@now185 WHERE a.application_id=@app185;
UPDATE iam_tenant t JOIN crm185_changed x ON x.tenant=t.id
SET t.version=t.version+1,t.policy_version=t.policy_version+1,t.updated_at=@now185;
COMMIT;
DROP TEMPORARY TABLE crm185_plan,crm185_nodes,crm185_moves,crm185_changed;
