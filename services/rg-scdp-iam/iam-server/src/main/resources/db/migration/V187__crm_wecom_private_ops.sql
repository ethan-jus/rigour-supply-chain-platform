-- 注册企微「批量私发消息」与「一键拉群」两个按钮权限（默认仅初始化管理员拥有，不写任何普通角色授权）。
DROP TEMPORARY TABLE IF EXISTS nav187_actions, nav187_packages, nav187_nodes;
CREATE TEMPORARY TABLE nav187_actions (
    id BINARY(16) PRIMARY KEY,
    code VARCHAR(128) NOT NULL,
    perm VARCHAR(128) NOT NULL,
    label VARCHAR(64) NOT NULL,
    sort_ord INT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
INSERT INTO nav187_actions VALUES
    (UUID_TO_BIN('a1870000-0000-7000-8000-000000000001'), 'SUPPLY_CHAIN.ACTION.CRM_WECOM_CUSTOMER_BROADCAST', 'crm:wecom-customer:broadcast', '批量私发消息', 20),
    (UUID_TO_BIN('a1870000-0000-7000-8000-000000000002'), 'SUPPLY_CHAIN.ACTION.CRM_WECOM_CUSTOMER_GROUP', 'crm:wecom-customer:group', '一键拉群', 30);

CREATE TEMPORARY TABLE nav187_packages (pkg_id BINARY(16) NOT NULL, action_id BINARY(16) NOT NULL, changed BOOLEAN NOT NULL, PRIMARY KEY (pkg_id, action_id)) ENGINE=InnoDB;
CREATE TEMPORARY TABLE nav187_nodes (tenant BINARY(16) NOT NULL, parent BINARY(16) NOT NULL, action_id BINARY(16) NOT NULL, label VARCHAR(64) NOT NULL, sort_ord INT NOT NULL, missing BOOLEAN NOT NULL, changed BOOLEAN NOT NULL, PRIMARY KEY (tenant, action_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

START TRANSACTION;
SET @now187 = UTC_TIMESTAMP(6);
SET @app187 = (SELECT id FROM iam_application WHERE CAST(app_code AS BINARY) = 'SUPPLY_CHAIN'
 AND status = 'ACTIVE' AND deleted_at IS NULL FOR UPDATE);
SET @page187 = (SELECT id FROM iam_resource WHERE application_id = @app187
 AND CAST(resource_code AS BINARY) = 'SUPPLY_CHAIN.PAGE.CRM_WECOM_CUSTOMERS'
 AND resource_type = 'PAGE' AND status = 'ACTIVE' AND deleted_at IS NULL FOR UPDATE);

INSERT INTO iam_resource(id, application_id, parent_id, resource_code, resource_type, permission_code, display_name, sort_order, status, created_at, updated_at)
SELECT a.id, @app187, @page187, a.code, 'BUTTON', a.perm, a.label, a.sort_ord, 'ACTIVE', @now187, @now187
FROM nav187_actions a
WHERE @app187 IS NOT NULL AND @page187 IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM iam_resource r WHERE r.id = a.id OR CAST(r.permission_code AS BINARY) = CAST(a.perm AS BINARY));

INSERT INTO nav187_packages
SELECT pr.package_version_id, r.id, NOT EXISTS (
    SELECT 1 FROM iam_package_resource x
    WHERE x.package_version_id = pr.package_version_id AND x.resource_id = r.id
)
FROM iam_package_resource pr
JOIN iam_tenant_package_version v ON v.id = pr.package_version_id AND v.publish_status = 'PUBLISHED' AND v.deleted_at IS NULL
JOIN iam_tenant_package pkg ON pkg.id = v.package_id AND pkg.status = 'ACTIVE' AND pkg.deleted_at IS NULL
CROSS JOIN nav187_actions a
JOIN iam_resource r ON r.application_id = @app187 AND CAST(r.permission_code AS BINARY) = CAST(a.perm AS BINARY) AND r.deleted_at IS NULL
WHERE @page187 IS NOT NULL AND pr.resource_id = @page187;

INSERT INTO iam_package_resource(package_version_id, resource_id, created_at)
SELECT pkg_id, action_id, @now187 FROM nav187_packages WHERE changed;

INSERT INTO nav187_nodes
SELECT t.id, MIN(n.id), r.id, a.label, a.sort_ord, COUNT(x.id) = 0, MAX(p.changed OR x.id IS NULL)
FROM iam_tenant t
JOIN iam_app_settings st ON st.tenant_id = t.id AND st.application_id = @app187 AND st.authorization_mode = 'ACTIVE'
JOIN iam_tenant_subscription s ON s.tenant_id = t.id AND s.deleted_at IS NULL
 AND s.status IN ('ACTIVE', 'SCHEDULED') AND s.effective_from <= @now187 AND s.effective_to > @now187
JOIN nav187_packages p ON p.pkg_id = s.package_version_id
JOIN iam_resource r ON r.id = p.action_id
JOIN nav187_actions a ON CAST(a.perm AS BINARY) = CAST(r.permission_code AS BINARY)
JOIN iam_app_menu_node n ON n.tenant_id = t.id AND n.application_id = @app187
 AND n.resource_id = @page187 AND n.node_type = 'PAGE' AND n.status = 'ACTIVE' AND n.deleted_at IS NULL
LEFT JOIN iam_app_menu_node x ON x.tenant_id = t.id AND x.application_id = @app187
 AND x.resource_id = r.id AND x.deleted_at IS NULL
WHERE t.status = 'ACTIVE' AND t.deleted_at IS NULL
GROUP BY t.id, r.id, a.label, a.sort_ord;

INSERT INTO iam_app_menu_node(tenant_id, application_id, id, parent_id, resource_id, node_type, display_name, sort_order, visible, status, created_at, updated_at)
SELECT tenant, @app187, UUID_TO_BIN(UUID()), parent, action_id, 'BUTTON', label, sort_ord, 0, 'ACTIVE', @now187, @now187
FROM nav187_nodes WHERE missing;

UPDATE iam_app_settings a
JOIN (SELECT DISTINCT tenant FROM nav187_nodes WHERE changed) d ON d.tenant = a.tenant_id
SET a.version = a.version + 1, a.updated_at = @now187
WHERE a.application_id = @app187;

UPDATE iam_tenant t
JOIN (SELECT DISTINCT tenant FROM nav187_nodes WHERE changed) d ON d.tenant = t.id
SET t.version = t.version + 1, t.policy_version = t.policy_version + 1, t.updated_at = @now187;
COMMIT;

DROP TEMPORARY TABLE nav187_nodes, nav187_packages, nav187_actions;
