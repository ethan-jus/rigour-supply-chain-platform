-- An opt-in capability. No UI route, role grant or scope rule.
DROP TEMPORARY TABLE IF EXISTS nav184_plan,nav184_guard,nav184_packages,nav184_nodes;
CREATE TEMPORARY TABLE nav184_plan (
 code VARCHAR(128) PRIMARY KEY, parent_code VARCHAR(128), kind VARCHAR(16), route_key VARCHAR(160),
 path VARCHAR(255), perm VARCHAR(128),old_name VARCHAR(128),new_name VARCHAR(128)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
INSERT INTO nav184_plan VALUES
 ('SUPPLY_CHAIN.ROOT',NULL,'APPLICATION',NULL,NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.MENU.CRM','SUPPLY_CHAIN.ROOT','MENU','supply.crm.menu',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.SECTION.CRM.STORES','SUPPLY_CHAIN.MENU.CRM','MENU','supply.section.crm.stores',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.TABS.CRM.STORES','SUPPLY_CHAIN.SECTION.CRM.STORES','MENU','supply.tabs.crm.stores',NULL,NULL,NULL,NULL),
 ('SUPPLY_CHAIN.PAGE.CRM_STORE_LIBRARY','SUPPLY_CHAIN.TABS.CRM.STORES','PAGE','supply.crm.stores.library','/supply-chain/crm/stores/library','crm:store:library-read','全部门店','门店管理');
CREATE TEMPORARY TABLE nav184_guard(ok INT NOT NULL,CONSTRAINT ck_nav184 CHECK(ok=1)) ENGINE=InnoDB;

CREATE TEMPORARY TABLE nav184_packages(id BINARY(16) PRIMARY KEY, changed BOOLEAN NOT NULL) ENGINE=InnoDB;
CREATE TEMPORARY TABLE nav184_nodes(tenant BINARY(16) PRIMARY KEY, parent BINARY(16), missing BOOLEAN, changed BOOLEAN) ENGINE=InnoDB;
START TRANSACTION;
SET @now184=UTC_TIMESTAMP(6);
SET @app184=(SELECT id FROM iam_application WHERE CAST(app_code AS BINARY)='SUPPLY_CHAIN'
 AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE);
-- Each planned row must exist. Also reject secondary matches on a route, path or action.
INSERT INTO nav184_guard
SELECT COUNT(*)=5 AND COUNT(DISTINCT p.code)=5 AND MIN(COALESCE(
 r.application_id=@app184 AND CAST(r.resource_code AS BINARY)=CAST(p.code AS BINARY)
 AND r.resource_type COLLATE utf8mb4_general_ci=p.kind AND r.status='ACTIVE' AND r.deleted_at IS NULL
 AND (CAST(r.permission_code AS BINARY)<=>CAST(p.perm AS BINARY))
 AND ((p.parent_code IS NULL AND r.parent_id IS NULL) OR
      (parent.application_id=@app184 AND CAST(parent.resource_code AS BINARY)=CAST(p.parent_code AS BINARY)))
 AND (CAST(u.route_key AS BINARY)<=>CAST(p.route_key AS BINARY))
 AND (CAST(u.route_path AS BINARY)<=>CAST(p.path AS BINARY))
 AND (p.kind='APPLICATION' OR u.visible=1)
 AND (p.kind<>'PAGE' OR CAST(r.display_name AS BINARY) IN (CAST(p.old_name AS BINARY),CAST(p.new_name AS BINARY))),0))=1
FROM iam_resource r LEFT JOIN iam_resource_ui u ON u.resource_id=r.id
LEFT JOIN iam_resource parent ON parent.id=r.parent_id
JOIN nav184_plan p ON r.resource_code COLLATE utf8mb4_general_ci=p.code OR r.permission_code COLLATE utf8mb4_general_ci=p.perm OR u.route_key COLLATE utf8mb4_general_ci=p.route_key OR u.route_path COLLATE utf8mb4_general_ci=p.path
FOR UPDATE;


SET @page184=(SELECT id FROM iam_resource WHERE application_id=@app184 AND resource_code='SUPPLY_CHAIN.PAGE.CRM_STORE_LIBRARY');
SET @action184=UUID_TO_BIN('a1840000-0000-7000-8000-000000000001');
INSERT INTO nav184_guard SELECT COUNT(*)=0 OR (COUNT(*)=1 AND MIN(COALESCE(
 r.id=@action184 AND r.application_id=@app184 AND r.parent_id=@page184 AND r.resource_type='BUTTON'
 AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.ACTION.CRM_STORE_SOURCE_READ'
 AND CAST(r.permission_code AS BINARY)='crm:store:source-read' AND CAST(r.display_name AS BINARY)=CAST('查看门店来源' AS BINARY)
 AND r.status='ACTIVE' AND r.deleted_at IS NULL AND u.resource_id IS NULL,0))=1)
FROM iam_resource r LEFT JOIN iam_resource_ui u ON u.resource_id=r.id
WHERE r.id=@action184 OR r.resource_code='SUPPLY_CHAIN.ACTION.CRM_STORE_SOURCE_READ' OR r.permission_code='crm:store:source-read' FOR UPDATE;
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
SELECT @action184,@app184,@page184,'SUPPLY_CHAIN.ACTION.CRM_STORE_SOURCE_READ','BUTTON','crm:store:source-read','查看门店来源',110,'ACTIVE',@now184,@now184
WHERE NOT EXISTS(SELECT 1 FROM iam_resource WHERE id=@action184);

-- Only a published, complete package can carry the button.
INSERT INTO nav184_packages
SELECT v.id,COUNT(existing.resource_id)=0
FROM iam_tenant_package_version v JOIN iam_tenant_package pkg ON pkg.id=v.package_id AND pkg.status='ACTIVE' AND pkg.deleted_at IS NULL
JOIN iam_package_resource pr ON pr.package_version_id=v.id JOIN iam_resource r ON r.id=pr.resource_id
JOIN nav184_plan plan ON CAST(r.resource_code AS BINARY)=CAST(plan.code AS BINARY)
LEFT JOIN iam_package_resource existing ON existing.package_version_id=v.id AND existing.resource_id=@action184
WHERE v.publish_status='PUBLISHED' AND v.deleted_at IS NULL AND r.application_id=@app184
GROUP BY v.id HAVING COUNT(DISTINCT r.id)=5 ORDER BY v.id FOR UPDATE;
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT id,@action184,@now184 FROM nav184_packages WHERE changed;

INSERT INTO nav184_nodes
SELECT t.id,n.id,x.id IS NULL,MAX(p.changed OR x.id IS NULL)
FROM iam_tenant t
JOIN iam_app_settings a ON a.tenant_id=t.id AND a.application_id=@app184 AND a.authorization_mode='ACTIVE'
JOIN iam_tenant_subscription s ON s.tenant_id=t.id AND s.deleted_at IS NULL AND s.status IN ('ACTIVE','SCHEDULED')
 AND s.effective_from<=@now184 AND s.effective_to>@now184
JOIN iam_tenant_package_version pv ON pv.id=s.package_version_id AND pv.publish_status='PUBLISHED' AND pv.deleted_at IS NULL
JOIN iam_tenant_package pkg ON pkg.id=pv.package_id AND pkg.status='ACTIVE' AND pkg.deleted_at IS NULL
JOIN iam_app_menu_node n ON n.tenant_id=t.id AND n.application_id=@app184 AND n.node_type='PAGE'
JOIN iam_resource r ON r.id=n.resource_id
JOIN nav184_packages p ON p.id=pv.id
JOIN iam_app_menu_node g ON g.tenant_id=t.id AND g.application_id=@app184 AND g.id=n.parent_id AND g.resource_id=r.parent_id
JOIN iam_resource group_r ON group_r.id=g.resource_id
JOIN iam_app_menu_node h ON h.tenant_id=t.id AND h.application_id=@app184 AND h.id=g.parent_id AND h.resource_id=group_r.parent_id
JOIN iam_resource higher ON higher.id=h.resource_id
JOIN iam_app_menu_node m ON m.tenant_id=t.id AND m.application_id=@app184 AND m.parent_id IS NULL
 AND m.id=IF(higher.resource_code='SUPPLY_CHAIN.MENU.CRM',h.id,h.parent_id)
JOIN iam_resource root_r ON root_r.id=m.resource_id AND root_r.resource_code='SUPPLY_CHAIN.MENU.CRM' AND root_r.application_id=@app184

LEFT JOIN iam_app_menu_node x ON x.tenant_id=t.id AND x.application_id=@app184 AND x.resource_id=@action184
WHERE t.status='ACTIVE' AND t.deleted_at IS NULL AND n.resource_id=@page184
 AND n.status='ACTIVE' AND n.visible=1 AND n.deleted_at IS NULL
 AND g.node_type='MENU' AND g.status='ACTIVE' AND g.visible=1 AND g.deleted_at IS NULL
 AND h.node_type='MENU' AND h.status='ACTIVE' AND h.visible=1 AND h.deleted_at IS NULL
 AND m.node_type='MENU' AND m.status='ACTIVE' AND m.visible=1 AND m.deleted_at IS NULL
GROUP BY t.id,n.id,x.id ORDER BY t.id,n.id FOR UPDATE;
INSERT INTO nav184_guard SELECT COUNT(*)=0 FROM nav184_nodes d
 JOIN iam_app_menu_node x ON x.tenant_id=d.tenant AND x.resource_id=@action184
 WHERE NOT (x.parent_id<=>d.parent) OR x.application_id<>@app184 OR x.node_type<>'BUTTON' OR x.visible<>0 FOR UPDATE;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT tenant,@app184,UUID_TO_BIN(UUID()),parent,@action184,'BUTTON','查看门店来源',110,0,'ACTIVE',@now184,@now184
FROM nav184_nodes WHERE missing;
UPDATE iam_app_settings a JOIN nav184_nodes d ON d.tenant=a.tenant_id SET a.version=a.version+1,a.updated_at=@now184
 WHERE a.application_id=@app184 AND d.changed;
UPDATE iam_tenant t JOIN nav184_nodes d ON d.tenant=t.id SET t.version=t.version+1,t.policy_version=t.policy_version+1,t.updated_at=@now184
 WHERE d.changed;
COMMIT;
DROP TEMPORARY TABLE nav184_plan,nav184_guard,nav184_packages,nav184_nodes;
