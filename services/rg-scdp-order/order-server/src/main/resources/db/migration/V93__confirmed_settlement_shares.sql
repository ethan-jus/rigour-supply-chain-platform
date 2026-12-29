-- 到账仍保留待确认凭证。业绩按已核销收款首次收齐的时点，按凭证贡献归属。
CREATE OR REPLACE VIEW order_sales_settlement_contribution_v AS
WITH running AS (
 SELECT o.tenant_id,o.id AS order_id,o.payable_amount,o.settlement_not_before,o.data_quality_status_code,
        p.id,p.payment_no,p.actual_cash_at,GREATEST(p.allocation_effective_at,p.actual_cash_at) AS payment_time,
        p.paid_amount,p.payment_owner_code AS raw_owner_code,
        NULLIF(TRIM(p.payment_owner_evidence),'') AS owner_evidence,
        CASE WHEN NULLIF(TRIM(p.payment_owner_evidence),'') IS NOT NULL
             THEN NULLIF(TRIM(p.payment_owner_code),'') END AS owner_code,
        p.payment_owner_name AS owner_name,p.payment_owner_department_id AS department_id,
        ROW_NUMBER() OVER (PARTITION BY p.tenant_id,p.order_id
            ORDER BY GREATEST(p.allocation_effective_at,p.actual_cash_at),p.id) AS seq,
        SUM(p.paid_amount) OVER (PARTITION BY p.tenant_id,p.order_id
            ORDER BY GREATEST(p.allocation_effective_at,p.actual_cash_at),p.id ROWS UNBOUNDED PRECEDING) AS received
 FROM order_sales_order o JOIN order_verified_payment_v p ON p.tenant_id=o.tenant_id AND p.order_id=o.id
 WHERE o.deleted=0 AND o.order_status_code IN ('SUBMITTED','COMPLETED') AND o.payment_status_code='PAID'
   AND o.payable_amount>0 AND p.deleted=0 AND p.payment_status_code='CHECKED'
   AND p.paid_amount>0 AND p.allocation_effective_at IS NOT NULL AND p.actual_cash_at IS NOT NULL
), balances AS (
 SELECT r.*,r.received-COALESCE((SELECT SUM(f.refund_amount) FROM order_refund_record f
   WHERE f.tenant_id=r.tenant_id AND f.order_id=r.order_id AND f.deleted=0 AND f.refund_status_code='CONFIRMED'
     AND f.refund_time<=r.payment_time),0) AS balance_paid
 FROM running r
), marked AS (
 SELECT b.*,MIN(CASE WHEN balance_paid>=payable_amount THEN seq END)
     OVER(PARTITION BY tenant_id,order_id) AS closing_seq
 FROM balances b
), credited AS (
 SELECT m.*,MAX(payment_time) OVER(PARTITION BY tenant_id,order_id) AS closing_time,
        MAX(received) OVER(PARTITION BY tenant_id,order_id) AS verified_total,
        MAX(CASE WHEN owner_code IS NULL THEN 1 ELSE 0 END) OVER(PARTITION BY tenant_id,order_id) AS owner_pending
 FROM marked m WHERE seq<=closing_seq
)
SELECT r.id,r.tenant_id,r.order_id,r.owner_code,r.owner_name,r.department_id,
       GREATEST(r.closing_time,COALESCE(r.settlement_not_before,r.closing_time)) AS settled_at,
       LEAST(r.paid_amount,GREATEST(r.payable_amount-(r.received-r.paid_amount),0)) AS contribution,
       CASE WHEN r.owner_pending=1 OR COALESCE(r.data_quality_status_code,'')<>'COMPLETE'
                  OR EXISTS (SELECT 1 FROM order_attribution_snapshot a WHERE a.tenant_id=r.tenant_id
                             AND a.order_id=r.order_id AND a.state<>'FROZEN') THEN 1 ELSE 0 END AS needs_review,
       (SELECT MIN(f.refund_time) FROM order_refund_record f WHERE f.tenant_id=r.tenant_id
         AND f.order_id=r.order_id AND f.deleted=0 AND f.refund_status_code='CONFIRMED' AND f.refund_amount>0) AS refund_at,
       r.payment_no,r.raw_owner_code,r.owner_evidence,r.actual_cash_at,r.closing_time,r.verified_total,r.owner_pending,r.seq
FROM credited r;
