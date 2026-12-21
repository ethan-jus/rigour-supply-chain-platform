-- 仅净额进入到账视图。排除全额红冲，不改变其他收款、独立退款与预收款。
CREATE OR REPLACE VIEW order_cash_receipt_v AS
SELECT UNHEX(MD5(CONCAT('sync:',r.connector_id,':',r.receipt_no))) id,r.tenant_id COLLATE utf8mb4_general_ci tenant_id,r.receipt_no COLLATE utf8mb4_general_ci reference_no,
       r.customer_id,r.occurred_at cash_at,r.amount-COALESCE(z.reversed,0) AS amount,'RECEIPT' kind,
       IF(r.pending_payload IS NULL AND (r.source_status='CONFIRMED' OR r.confirmed_at IS NOT NULL OR x.checked_total=r.amount),1,0) verified,
       x.channel COLLATE utf8mb4_general_ci channel,x.payee COLLATE utf8mb4_general_ci payee,r.employee_code COLLATE utf8mb4_general_ci owner_code,COALESCE(r.confirmed_at,x.verified_at) verified_at
FROM order_sync_receipt r LEFT JOIN (
  SELECT tenant_id,cash_key,SUM(IF(verified=1,amount,0)) checked_total,MAX(verified_at) verified_at,
   IF(COUNT(DISTINCT channel)=1,MIN(channel),NULL) channel,IF(COUNT(DISTINCT payee)=1,MIN(payee),NULL) payee
  FROM order_cash_application_v WHERE has_source=1 GROUP BY tenant_id,cash_key) x
 ON x.tenant_id COLLATE utf8mb4_general_ci=r.tenant_id AND x.cash_key COLLATE utf8mb4_general_ci=MD5(CONCAT('sync:',r.connector_id,':',r.receipt_no))
LEFT JOIN (
  SELECT tenant_id,connector_id,receipt_no,MAX(gross_amount) gross,SUM(reversed_amount) reversed
  FROM order_dhb_receipt_reversal GROUP BY tenant_id,connector_id,receipt_no
) z ON z.tenant_id=r.tenant_id COLLATE utf8mb4_general_ci AND z.connector_id=r.connector_id COLLATE utf8mb4_general_ci
 AND z.receipt_no=r.receipt_no COLLATE utf8mb4_general_ci AND z.gross=r.amount
WHERE r.amount>COALESCE(z.reversed,0) AND r.source_status IN ('RECEIVED','CONFIRMED') AND r.state<>'CANCELLED' AND r.occurred_at IS NOT NULL AND r.amount>0
 AND NOT EXISTS (
   SELECT 1 FROM order_fund_document f
   WHERE f.tenant_id COLLATE utf8mb4_general_ci=r.tenant_id
     AND f.connector_id COLLATE utf8mb4_general_ci=r.connector_id
     AND f.source_document_no COLLATE utf8mb4_general_ci=r.receipt_no
     AND f.source_system_code='DINGHUOBAO' AND f.direction_code='RECEIPT'
     AND f.business_type_code='REVERSAL'
 )
UNION ALL
SELECT UNHEX(a.cash_key),a.tenant_id,MIN(a.reference_no COLLATE utf8mb4_general_ci),IF(COUNT(DISTINCT a.customer_id)=1,MIN(a.customer_id),NULL),
       MIN(a.cash_at),SUM(a.amount),'RECEIPT',
       IF(MIN(a.verified)=1 AND (COUNT(*)=1 OR (COUNT(DISTINCT a.voucher_amount)=1 AND MAX(a.voucher_amount)=SUM(a.amount))),1,0),
       IF(COUNT(DISTINCT a.channel)=1,MIN(a.channel),NULL),IF(COUNT(DISTINCT a.payee)=1,MIN(a.payee),NULL),
       IF(COUNT(DISTINCT a.owner_code)=1,MIN(a.owner_code),NULL),MAX(a.verified_at)
FROM order_cash_application_v a WHERE a.has_source=0 GROUP BY a.tenant_id,a.cash_key
UNION ALL
SELECT UNHEX(MD5(CONCAT('refund:',r.id))),r.tenant_id,r.refund_no,r.customer_id,r.refund_time,r.refund_amount,'REFUND',1,
       r.refund_method_code,NULL,r.refund_staff_code,NULL
FROM order_refund_record r WHERE r.deleted=0 AND r.refund_status_code='CONFIRMED' AND r.refund_amount>0
UNION ALL
SELECT UNHEX(cash_key),tenant_id,reference_no,customer_id,cash_at,amount,'RECEIPT',1,channel,payee,owner_code,verified_at FROM order_cash_advance_v;
