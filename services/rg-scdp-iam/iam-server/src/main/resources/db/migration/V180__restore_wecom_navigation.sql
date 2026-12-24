-- V161 retired the former sync-control route. Repair only the V172/173/175 catalog.
-- Run on one connection under the migration lock. Stop and roll back on the first error.
DROP TEMPORARY TABLE IF EXISTS wx180_expected, wx180_check, wx180_packages, wx180_tenants, wx180_actions, wx180_new;
CREATE TEMPORARY TABLE wx180_expected (
    code VARCHAR(128) PRIMARY KEY, kind VARCHAR(16) NOT NULL, parent_id BINARY(16),
    permission VARCHAR(128), route_key VARCHAR(128), resource_id BINARY(16) UNIQUE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE wx180_check (
    valid INT NOT NULL, CONSTRAINT ck_wx180_catalog CHECK (valid=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE wx180_packages (
    package_version_id BINARY(16) NOT NULL, resource_id BINARY(16) NOT NULL,
    PRIMARY KEY(package_version_id,resource_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE wx180_tenants (
    tenant_id BINARY(16) PRIMARY KEY, root_node BINARY(16) NOT NULL,
    section_node BINARY(16) NOT NULL, changed BOOLEAN NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE wx180_new (
    tenant_id BINARY(16) NOT NULL, resource_id BINARY(16) NOT NULL,
    node_id BINARY(16) NOT NULL, parent_node BINARY(16) NOT NULL, init_grant BOOLEAN NOT NULL,
    PRIMARY KEY(tenant_id,resource_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TEMPORARY TABLE wx180_actions LIKE wx180_new;
START TRANSACTION;
SET @wx180_now=UTC_TIMESTAMP(6);
SET @wx180_app=(SELECT id FROM iam_application WHERE CAST(app_code AS BINARY)='SUPPLY_CHAIN'
    AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE);
SET @wx180_root=(SELECT r.id FROM iam_resource r JOIN iam_resource_ui u ON u.resource_id=r.id
    JOIN iam_resource top_node ON top_node.id=r.parent_id AND top_node.application_id=r.application_id
    WHERE r.application_id=@wx180_app AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.MENU.DINGHUOBAO'
      AND CAST(top_node.resource_code AS BINARY)='SUPPLY_CHAIN.ROOT'
      AND top_node.resource_type='APPLICATION' AND top_node.status='ACTIVE' AND top_node.deleted_at IS NULL
      AND CAST(u.route_key AS BINARY)='supply.integration.menu' AND u.visible=1
      AND r.resource_type='MENU' AND r.status='ACTIVE' AND r.deleted_at IS NULL FOR UPDATE);
SET @wx180_section=(SELECT r.id FROM iam_resource r JOIN iam_resource_ui u ON u.resource_id=r.id
    WHERE r.application_id=@wx180_app AND CAST(r.resource_code AS BINARY)='SUPPLY_CHAIN.SECTION.DINGHUOBAO.CONNECTIONS'
      AND r.parent_id=@wx180_root AND CAST(u.route_key AS BINARY)='supply.section.dinghuobao.connections'
      AND u.visible=1 AND r.resource_type='MENU' AND r.status='ACTIVE' AND r.deleted_at IS NULL FOR UPDATE);
SET @wx180_scope=UUID_TO_BIN('76a199b6-62ac-4ac1-8eef-34d079500010');
SET @wx180_event=UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079500010');

INSERT INTO wx180_expected(code,kind,parent_id,permission,route_key) VALUES
 ('PAGE.WECOM_SCOPE','PAGE',@wx180_section,NULL,'supply.integration.wecom-scope'),
 ('PAGE.WECOM_EVENT','PAGE',@wx180_section,NULL,'supply.integration.wecom-events'),
 ('API.WECOM_SCOPE_READ','API',@wx180_scope,'integration:wecom-scope:read',NULL),
 ('API.WECOM_SCOPE_CHECK','API',@wx180_scope,'integration:wecom-scope:check',NULL),
 ('API.WECOM_SCOPE_BIND','API',@wx180_scope,'integration:wecom-scope:bind',NULL),
 ('API.WECOM_SCOPE_IDENTIFY','API',@wx180_scope,'integration:wecom-scope:identify',NULL),
 ('API.WECOM_EVENT_READ','API',@wx180_event,'integration:wecom-events:read',NULL),
 ('API.WECOM_EVENT_RETRY','API',@wx180_event,'integration:wecom-events:retry',NULL),
 ('API.WECOM_EVENT_DISMISS','API',@wx180_event,'integration:wecom-events:dismiss',NULL),
 ('ACTION.SCENE_READ','BUTTON',@wx180_event,'integration:wecom-scene:read',NULL),
 ('ACTION.SCENE_RETRY','BUTTON',@wx180_event,'integration:wecom-scene:retry',NULL);

UPDATE wx180_expected e JOIN iam_resource r
    ON r.application_id=@wx180_app AND CAST(r.resource_code AS BINARY)=CAST(CONCAT('SUPPLY_CHAIN.',e.code) AS BINARY)
LEFT JOIN iam_resource_ui u ON u.resource_id=r.id
SET e.resource_id=r.id
WHERE r.status='ACTIVE' AND r.deleted_at IS NULL AND CAST(r.resource_type AS BINARY)=CAST(e.kind AS BINARY)
  AND CAST(r.permission_code AS BINARY)<=>CAST(e.permission AS BINARY)
  AND (r.parent_id=e.parent_id OR (e.kind='PAGE' AND r.parent_id IS NULL))
  AND (e.kind<>'PAGE' OR (u.visible=1 AND CAST(u.route_key AS BINARY)=CAST(e.route_key AS BINARY)
       AND r.id=IF(e.code='PAGE.WECOM_SCOPE',@wx180_scope,@wx180_event)));
-- A missing/ambiguous parent, changed resource, route or permission aborts before permanent changes.
INSERT INTO wx180_check SELECT @wx180_section IS NOT NULL AND COUNT(resource_id)=11 FROM wx180_expected;

INSERT INTO wx180_packages
SELECT root.package_version_id,e.resource_id FROM iam_package_resource root
JOIN iam_package_resource section ON section.package_version_id=root.package_version_id
    AND section.resource_id=@wx180_section
CROSS JOIN wx180_expected e
WHERE root.resource_id=@wx180_root AND NOT EXISTS (
    SELECT 1 FROM iam_package_resource p WHERE p.package_version_id=root.package_version_id
    AND p.resource_id=e.resource_id);

-- A package change alone also invalidates cached permissions for its eligible subscribers.
INSERT INTO wx180_tenants
SELECT t.id,m.id,n.id,MAX(EXISTS (SELECT 1 FROM wx180_packages x WHERE x.package_version_id=s.package_version_id))
FROM iam_tenant t JOIN iam_tenant_subscription s ON s.tenant_id=t.id
JOIN iam_app_settings a ON a.tenant_id=t.id AND a.application_id=@wx180_app
JOIN iam_package_resource p ON p.package_version_id=s.package_version_id AND p.resource_id=@wx180_section
JOIN iam_package_resource q ON q.package_version_id=s.package_version_id AND q.resource_id=@wx180_root
JOIN iam_app_menu_node m ON m.tenant_id=t.id AND m.application_id=@wx180_app AND m.resource_id=@wx180_root
JOIN iam_app_menu_node n ON n.tenant_id=t.id AND n.application_id=@wx180_app AND n.resource_id=@wx180_section AND n.parent_id=m.id
WHERE t.status='ACTIVE' AND t.deleted_at IS NULL AND s.status IN ('ACTIVE','SCHEDULED') AND s.deleted_at IS NULL
  AND s.effective_from<=@wx180_now AND s.effective_to>@wx180_now
  AND m.status='ACTIVE' AND m.node_type='MENU' AND m.visible=1 AND m.deleted_at IS NULL
  AND n.status='ACTIVE' AND n.node_type='MENU' AND n.visible=1 AND n.deleted_at IS NULL
GROUP BY t.id,m.id,n.id;

-- Never resurrect an existing installation (including disabled, hidden and soft-deleted nodes).
INSERT INTO wx180_new
SELECT t.tenant_id,e.resource_id,UUID_TO_BIN(UUID()),t.section_node,TRUE
FROM wx180_tenants t CROSS JOIN wx180_expected e
WHERE e.kind='PAGE' AND NOT EXISTS (
    SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=t.tenant_id AND n.application_id=@wx180_app
      AND n.resource_id=e.resource_id);

UPDATE iam_resource r JOIN wx180_expected e ON e.resource_id=r.id
SET r.parent_id=@wx180_section,r.updated_at=@wx180_now,r.version=r.version+1
WHERE e.kind='PAGE' AND r.parent_id IS NULL;
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT package_version_id,resource_id,@wx180_now FROM wx180_packages;

INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT x.tenant_id,@wx180_app,x.node_id,x.parent_node,r.id,'PAGE',r.display_name,r.sort_order,TRUE,'ACTIVE',@wx180_now,@wx180_now
FROM wx180_new x JOIN iam_resource r ON r.id=x.resource_id;

-- An existing page may receive missing assignable actions, never new grants.
INSERT INTO wx180_actions
SELECT t.tenant_id,e.resource_id,UUID_TO_BIN(UUID()),p.id,(e.kind='API' AND fresh.node_id IS NOT NULL)
FROM wx180_tenants t CROSS JOIN wx180_expected e
JOIN iam_app_menu_node p ON p.tenant_id=t.tenant_id AND p.application_id=@wx180_app
    AND p.resource_id=e.parent_id AND p.parent_id=t.section_node AND p.node_type='PAGE'
    AND p.visible=1 AND p.status='ACTIVE' AND p.deleted_at IS NULL
LEFT JOIN wx180_new fresh ON fresh.tenant_id=t.tenant_id AND fresh.node_id=p.id
WHERE e.kind<>'PAGE' AND NOT EXISTS (
    SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=t.tenant_id AND n.application_id=@wx180_app
      AND n.resource_id=e.resource_id);
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT x.tenant_id,@wx180_app,x.node_id,x.parent_node,r.id,'BUTTON',r.display_name,r.sort_order,FALSE,'ACTIVE',@wx180_now,@wx180_now
FROM wx180_actions x JOIN iam_resource r ON r.id=x.resource_id;
INSERT INTO wx180_new SELECT * FROM wx180_actions;

INSERT INTO iam_role_resource(tenant_id,role_id,resource_id,status,created_at,updated_at)
SELECT x.tenant_id,r.id,x.resource_id,'ACTIVE',@wx180_now,@wx180_now
FROM wx180_new x JOIN iam_role r ON r.tenant_id=x.tenant_id
JOIN iam_role_resource g ON g.tenant_id=r.tenant_id AND g.role_id=r.id AND g.resource_id=@wx180_root AND g.status='ACTIVE'
WHERE x.init_grant=1 AND r.role_type='SYSTEM' AND CAST(r.role_code AS BINARY)='TENANT_SUPER_ADMIN'
  AND r.status='ACTIVE' AND r.deleted_at IS NULL AND NOT EXISTS (
    SELECT 1 FROM iam_role_resource old WHERE old.tenant_id=x.tenant_id AND old.role_id=r.id AND old.resource_id=x.resource_id);

INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
SELECT x.tenant_id,@wx180_app,r.id,x.node_id
FROM wx180_new x JOIN wx180_tenants t ON t.tenant_id=x.tenant_id
JOIN iam_app_role r ON r.tenant_id=x.tenant_id AND r.application_id=@wx180_app
JOIN iam_app_role_grant g ON g.tenant_id=x.tenant_id AND g.application_id=@wx180_app
    AND g.role_id=r.id AND g.menu_node_id=t.root_node
WHERE x.init_grant=1 AND CAST(r.role_code AS BINARY)='SUPPLY_BOOTSTRAP_ADMIN' AND r.protected_role=TRUE
  AND r.status='ACTIVE' AND r.deleted_at IS NULL;

UPDATE wx180_tenants t JOIN wx180_new x ON x.tenant_id=t.tenant_id SET t.changed=TRUE;
UPDATE iam_app_settings a JOIN wx180_tenants t ON t.tenant_id=a.tenant_id
SET a.version=a.version+1,a.updated_at=@wx180_now WHERE a.application_id=@wx180_app AND t.changed=TRUE;
UPDATE iam_tenant a JOIN wx180_tenants t ON t.tenant_id=a.id
SET a.version=a.version+1,a.policy_version=a.policy_version+1,a.updated_at=@wx180_now WHERE t.changed=TRUE;
COMMIT;
DROP TEMPORARY TABLE wx180_actions, wx180_new, wx180_tenants, wx180_packages, wx180_check, wx180_expected;
