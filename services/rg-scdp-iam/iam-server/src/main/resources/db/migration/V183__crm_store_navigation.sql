-- Rename existing CRM pages in place. No resource, grant or route is created.
DROP TEMPORARY TABLE IF EXISTS nav183_plan,nav183_guard,nav183_rows,nav183_changed;
CREATE TEMPORARY TABLE nav183_plan (
 code VARCHAR(128) PRIMARY KEY, parent_code VARCHAR(128), kind VARCHAR(16), route_key VARCHAR(160),
 path VARCHAR(255), perm VARCHAR(128),old_name VARCHAR(128),new_name VARCHAR(128)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
INSERT INTO nav183_plan VALUES
 ('SUPPLY_CHAIN.ROOT',NULL,'APPLICATION',NULL,NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.MENU.CRM','SUPPLY_CHAIN.ROOT','MENU','supply.crm.menu',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.SECTION.CRM.OPERATIONS','SUPPLY_CHAIN.MENU.CRM','MENU','supply.section.crm.operations',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.SECTION.CRM.STORES','SUPPLY_CHAIN.MENU.CRM','MENU','supply.section.crm.stores',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.TABS.CRM.STORES','SUPPLY_CHAIN.SECTION.CRM.STORES','MENU','supply.tabs.crm.stores',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_LIBRARY','SUPPLY_CHAIN.TABS.CRM.STORES','PAGE','supply.crm.stores.library','/supply-chain/crm/stores/library','crm:store:library-read','全部门店','门店管理'),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_COOPERATED','SUPPLY_CHAIN.TABS.CRM.STORES','PAGE','supply.crm.stores.cooperated','/supply-chain/crm/stores/cooperated','crm:store:cooperation-read','历史合作','合作门店'),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_PUBLIC','SUPPLY_CHAIN.SECTION.CRM.OPERATIONS','PAGE','supply.crm.stores.public','/supply-chain/crm/stores/public','crm:pool:public-read','公海','公海门店'),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_MINE','SUPPLY_CHAIN.SECTION.CRM.OPERATIONS','PAGE','supply.crm.stores.mine','/supply-chain/crm/stores/mine','crm:pool:private-read','我的客户','私海门店');
