-- 金额调减只能从来源实际生效时间起参与结清，回款、分摊和归属仍沿用原始凭证。
ALTER TABLE order_sales_order
    ADD COLUMN settlement_not_before DATETIME(6) NULL COMMENT '未结清期间应收调减生效时间下限 UTC';

CREATE OR REPLACE VIEW order_sales_settlement_contribution_v AS
WITH running AS (
 SELECT o.tenant_id,o.id AS order_id,o.payable_amount,p.id,p.payment_time,p.paid_amount,
        CASE WHEN p.payment_owner_evidence IS NOT NULL THEN NULLIF(TRIM(p.payment_owner_code),'') END AS owner_code,
        p.payment_owner_name AS owner_name,p.payment_owner_department_id AS department_id,
        SUM(p.paid_amount) OVER (PARTITION BY p.tenant_id,p.order_id ORDER BY p.payment_time,p.id
                                ROWS UNBOUNDED PRECEDING) AS received
 FROM order_sales_order o JOIN order_payment_record p ON p.tenant_id=o.tenant_id AND p.order_id=o.id
 WHERE o.deleted=0 AND o.order_status_code IN ('SUBMITTED','COMPLETED') AND o.payment_status_code='PAID'
   AND o.payable_amount>0 AND p.deleted=0 AND p.payment_status_code IN ('RECEIVED','CHECKED')
   AND p.paid_amount>0 AND p.payment_time IS NOT NULL
), balances AS (
 SELECT r.*,r.received-COALESCE((SELECT SUM(f.refund_amount) FROM order_refund_record f
   WHERE f.tenant_id=r.tenant_id AND f.order_id=r.order_id AND f.deleted=0 AND f.refund_status_code='CONFIRMED'
     AND f.refund_time<=r.payment_time),0) AS balance_paid
 FROM running r
), settlements AS (
 SELECT tenant_id,order_id,
        COALESCE(MIN(CASE WHEN balance_paid>=payable_amount THEN payment_time END),MAX(payment_time)) AS settled_at,
        MAX(CASE WHEN balance_paid>=payable_amount THEN 1 ELSE 0 END) AS complete_receipts
 FROM balances GROUP BY tenant_id,order_id
)
SELECT r.id,r.tenant_id,r.order_id,r.owner_code,r.owner_name,r.department_id,
       GREATEST(s.settled_at,COALESCE(o.settlement_not_before,s.settled_at)) AS settled_at,
       LEAST(r.paid_amount,GREATEST(r.payable_amount-(r.received-r.paid_amount),0)) AS contribution,
       CASE WHEN s.complete_receipts=0 OR COALESCE(o.data_quality_status_code,'')<>'COMPLETE'
                  OR EXISTS (SELECT 1 FROM order_attribution_snapshot a WHERE a.tenant_id=r.tenant_id
                             AND a.order_id=r.order_id AND a.state<>'FROZEN') THEN 1 ELSE 0 END AS needs_review,
       (SELECT MIN(f.refund_time) FROM order_refund_record f WHERE f.tenant_id=r.tenant_id
         AND f.order_id=r.order_id AND f.deleted=0 AND f.refund_status_code='CONFIRMED' AND f.refund_amount>0) AS refund_at
FROM running r JOIN settlements s ON s.tenant_id=r.tenant_id AND s.order_id=r.order_id
JOIN order_sales_order o ON o.tenant_id=r.tenant_id AND o.id=r.order_id
WHERE r.payment_time<=s.settled_at AND r.received-r.paid_amount<r.payable_amount;
