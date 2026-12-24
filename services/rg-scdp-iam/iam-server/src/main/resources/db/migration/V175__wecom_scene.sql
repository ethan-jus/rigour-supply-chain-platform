-- Capabilities only. No existing role or data scope is granted access.
SET @app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
SET @ops=(SELECT resource_id FROM iam_resource_ui WHERE route_key='supply.integration.wecom-events');
SET @parent=(SELECT id FROM iam_resource WHERE application_id=@app AND permission_code='crm:pool:private-read' AND deleted_at IS NULL);
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
VALUES
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079502010'),@app,@parent,'SUPPLY_CHAIN.ACTION.SCENE_SHOW','BUTTON','sales:wecom-scene:show','拜访出示企微码',120,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079502011'),@app,@parent,'SUPPLY_CHAIN.ACTION.SCENE_CANDIDATES','BUTTON','sales:wecom-scene:candidates','查看本人企微候选',121,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079502012'),@app,@parent,'SUPPLY_CHAIN.ACTION.SCENE_CONFIRM','BUTTON','sales:wecom-scene:confirm','确认访次选择',122,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079502013'),@app,@ops,'SUPPLY_CHAIN.ACTION.SCENE_READ','BUTTON','integration:wecom-scene:read','查看场景码运维',123,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079502014'),@app,@ops,'SUPPLY_CHAIN.ACTION.SCENE_RETRY','BUTTON','integration:wecom-scene:retry','重试场景码回收',124,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));
INSERT IGNORE INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT p.package_version_id,r.id,UTC_TIMESTAMP(6) FROM iam_package_resource p
JOIN iam_resource r ON r.parent_id IN (@parent,@ops) AND r.permission_code LIKE '%:wecom-scene:%'
WHERE p.resource_id=r.parent_id;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT n.tenant_id,@app,UUID_TO_BIN(UUID()),n.id,r.id,'BUTTON',r.display_name,r.sort_order,FALSE,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_app_menu_node n JOIN iam_resource r ON r.parent_id IN (@parent,@ops) AND r.permission_code LIKE '%:wecom-scene:%'
WHERE n.application_id=@app AND n.resource_id=r.parent_id AND n.deleted_at IS NULL;
UPDATE iam_app_settings SET version=version+1,updated_at=UTC_TIMESTAMP(6) WHERE application_id=@app;
