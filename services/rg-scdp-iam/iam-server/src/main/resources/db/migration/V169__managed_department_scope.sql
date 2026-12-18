-- 仅迁移原来使用本部门的城市总。已自定义范围的角色和功能授权保持不变。
SET @app=(SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN' AND deleted_at IS NULL);
START TRANSACTION;
UPDATE iam_app_role r
JOIN iam_app_settings settings ON settings.tenant_id=r.tenant_id AND settings.application_id=r.application_id
JOIN iam_tenant t ON t.id=r.tenant_id
SET r.data_scope_mode='MANAGED',r.data_scope_departments=JSON_ARRAY(),r.version=r.version+1,
    r.updated_at=UTC_TIMESTAMP(6),settings.version=settings.version+1,settings.updated_at=UTC_TIMESTAMP(6),
    t.policy_version=t.policy_version+1,t.version=t.version+1
WHERE r.application_id=@app AND r.role_code IN ('CITY_MANGER','CITY_MANAGER')
  AND r.data_scope_mode='DEPARTMENT' AND r.deleted_at IS NULL AND r.protected_role=FALSE;
COMMIT;
