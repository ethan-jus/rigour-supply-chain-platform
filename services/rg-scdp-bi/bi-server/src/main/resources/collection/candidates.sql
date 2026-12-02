WITH RECURSIVE cloth AS (
 SELECT category_id FROM bi_product_category_dim WHERE tenant_id=:tenant AND deleted=0 AND category_name='台呢'
 UNION DISTINCT
 SELECT c.category_id FROM bi_product_category_dim c JOIN cloth ON c.parent_id=cloth.category_id
 WHERE c.tenant_id=:tenant AND c.deleted=0
), changes AS (
 SELECT order_id,entered_at event_at,-amount delta FROM bi_order_entered_cash WHERE tenant_id=:tenant
 UNION ALL
 SELECT id,baseline_at,-opening_paid FROM bi_receivable_opening WHERE tenant_id=:tenant
 UNION ALL
 SELECT order_id,effective_at,receivable_delta-received_delta FROM bi_receivable_adjustment
 WHERE tenant_id=:tenant AND deleted=0 AND event_type IN ('CREDIT_NOTE','WRITE_OFF','DEBIT_NOTE','PAYMENT_REVERSAL','CREDIT_REVERSAL')
), balances AS (
 SELECT order_id,SUM(CASE WHEN event_at<:cut THEN delta ELSE 0 END) before_delta,
        SUM(CASE WHEN event_at>=:cut THEN delta ELSE 0 END) after_delta
 FROM changes WHERE event_at<=:now GROUP BY order_id
), candidates AS (
 SELECT o.*,DATE(o.order_date + INTERVAL 8 HOUR) order_day,
        LEAST(o.payable_amount+COALESCE(b.before_delta,0),
          CASE WHEN o.payment_status_code='PAID' THEN -COALESCE(b.after_delta,0)
               ELSE o.payable_amount+COALESCE(b.before_delta,0) END) opening_amount
 FROM bi_sales_order_fact o LEFT JOIN balances b ON o.order_id=b.order_id
 WHERE o.tenant_id=:tenant AND o.order_date<:cut AND o.deleted=0 AND o.payable_amount>0
 AND COALESCE(o.order_status_code,'') NOT IN ('DRAFT','CANCELLED','DELETED')
), line_categories AS (
 SELECT o.order_id,IF(p.product_id IS NULL,l.product_category_id,p.product_category_id) category_id,
        IF(p.product_id IS NULL,l.product_category_name,p.product_category_name) category_name
 FROM candidates o JOIN bi_sales_order_line_fact l ON l.tenant_id=o.tenant_id AND l.order_id=o.order_id AND l.deleted=0
 LEFT JOIN bi_product_dim p ON p.tenant_id=l.tenant_id AND p.product_id=l.product_id
 WHERE o.opening_amount>0
), terms AS (
 SELECT l.order_id,MAX(cloth.category_id IS NOT NULL OR COALESCE(c.category_name,l.category_name)='台呢') has_cloth
 FROM line_categories l LEFT JOIN bi_product_category_dim c ON c.tenant_id=:tenant AND c.category_id=l.category_id AND c.deleted=0
 LEFT JOIN cloth ON cloth.category_id=l.category_id
 WHERE l.category_id IS NOT NULL AND TRIM(COALESCE(c.category_name,l.category_name,''))<>''
 GROUP BY l.order_id
)
SELECT o.order_id,o.order_no,o.customer_name,o.order_day,o.owner_staff_name,o.region_name,
       o.opening_amount,DATEDIFF(:day,o.order_day) age_days,t.has_cloth
FROM candidates o LEFT JOIN terms t ON t.order_id=o.order_id
WHERE o.opening_amount>0 AND NOT EXISTS (
 SELECT 1 FROM bi_collection_member m WHERE m.tenant_id=:tenant AND m.recognized_on=:day AND m.order_id=o.order_id
)
