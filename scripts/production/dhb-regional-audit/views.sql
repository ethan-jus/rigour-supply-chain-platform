-- Install as tenant/connector-scoped read views in the operations schema.
CREATE OR REPLACE VIEW jobs AS SELECT job_id,started_at,finished_at,status FROM rigour_integration.integration_dhb_page_job
WHERE tenant_id=@TENANT AND connector_id=@CONNECTOR AND scope='BUSINESS_CHAIN' AND finished_at IS NOT NULL
AND JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.triggerType'))='SCHEDULED_BUSINESS_CHAIN';

CREATE OR REPLACE VIEW refreshes AS SELECT id,started_time,completed_time,status_code FROM rigour_bi.bi_etl_run
WHERE tenant_id=@TENANT AND job_code='SUPPLY_DASHBOARD_HOURLY';

CREATE OR REPLACE VIEW cities AS SELECT department_id,department_path,city_name,region_code FROM rigour_bi.bi_sales_contact_city_dim WHERE tenant_id=@TENANT;

CREATE OR REPLACE VIEW departments AS SELECT id department_id,department_path FROM rigour_bi.bi_source_hr_hr_department WHERE tenant_id=@TENANT;

CREATE OR REPLACE VIEW areas AS SELECT m.source_object_id source_area,b.department_id,a.area_code FROM rigour_integration.integration_external_object_mapping m
 JOIN rigour_crm.crm_customer_area a ON a.tenant_id=m.tenant_id AND a.area_code=m.internal_object_no AND a.status='ACTIVE' AND a.deleted=0
 LEFT JOIN rigour_bi.bi_operating_area_department b ON b.tenant_id=a.tenant_id AND b.area_id=a.id
 WHERE m.tenant_id=UUID_TO_BIN(@TENANT) AND m.connector_id=UUID_TO_BIN(@CONNECTOR) AND m.source_object_type='CUSTOMER_AREA' AND m.mapping_status='ACTIVE' AND m.deleted_at IS NULL;

CREATE OR REPLACE VIEW history AS SELECT s.source_no,s.state,m.order_id FROM rigour_order.order_sync_source s
 LEFT JOIN rigour_order.order_history_member m ON m.tenant_id=s.tenant_id AND m.group_id=s.group_id
 WHERE s.tenant_id=@TENANT AND s.connector_id=@CONNECTOR;

CREATE OR REPLACE VIEW orders AS SELECT o.id,o.order_no,o.source_order_no,o.source_system_code,o.order_date,o.order_status_code,o.payable_amount,o.deleted,o.region_code,
 a.state attribution,CASE WHEN a.state='FROZEN' THEN a.department_id ELSE (
   SELECT IF(COUNT(*)=1,MIN(h.department_id),NULL) FROM rigour_hr.hr_employee_assignment h
   WHERE h.tenant_id=@TENANT AND h.employee_code=o.owner_employee_code COLLATE utf8mb4_general_ci
   AND h.effective_from<=o.order_date AND (h.effective_to IS NULL OR h.effective_to>o.order_date)
 ) END performance_department FROM rigour_order.order_sales_order o
 LEFT JOIN rigour_order.order_attribution_snapshot a ON a.tenant_id=o.tenant_id AND a.order_id=o.id WHERE o.tenant_id=@TENANT;

CREATE OR REPLACE VIEW board AS SELECT order_id,performance_department_id,order_status_code,order_date,payable_amount,region_code,deleted FROM rigour_bi.bi_sales_order_fact WHERE tenant_id=@TENANT;

CREATE OR REPLACE VIEW cash AS SELECT p.payment_id,p.performance_department_id,p.order_id,p.paid_amount,p.region_code,COALESCE(c.cash_at,p.payment_time) cash_at,s.payment_status_code,
 COALESCE(c.reference_no,o.source_document_no) reference_no,o.source_document_no,o.payment_no FROM rigour_bi.bi_sales_payment_fact p
 LEFT JOIN rigour_bi.bi_payment_status s ON s.tenant_id=@TENANT AND s.id=p.payment_id
 LEFT JOIN rigour_bi.bi_cash_application a ON a.tenant_id=@TENANT AND a.id=p.payment_id
 LEFT JOIN rigour_bi.bi_cash_receipt c ON c.tenant_id=@TENANT AND c.id=UNHEX(a.cash_key)
 LEFT JOIN rigour_order.order_payment_record o ON o.tenant_id=@TENANT AND o.id=p.payment_id WHERE p.tenant_id=@TENANT AND p.deleted=0;

CREATE OR REPLACE VIEW work AS SELECT object_type,source_id,applied,retry_policy,source_updated_at,checked_at,fingerprint FROM rigour_integration.integration_dhb_incremental_work
WHERE tenant_id=@TENANT AND connector_id=@CONNECTOR AND object_type IN ('RECEIPT','SALES_ORDER');

CREATE OR REPLACE VIEW manual AS SELECT source_object_type,source_id FROM rigour_integration.integration_manual_resolution WHERE tenant_id=UUID_TO_BIN(@TENANT) AND connector_id=UUID_TO_BIN(@CONNECTOR) AND status='ACTIVE';

CREATE OR REPLACE VIEW payments AS SELECT p.id,p.order_id,p.payment_no,p.source_document_no,p.paid_amount,p.payment_status_code,p.deleted,
 (SELECT JSON_OBJECTAGG(x.reversal_no,CAST(x.reversed_amount AS CHAR))
    FROM rigour_order.order_dhb_receipt_reversal x
   WHERE x.tenant_id=@TENANT AND x.connector_id=@CONNECTOR AND x.payment_id=p.id AND x.order_id=p.order_id
     AND x.receipt_no=p.source_document_no COLLATE utf8mb4_general_ci) reversals,
 CASE WHEN p.deleted=1 THEN p.payment_owner_department_id END archived_department,
 CASE WHEN NULLIF(TRIM(p.payment_owner_evidence),'') IS NOT NULL AND NULLIF(TRIM(p.payment_owner_code),'') IS NOT NULL
 THEN (SELECT IF(COUNT(*)=1,MIN(h.department_id),NULL) FROM rigour_hr.hr_employee_assignment h
   WHERE h.tenant_id=@TENANT AND h.employee_code=p.payment_owner_code COLLATE utf8mb4_general_ci
   AND h.effective_from<=COALESCE(r.cash_at,p.payment_time)
   AND (h.effective_to IS NULL OR h.effective_to>COALESCE(r.cash_at,p.payment_time)))
 END performance_department
 FROM rigour_order.order_payment_record p
 LEFT JOIN rigour_bi.bi_cash_application a ON a.tenant_id=@TENANT AND a.id=p.id
 LEFT JOIN rigour_bi.bi_cash_receipt r ON r.tenant_id=@TENANT AND r.id=UNHEX(a.cash_key)
 WHERE p.tenant_id=@TENANT;

DELIMITER //
CREATE PROCEDURE requeue(IN kind VARCHAR(24), IN doc VARCHAR(128), IN version_hash CHAR(64), IN p_order VARCHAR(128), IN p_status VARCHAR(32), IN p_amount DECIMAL(24,6))
SQL SECURITY DEFINER
CALL rigour_integration.integration_requeue_audited_dhb_item(@TENANT,@CONNECTOR,kind,doc,version_hash,p_order,p_status,p_amount)//
CREATE PROCEDURE request_refresh()
SQL SECURITY DEFINER
CALL rigour_integration.integration_request_audited_bi_refresh(@TENANT)//
DELIMITER ;
