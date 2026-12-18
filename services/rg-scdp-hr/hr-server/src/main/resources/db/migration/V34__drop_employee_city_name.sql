-- 员工归属统一使用 department_id。历史任职、已结算工资和原始导入记录不变。
ALTER TABLE hr_employee DROP COLUMN city_name;