CREATE TEMPORARY TABLE nav183_guard(ok INT NOT NULL,CONSTRAINT ck_nav183 CHECK(ok=1)) ENGINE=InnoDB;
CREATE TEMPORARY TABLE nav183_rows (
 tenant BINARY(16),node BINARY(16),revision BIGINT,original VARCHAR(128),replacement VARCHAR(128),
 PRIMARY KEY(tenant,node)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE nav183_changed (tenant BINARY(16) PRIMARY KEY) ENGINE=InnoDB;

START TRANSACTION;
SET @now183=UTC_TIMESTAMP(6);
SET @app183=(SELECT id FROM iam_application WHERE CAST(app_code AS BINARY)='SUPPLY_CHAIN'
 AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE);
-- Each planned row must exist. Also reject secondary matches on a route, path or action.
INSERT INTO nav183_guard
SELECT COUNT(*)=9 AND COUNT(DISTINCT p.code)=9 AND MIN(COALESCE(
 r.application_id=@app183 AND CAST(r.resource_code AS BINARY)=CAST(p.code AS BINARY)
 AND r.resource_type COLLATE utf8mb4_general_ci=p.kind AND r.status='ACTIVE' AND r.deleted_at IS NULL
 AND (CAST(r.permission_code AS BINARY)<=>CAST(p.perm AS BINARY))
 AND ((p.parent_code IS NULL AND r.parent_id IS NULL) OR
      (parent.application_id=@app183 AND CAST(parent.resource_code AS BINARY)=CAST(p.parent_code AS BINARY)))
 AND (CAST(u.route_key AS BINARY)<=>CAST(p.route_key AS BINARY))
 AND (CAST(u.route_path AS BINARY)<=>CAST(p.path AS BINARY))
 AND (p.kind='APPLICATION' OR u.visible=1)
 AND (p.kind<>'PAGE' OR CAST(r.display_name AS BINARY) IN (CAST(p.old_name AS BINARY),CAST(p.new_name AS BINARY))),0))=1
FROM iam_resource r LEFT JOIN iam_resource_ui u ON u.resource_id=r.id
LEFT JOIN iam_resource parent ON parent.id=r.parent_id
JOIN nav183_plan p ON r.resource_code COLLATE utf8mb4_general_ci=p.code OR r.permission_code COLLATE utf8mb4_general_ci=p.perm OR u.route_key COLLATE utf8mb4_general_ci=p.route_key OR u.route_path COLLATE utf8mb4_general_ci=p.path
FOR UPDATE;

-- Lock the subscription, package, whole visible chain and versions in the same current read.
-- The settings editor records the node UUID; timestamps alone also reflect V161.
INSERT INTO nav183_rows
SELECT t.id,n.id,n.version,n.display_name,p.new_name
FROM iam_tenant t
JOIN iam_app_settings a ON a.tenant_id=t.id AND a.application_id=@app183 AND a.authorization_mode='ACTIVE'
JOIN iam_tenant_subscription s ON s.tenant_id=t.id AND s.deleted_at IS NULL AND s.status IN ('ACTIVE','SCHEDULED')
 AND s.effective_from<=@now183 AND s.effective_to>@now183
JOIN iam_tenant_package_version pv ON pv.id=s.package_version_id AND pv.publish_status='PUBLISHED' AND pv.deleted_at IS NULL
JOIN iam_tenant_package pkg ON pkg.id=pv.package_id AND pkg.status='ACTIVE' AND pkg.deleted_at IS NULL
JOIN iam_app_menu_node n ON n.tenant_id=t.id AND n.application_id=@app183 AND n.node_type='PAGE'
JOIN iam_resource r ON r.id=n.resource_id
JOIN nav183_plan p ON p.code=r.resource_code COLLATE utf8mb4_general_ci AND p.kind='PAGE'
JOIN iam_app_menu_node g ON g.tenant_id=t.id AND g.application_id=@app183 AND g.id=n.parent_id AND g.resource_id=r.parent_id
JOIN iam_resource group_r ON group_r.id=g.resource_id
JOIN iam_app_menu_node h ON h.tenant_id=t.id AND h.application_id=@app183 AND h.id=g.parent_id AND h.resource_id=group_r.parent_id
JOIN iam_resource higher ON higher.id=h.resource_id
JOIN iam_app_menu_node m ON m.tenant_id=t.id AND m.application_id=@app183 AND m.parent_id IS NULL
 AND m.id=IF(higher.resource_code='SUPPLY_CHAIN.MENU.CRM',h.id,h.parent_id)
JOIN iam_resource root_r ON root_r.id=m.resource_id AND root_r.resource_code='SUPPLY_CHAIN.MENU.CRM' AND root_r.application_id=@app183
JOIN iam_package_resource base183 ON base183.package_version_id=pv.id AND base183.resource_id=root_r.parent_id
JOIN iam_package_resource pr ON pr.package_version_id=pv.id AND pr.resource_id=n.resource_id
JOIN iam_package_resource pg ON pg.package_version_id=pv.id AND pg.resource_id=g.resource_id
JOIN iam_package_resource ph ON ph.package_version_id=pv.id AND ph.resource_id=h.resource_id
JOIN iam_package_resource pm ON pm.package_version_id=pv.id AND pm.resource_id=m.resource_id
LEFT JOIN iam_app_audit audit ON audit.tenant_id=t.id AND audit.application_id=@app183
 AND audit.target_id COLLATE utf8mb4_general_ci=BIN_TO_UUID(n.id) AND audit.action_code IN ('MENU_UPDATE','MENU_CREATE')
WHERE t.status='ACTIVE' AND t.deleted_at IS NULL AND audit.id IS NULL
 AND n.deleted_at IS NULL AND n.status='ACTIVE' AND n.visible=1
 AND g.deleted_at IS NULL AND g.status='ACTIVE' AND g.visible=1 AND g.node_type='MENU'
 AND h.deleted_at IS NULL AND h.status='ACTIVE' AND h.visible=1 AND h.node_type='MENU'
 AND m.deleted_at IS NULL AND m.status='ACTIVE' AND m.visible=1 AND m.node_type='MENU'
 AND CAST(n.display_name AS BINARY)=CAST(p.old_name AS BINARY)
 AND n.route_key IS NULL AND n.route_path IS NULL AND n.component_path IS NULL AND n.permission_code IS NULL
 AND NOT EXISTS (SELECT 1 FROM iam_app_menu_node other
   WHERE other.tenant_id=t.id AND other.application_id=@app183 AND other.id NOT IN (n.id,g.id,h.id,m.id)
   AND other.resource_id IN (n.resource_id,g.resource_id,h.resource_id,m.resource_id))
 AND n.icon_key IS NULL AND n.sort_order=r.sort_order
ORDER BY t.id,n.id FOR UPDATE;
INSERT INTO nav183_changed SELECT DISTINCT tenant FROM nav183_rows;

UPDATE iam_app_menu_node n JOIN nav183_rows x ON x.tenant=n.tenant_id AND x.node=n.id
SET n.display_name=x.replacement,n.version=n.version+1,n.updated_at=@now183
WHERE n.application_id=@app183 AND n.version=x.revision AND CAST(n.display_name AS BINARY)=CAST(x.original AS BINARY);
SET @renamed183=ROW_COUNT();
INSERT INTO nav183_guard SELECT COUNT(*)=@renamed183 FROM nav183_rows;
UPDATE iam_resource r JOIN nav183_plan p ON r.resource_code COLLATE utf8mb4_general_ci=p.code AND p.kind='PAGE'
SET r.display_name=p.new_name,r.version=r.version+1,r.updated_at=@now183
WHERE r.application_id=@app183 AND CAST(r.display_name AS BINARY)=CAST(p.old_name AS BINARY);
UPDATE iam_app_settings a JOIN nav183_changed x ON a.tenant_id=x.tenant
SET a.version=a.version+1,a.updated_at=@now183 WHERE a.application_id=@app183;
UPDATE iam_tenant t JOIN nav183_changed x ON x.tenant=t.id
SET t.version=t.version+1,t.policy_version=t.policy_version+1,t.updated_at=@now183;
COMMIT;
DROP TEMPORARY TABLE nav183_rows,nav183_changed,nav183_guard,nav183_plan;
