-- 管理类角色始终由服务端识别。该开关仅用于额外保护敏感业务角色。
ALTER TABLE iam_app_role ADD COLUMN admin_only_assignment TINYINT(1) NOT NULL DEFAULT 0;
