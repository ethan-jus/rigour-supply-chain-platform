-- 显式指定单个租户 @scope_tenant。只写订单查询投影，不写交易、薪酬或回款。
-- 运维连接运行，调用方负责事务和核对。仅补缺失项，已有证据变更须另行复核。
-- 按订单原有 BI 事实取已确定的业绩部门，其次取已发布经营城市部门。禁止用员工现部门或重算历史任职。
INSERT INTO rigour_order.order_register_history_department
    (tenant_id,order_id,employee_code,order_date,department_id,department_name,basis,evidence_key)
SELECT o.tenant_id,o.id,o.owner_employee_code,o.order_date,d.id,d.department_name,
       IF(f.performance_department_id IS NULL,'PUBLISHED_CITY','PUBLISHED_DEPARTMENT'),
       IF(f.performance_department_id IS NULL,f.region_code,CAST(f.performance_department_id AS CHAR))
FROM rigour_order.order_sales_order o
JOIN rigour_bi.bi_sales_order_fact f ON f.tenant_id=CAST(@scope_tenant AS BINARY)
 AND f.order_id=o.id AND f.deleted=0
 AND BINARY f.order_no=BINARY o.order_no AND (BINARY f.owner_staff_code <=> BINARY o.owner_employee_code)
 AND f.order_date=o.order_date
JOIN rigour_bi.bi_order_authority a ON a.tenant_id=f.tenant_id AND a.order_id=f.order_id AND a.attribution_state='REVIEW'
LEFT JOIN rigour_bi.bi_sales_contact_city_dim c ON c.tenant_id=a.tenant_id AND c.region_code=f.region_code
JOIN rigour_hr.hr_department d ON d.tenant_id=CAST(@scope_tenant AS BINARY)
 AND d.id=COALESCE(f.performance_department_id,c.department_id) AND d.deleted=0 AND d.status_code='ACTIVE'
WHERE o.tenant_id=CAST(@scope_tenant AS BINARY) AND o.deleted=0
 AND o.order_date IS NOT NULL
 AND o.order_status_code IN ('COMPLETED','SUBMITTED')
 AND o.register_department_id IS NULL AND o.register_assignment_id IS NULL
 AND NOT EXISTS (SELECT 1 FROM rigour_order.order_attribution_snapshot s
                 WHERE s.tenant_id=o.tenant_id AND s.order_id=o.id AND s.state='FROZEN')
 AND NOT EXISTS (SELECT 1 FROM rigour_order.order_register_history_department previous
                 WHERE previous.tenant_id=CAST(@scope_tenant AS BINARY) AND previous.order_id=o.id);
