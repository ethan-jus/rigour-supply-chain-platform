-- Audit may only replay an already applied, unchanged, automatically managed work item.
DELIMITER //
CREATE PROCEDURE IF NOT EXISTS integration_requeue_audited_dhb_item(
 IN p_tenant CHAR(36), IN p_connector CHAR(36), IN kind VARCHAR(24), IN doc VARCHAR(128), IN version_hash CHAR(64), IN p_order VARCHAR(128), IN p_status VARCHAR(32), IN p_amount DECIMAL(24,6))
SQL SECURITY INVOKER
BEGIN
 UPDATE integration_dhb_incremental_work w
 SET w.applied=0,w.retry_at=UTC_TIMESTAMP(6)
 WHERE w.tenant_id=p_tenant AND w.connector_id=p_connector
 AND w.object_type=kind AND kind IN ('SALES_ORDER','RECEIPT') AND w.source_id=doc
 AND JSON_UNQUOTE(w.payload->'$.orderNumber')=p_order
 AND (kind='SALES_ORDER' OR (JSON_UNQUOTE(w.payload->'$.status')=p_status AND CAST(JSON_UNQUOTE(w.payload->'$.amount') AS DECIMAL(24,6))=p_amount))
 AND w.fingerprint=version_hash AND w.retry_policy='AUTO' AND w.applied=1
 AND NOT EXISTS(SELECT 1 FROM integration_manual_resolution m WHERE m.tenant_id=UUID_TO_BIN(p_tenant)
 AND m.connector_id=UUID_TO_BIN(p_connector) AND m.status='ACTIVE' AND m.source_id=doc);
 SELECT ROW_COUNT() AS queued;
END//

CREATE PROCEDURE IF NOT EXISTS integration_request_audited_bi_refresh(IN p_tenant CHAR(36))
SQL SECURITY INVOKER
BEGIN
 UPDATE integration_sync_schedule SET next_run_at=UTC_TIMESTAMP(6)
 WHERE tenant_id=p_tenant AND scope_key='BI_REFRESH' AND enabled=1
 AND running_job_id IS NULL AND next_run_at>UTC_TIMESTAMP(6);
 SELECT ROW_COUNT() AS queued;
END//
DELIMITER ;
