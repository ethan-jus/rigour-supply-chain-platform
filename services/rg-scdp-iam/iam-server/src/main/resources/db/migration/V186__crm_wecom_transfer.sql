-- 注册企微「离职客户分配」按钮权限（默认仅初始化管理员拥有，不写任何普通角色授权）。
DROP TEMPORARY TABLE IF EXISTS nav186_packages, nav186_nodes;
CREATE TEMPORARY TABLE nav186_packages (id BINARY(16) PRIMARY KEY, changed BOOLEAN NOT NULL) ENGINE=InnoDB;
CREATE TEMPORARY TABLE nav186_nodes (tenant BINARY(16) PRIMARY KEY, parent BINARY(16), missing BOOLEAN NOT NULL, changed BOOLEAN NOT NULL) ENGINE=InnoDB;

START TRANSACTION;
SET @now186 = UTC_TIMESTAMP(6);
SET @app186 = (SELECT id FROM iam_application WHERE CAST(app_code AS BINARY) = 'SUPPLY_CHAIN'
 AND status = 'ACTIVE' AND deleted_at IS NULL FOR UPDATE);
SET @page186 = (SELECT id FROM iam_resource WHERE application_id = @app186
 AND CAST(resource_code AS BINARY) = 'SUPPLY_CHAIN.PAGE.CRM_WECOM_CUSTOMERS'
 AND resource_type = 'PAGE' AND status = 'ACTIVE' AND deleted_at IS NULL FOR UPDATE);
SET @action186 = UUID_TO_BIN('a1860000-0000-7000-8000-000000000001');

INSERT INTO iam_resource(id, application_id, parent_id, resource_code, resource_type, permission_code, display_name, sort_order, status, created_at, updated_at)
SELECT @action186, @app186, @page186, 'SUPPLY_CHAIN.ACTION.CRM_WECOM_CUSTOMER_TRANSFER', 'BUTTON', 'crm:wecom-customer:transfer', '离职客户分配', 10, 'ACTIVE', @now186, @now186
WHERE @app186 IS NOT NULL AND @page186 IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM iam_resource WHERE id = @action186 OR permission_code = 'crm:wecom-customer:transfer');

SET @action186 = (SELECT id FROM iam_resource WHERE application_id = @app186
 AND CAST(permission_code AS BINARY) = 'crm:wecom-customer:transfer' AND deleted_at IS NULL LIMIT 1);

INSERT INTO nav186_packages
SELECT pr.package_version_id, NOT EXISTS (
    SELECT 1 FROM iam_package_resource x
    WHERE x.package_version_id = pr.package_version_id AND x.resource_id = @action186
)
FROM iam_package_resource pr
JOIN iam_tenant_package_version v ON v.id = pr.package_version_id AND v.publish_status = 'PUBLISHED' AND v.deleted_at IS NULL
JOIN iam_tenant_package pkg ON pkg.id = v.package_id AND pkg.status = 'ACTIVE' AND pkg.deleted_at IS NULL
WHERE @page186 IS NOT NULL AND @action186 IS NOT NULL AND pr.resource_id = @page186;

INSERT INTO iam_package_resource(package_version_id, resource_id, created_at)
SELECT id, @action186, @now186 FROM nav186_packages WHERE changed;

INSERT INTO nav186_nodes
SELECT t.id, MIN(n.id), COUNT(x.id) = 0, MAX(p.changed OR x.id IS NULL)
FROM iam_tenant t
JOIN iam_app_settings a ON a.tenant_id = t.id AND a.application_id = @app186 AND a.authorization_mode = 'ACTIVE'
JOIN iam_tenant_subscription s ON s.tenant_id = t.id AND s.deleted_at IS NULL
 AND s.status IN ('ACTIVE', 'SCHEDULED') AND s.effective_from <= @now186 AND s.effective_to > @now186
JOIN nav186_packages p ON p.id = s.package_version_id
JOIN iam_app_menu_node n ON n.tenant_id = t.id AND n.application_id = @app186
 AND n.resource_id = @page186 AND n.node_type = 'PAGE' AND n.status = 'ACTIVE' AND n.deleted_at IS NULL
LEFT JOIN iam_app_menu_node x ON x.tenant_id = t.id AND x.application_id = @app186
 AND x.resource_id = @action186 AND x.deleted_at IS NULL
WHERE t.status = 'ACTIVE' AND t.deleted_at IS NULL
GROUP BY t.id;

INSERT INTO iam_app_menu_node(tenant_id, application_id, id, parent_id, resource_id, node_type, display_name, sort_order, visible, status, created_at, updated_at)
SELECT tenant, @app186, UUID_TO_BIN(UUID()), parent, @action186, 'BUTTON', '离职客户分配', 10, 0, 'ACTIVE', @now186, @now186
FROM nav186_nodes WHERE missing;

UPDATE iam_app_settings a JOIN nav186_nodes d ON d.tenant = a.tenant_id
SET a.version = a.version + 1, a.updated_at = @now186
WHERE a.application_id = @app186 AND d.changed;

UPDATE iam_tenant t JOIN nav186_nodes d ON d.tenant = t.id
SET t.version = t.version + 1, t.policy_version = t.policy_version + 1, t.updated_at = @now186
WHERE d.changed;
COMMIT;

DROP TEMPORARY TABLE nav186_nodes, nav186_packages;
