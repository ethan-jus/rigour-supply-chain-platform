-- Preserve the existing page grants. Export subsequently has a separately revocable action.
SET @app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
SET @page=(SELECT id FROM iam_resource WHERE application_id=@app AND resource_code='SUPPLY_CHAIN.PAGE.SALES_VISITS_RECORDS' AND deleted_at IS NULL);
SET @visit_export=UNHEX(MD5('sales:visit-record:export'));
START TRANSACTION;
INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,sort_order,status,created_at,updated_at)
VALUES(@visit_export,@app,@page,'SUPPLY_CHAIN.ACTION.SALES_VISIT_EXPORT','BUTTON','sales:visit-record:export','导出拜访记录',10,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));
INSERT INTO iam_package_resource(package_version_id,resource_id,created_at)
SELECT package_version_id,@visit_export,UTC_TIMESTAMP(6) FROM iam_package_resource WHERE resource_id=@page;
INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order,visible,status)
SELECT tenant_id,@app,@visit_export,id,@visit_export,'BUTTON','导出拜访记录',10,0,status
FROM iam_app_menu_node WHERE application_id=@app AND resource_id=@page AND deleted_at IS NULL;
INSERT INTO iam_role_resource(tenant_id,role_id,resource_id,status,created_at,updated_at)
SELECT g.tenant_id,g.role_id,@visit_export,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM iam_role_resource g JOIN iam_role r ON r.id=g.role_id AND r.tenant_id=g.tenant_id
WHERE g.resource_id=@page AND g.status='ACTIVE' AND r.deleted_at IS NULL;
UPDATE iam_app_settings SET version=version+1,updated_at=UTC_TIMESTAMP(6) WHERE application_id=@app;
UPDATE iam_tenant SET policy_version=policy_version+1,version=version+1 WHERE id IN (SELECT tenant_id FROM iam_app_settings WHERE application_id=@app);
COMMIT;
