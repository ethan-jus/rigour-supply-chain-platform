-- 企微员工范围仅初始化受保护的管理员，普通角色另行授权。
SET @wx_app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
SET @wx_parent=(SELECT resource_id FROM iam_resource_ui WHERE route_key='supply.integration.sync-control.menu');
SET @wx_page=UUID_TO_BIN('76a199b6-62ac-4ac1-8eef-34d079500010');
SET @wx_read=UUID_TO_BIN('76a199b6-62ac-4ac1-8eef-34d079500011');
SET @wx_write=UUID_TO_BIN('76a199b6-62ac-4ac1-8eef-34d079500012');
SET @wx_sync=UUID_TO_BIN('76a199b6-62ac-4ac1-8eef-34d079500013');
SET @wx_queue=UUID_TO_BIN('76a199b6-62ac-4ac1-8eef-34d079500014');
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
VALUES
(@wx_page,@wx_app,@wx_parent,'SUPPLY_CHAIN.PAGE.WECOM_SCOPE','PAGE',NULL,'企微员工授权',29,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(@wx_read,@wx_app,@wx_page,'SUPPLY_CHAIN.API.WECOM_SCOPE_READ','API','integration:wecom-scope:read','查看员工核对结果',10,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(@wx_write,@wx_app,@wx_page,'SUPPLY_CHAIN.API.WECOM_SCOPE_BIND','API','integration:wecom-scope:bind','确认映射及范围收缩',20,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(@wx_sync,@wx_app,@wx_page,'SUPPLY_CHAIN.API.WECOM_SCOPE_CHECK','API','integration:wecom-scope:check','发起员工核对',30,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(@wx_queue,@wx_app,@wx_page,'SUPPLY_CHAIN.API.WECOM_SCOPE_IDENTIFY','API','integration:wecom-scope:identify','查看完整员工企微账号',40,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
ON DUPLICATE KEY UPDATE display_name=VALUES(display_name),status='ACTIVE',deleted_at=NULL,updated_at=UTC_TIMESTAMP(6);
INSERT INTO iam_resource_ui(resource_id,route_key,route_path,visible,keep_alive,created_at,updated_at)
VALUES(@wx_page,'supply.integration.wecom-scope','/supply-chain/integration/wecom-scope',TRUE,FALSE,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
ON DUPLICATE KEY UPDATE visible=TRUE,route_path=VALUES(route_path),updated_at=UTC_TIMESTAMP(6);
INSERT IGNORE INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT p.package_version_id,r.id,UTC_TIMESTAMP(6) FROM iam_package_resource p
JOIN iam_resource r ON r.id IN (@wx_page,@wx_read,@wx_write,@wx_sync,@wx_queue)
WHERE p.resource_id=@wx_parent;
INSERT INTO iam_role_resource(tenant_id,role_id,resource_id,status,created_at,updated_at)
SELECT rr.tenant_id,rr.id,r.id,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_role rr JOIN iam_tenant_subscription s ON s.tenant_id=rr.tenant_id
 AND s.status IN ('ACTIVE','SCHEDULED') AND s.deleted_at IS NULL AND s.effective_from<=UTC_TIMESTAMP(6) AND s.effective_to>UTC_TIMESTAMP(6)
JOIN iam_package_resource p ON p.package_version_id=s.package_version_id
JOIN iam_resource r ON r.id=p.resource_id AND r.id IN (@wx_page,@wx_read,@wx_write,@wx_sync,@wx_queue)
WHERE rr.role_type='SYSTEM' AND rr.role_code='TENANT_SUPER_ADMIN' AND rr.status='ACTIVE' AND rr.deleted_at IS NULL
ON DUPLICATE KEY UPDATE status='ACTIVE',updated_at=UTC_TIMESTAMP(6);
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT n.tenant_id,n.application_id,@wx_page,n.id,@wx_page,'PAGE','企微员工授权',29,TRUE,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_app_menu_node n WHERE n.resource_id=@wx_parent AND n.deleted_at IS NULL
ON DUPLICATE KEY UPDATE parent_id=VALUES(parent_id),visible=TRUE,status='ACTIVE',deleted_at=NULL,updated_at=UTC_TIMESTAMP(6);
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT p.tenant_id,p.application_id,UUID_TO_BIN(UUID()),p.id,r.id,'BUTTON',r.display_name,r.sort_order,FALSE,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_app_menu_node p JOIN iam_resource r ON r.application_id=p.application_id AND r.parent_id=@wx_page
WHERE p.application_id=@wx_app AND p.resource_id=@wx_page AND p.deleted_at IS NULL
AND r.permission_code IN ('integration:wecom-scope:read','integration:wecom-scope:check','integration:wecom-scope:bind','integration:wecom-scope:identify')
AND r.status='ACTIVE' AND r.deleted_at IS NULL
AND NOT EXISTS(SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=p.tenant_id AND n.application_id=p.application_id AND n.resource_id=r.id AND n.deleted_at IS NULL);

-- 只补齐现有受保护初始化管理员；普通业务、只读及城市角色不自动获得租户级来源管理。
INSERT IGNORE INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
SELECT r.tenant_id,r.application_id,r.id,n.id FROM iam_app_role r
JOIN iam_app_menu_node n ON n.tenant_id=r.tenant_id AND n.application_id=r.application_id
JOIN iam_resource a ON a.id=n.resource_id
WHERE r.application_id=@wx_app AND r.role_code='SUPPLY_BOOTSTRAP_ADMIN' AND r.protected_role=TRUE
AND r.status='ACTIVE' AND r.deleted_at IS NULL AND n.status='ACTIVE' AND n.deleted_at IS NULL
AND (a.id=@wx_page OR a.parent_id=@wx_page);

UPDATE iam_app_settings SET version=version+1,updated_at=UTC_TIMESTAMP(6)
WHERE application_id=@wx_app AND EXISTS(SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=iam_app_settings.tenant_id AND n.application_id=@wx_app AND n.resource_id=@wx_page AND n.deleted_at IS NULL);
UPDATE iam_tenant SET policy_version=policy_version+1,version=version+1,updated_at=UTC_TIMESTAMP(6)
WHERE EXISTS(SELECT 1 FROM iam_app_menu_node n WHERE n.tenant_id=iam_tenant.id AND n.application_id=@wx_app AND n.resource_id=@wx_page AND n.deleted_at IS NULL);
