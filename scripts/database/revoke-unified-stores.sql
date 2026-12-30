-- 执行器传入 @tenant、@batch、@operator 后运行。校验通过再显式 COMMIT，任一异常必须整批 ROLLBACK。
USE rigour_crm;
SET SESSION innodb_lock_wait_timeout=5;
SET @t=CAST(@tenant AS BINARY);
SET @m=CONVERT(@tenant USING utf8mb4) COLLATE utf8mb4_general_ci;
SET @batch=CONVERT(@batch USING utf8mb4) COLLATE utf8mb4_general_ci;
CREATE TEMPORARY TABLE undo_guard (
    stage VARCHAR(64) PRIMARY KEY, ok TINYINT NOT NULL CHECK(ok=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
START TRANSACTION;
SELECT COUNT(*),SUM(JSON_LENGTH(c.before_value,'$.orders')) INTO @n,@orders
 FROM crm_source_store_link l JOIN crm_source_store_change c ON c.tenant_id=l.tenant_id AND c.link_id=l.id AND c.revision=1
 WHERE l.tenant_id=@m AND l.run_id=@batch AND l.match_source_id IS NULL FOR UPDATE;
INSERT INTO undo_guard VALUES ('valid batch',@n BETWEEN 1 AND 100 AND IS_UUID(@tenant)
 AND IS_UUID(@batch) AND CHAR_LENGTH(@operator) BETWEEN 1 AND 36);
INSERT INTO undo_guard SELECT 'unchanged links',COUNT(*)=@n
 FROM crm_source_store_link l JOIN rigour_order.order_customer_store_link k ON k.tenant_id=l.tenant_id
 AND k.link_id=l.id AND k.batch_id=l.run_id AND k.customer_id=l.customer_id AND k.store_id=l.store_id
 WHERE l.tenant_id=@m AND l.run_id=@batch AND l.status='ACTIVE' AND l.revision=1 AND k.status='ACTIVE';
SELECT COUNT(*) INTO @current_count FROM rigour_order.order_sales_order o
 JOIN rigour_order.order_customer_store_link k ON k.tenant_id=@m AND k.link_id=o.store_link_id
 WHERE o.tenant_id=@t AND k.batch_id=@batch FOR UPDATE;
INSERT INTO undo_guard VALUES ('no later orders',@current_count=@orders);
UPDATE rigour_order.order_sales_order o
 JOIN rigour_order.order_customer_store_link k ON k.tenant_id=@m AND k.link_id=o.store_link_id AND k.batch_id=@batch
 JOIN crm_source_store_change c ON c.tenant_id=k.tenant_id AND c.link_id=k.link_id AND c.revision=1
 JOIN JSON_TABLE(c.before_value,'$.orders[*]' COLUMNS (oid BIGINT PATH '$.id', rev INT PATH '$.revision',
   stamp VARCHAR(26) PATH '$.updated')) saved ON saved.oid=o.id
 SET o.store_id=NULL,o.store_name_snapshot=NULL,o.store_link_id=NULL,o.updated_time=o.updated_time
 WHERE o.tenant_id=@t AND o.store_id=k.store_id AND o.customer_id=k.customer_id AND o.revision=saved.rev
 AND BINARY o.store_name_snapshot=BINARY k.store_name AND o.updated_time=CAST(saved.stamp AS DATETIME(6))
 AND o.store_request_id IS NULL AND o.ownership_id IS NULL AND o.store_submission_status IS NULL AND o.crm_fact_revision=0;
SET @changed=ROW_COUNT();
INSERT INTO undo_guard VALUES ('original orders only',@changed=@orders);
UPDATE rigour_order.order_customer_store_link SET status='REVOKED' WHERE tenant_id=@m AND batch_id=@batch AND status='ACTIVE';
SET @projected=ROW_COUNT();
INSERT INTO undo_guard VALUES ('order projection',@projected=@n);
UPDATE crm_source_store_link SET status='REVOKED',revision=2,revoked_by=@operator,revoked_at=UTC_TIMESTAMP(6),
 revoke_reason='按原批次撤回门店替换' WHERE tenant_id=@m AND run_id=@batch AND revision=1 AND status='ACTIVE' AND match_source_id IS NULL;
SET @revoked=ROW_COUNT();
INSERT INTO undo_guard VALUES ('revoke links',@revoked=@n);
INSERT INTO crm_source_store_change(tenant_id,link_id,revision,before_value,after_value,actor_id,reason,occurred_at)
 SELECT l.tenant_id,l.id,2,c.after_value,JSON_OBJECT('batch',@batch,'status','REVOKED'),@operator,l.revoke_reason,l.revoked_at
 FROM crm_source_store_link l JOIN crm_source_store_change c ON c.tenant_id=l.tenant_id AND c.link_id=l.id AND c.revision=1
 WHERE l.tenant_id=@m AND l.run_id=@batch AND l.match_source_id IS NULL AND l.status='REVOKED';
SELECT JSON_ARRAY('reversed',@batch,@revoked,@changed);
