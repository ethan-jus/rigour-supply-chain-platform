WITH activity AS (
 SELECT order_id,amount,entered_at AS receipt_entered_at FROM bi_order_entered_cash
 WHERE tenant_id=:tenant AND entered_at>=:receiptFrom AND entered_at<:until
 UNION ALL
 SELECT order_id,received_delta,NULL AS receipt_entered_at FROM bi_receivable_adjustment
 WHERE tenant_id=:tenant AND event_type='PAYMENT_REVERSAL' AND deleted=0
 AND effective_at>=:receiptFrom AND effective_at<:until
), collected AS (
 SELECT order_id,SUM(amount) net_amount,MAX(receipt_entered_at) last_receipt_entered_at,COUNT(*) activity_count
 FROM activity GROUP BY order_id
)
SELECT m.*,COALESCE(c.net_amount,0) net_amount,c.last_receipt_entered_at,COALESCE(c.activity_count,0) activity_count
 FROM bi_collection_member m JOIN bi_sales_order_fact o ON o.tenant_id=:tenant AND o.order_id=m.order_id
 LEFT JOIN collected c ON c.order_id=m.order_id
 WHERE m.tenant_id=:tenant AND m.recognized_on=:day AND m.order_day BETWEEN :start AND :end
 AND (:owner IS NULL OR o.owner_staff_code=:owner)
 AND (:region IS NULL OR o.region_code /*REGION_SCOPE*/)
 ORDER BY m.opening_amount DESC,m.order_id
