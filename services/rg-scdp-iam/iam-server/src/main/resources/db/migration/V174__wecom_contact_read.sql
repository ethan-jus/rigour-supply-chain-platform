-- Capabilities only. No existing role or data scope is granted access.
SET @app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
SET @parent=(SELECT id FROM iam_resource WHERE application_id=@app AND permission_code='crm:pool:private-read' AND deleted_at IS NULL);
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
VALUES
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079501010'),@app,@parent,'SUPPLY_CHAIN.ACTION.WECOM_STATUS','BUTTON','crm:store:wecom-status','查看企微好友状态',100,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079501011'),@app,@parent,'SUPPLY_CHAIN.ACTION.WECOM_IDENTITY','BUTTON','crm:store:wecom-identity','查看企微身份和头像',101,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079501012'),@app,@parent,'SUPPLY_CHAIN.ACTION.WECOM_COPY','BUTTON','crm:store:wecom-copy','复制客户企微 ID',102,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079501013'),@app,@parent,'SUPPLY_CHAIN.ACTION.WECOM_NOTES','BUTTON','crm:store:wecom-notes','查看企微跟进备注',103,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('86a199b6-62ac-4ac1-8eef-34d079501014'),@app,@parent,'SUPPLY_CHAIN.ACTION.WECOM_ACCOUNT','BUTTON','crm:store:wecom-account','查看企微员工账号',104,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));
INSERT IGNORE INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT p.package_version_id,r.id,UTC_TIMESTAMP(6) FROM iam_package_resource p
JOIN iam_resource r ON r.parent_id=@parent AND r.permission_code LIKE 'crm:store:wecom-%'
WHERE p.resource_id=@parent;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT n.tenant_id,@app,UUID_TO_BIN(UUID()),n.id,r.id,'BUTTON',r.display_name,r.sort_order,FALSE,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_app_menu_node n JOIN iam_resource r ON r.parent_id=@parent AND r.permission_code LIKE 'crm:store:wecom-%'
WHERE n.application_id=@app AND n.resource_id=@parent AND n.deleted_at IS NULL;
UPDATE iam_app_settings SET version=version+1,updated_at=UTC_TIMESTAMP(6) WHERE application_id=@app;
