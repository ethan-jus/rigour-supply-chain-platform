-- Capabilities only. No existing role or data scope is granted access.
SET @app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
SET @parent=(SELECT id FROM iam_resource WHERE application_id=@app AND permission_code='crm:store:library-read' AND deleted_at IS NULL);
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
VALUES
(UUID_TO_BIN('1e9c167e-7568-440c-9553-d3ec3b2dc5e5'),@app,@parent,'SUPPLY_CHAIN.ACTION.MATCH_CASE_READ','BUTTON','crm:match:case-read','查看例外核实卡',142,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('1157e35e-545a-4d32-8bf1-eedf4832cce7'),@app,@parent,'SUPPLY_CHAIN.ACTION.MATCH_CASE_DECIDE','BUTTON','crm:match:case-decide','处理人店例外',143,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('15df0615-4886-4db8-97d4-d4c12051a09d'),@app,@parent,'SUPPLY_CHAIN.ACTION.MATCH_BATCH_PREVIEW','BUTTON','crm:match:batch-preview','预演批量核实',144,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('a6bdc762-422c-4243-bec6-7310141c2235'),@app,@parent,'SUPPLY_CHAIN.ACTION.MATCH_BATCH_DECIDE','BUTTON','crm:match:batch-decide','批量处理人店例外',145,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
(UUID_TO_BIN('e025fcd3-6ab5-4b96-9d82-2d91996dc30b'),@app,@parent,'SUPPLY_CHAIN.ACTION.MATCH_CASE_EXPORT','BUTTON','crm:match:case-export','导出脱敏核实清单',146,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));
INSERT IGNORE INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT p.package_version_id,r.id,UTC_TIMESTAMP(6) FROM iam_package_resource p
JOIN iam_resource r ON r.parent_id=@parent AND r.permission_code IN ('crm:match:case-read','crm:match:case-decide','crm:match:batch-preview','crm:match:batch-decide','crm:match:case-export')
WHERE p.resource_id=@parent;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status,created_at,updated_at)
SELECT n.tenant_id,@app,UUID_TO_BIN(UUID()),n.id,r.id,'BUTTON',r.display_name,r.sort_order,FALSE,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_app_menu_node n JOIN iam_resource r ON r.parent_id=@parent AND r.permission_code IN ('crm:match:case-read','crm:match:case-decide','crm:match:batch-preview','crm:match:batch-decide','crm:match:case-export')
WHERE n.application_id=@app AND n.resource_id=@parent AND n.deleted_at IS NULL;
UPDATE iam_app_settings SET version=version+1,updated_at=UTC_TIMESTAMP(6) WHERE application_id=@app;
