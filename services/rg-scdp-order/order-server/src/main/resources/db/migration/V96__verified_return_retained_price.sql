-- 已单独核实的留货计价。只用于展示、核对结清方式，不生成任何收付款或折扣。
-- 单价取整仍走原精度证明。此处须有逐单证据，不能以金额相近或订单已付代替。
CREATE TABLE order_dhb_return_price_proof (
    tenant_id VARCHAR(64) NOT NULL,
    connector_id CHAR(36) NOT NULL,
    return_no VARCHAR(128) NOT NULL,
    order_id BIGINT NOT NULL,
    source_no VARCHAR(128) NOT NULL,
    version_at DATETIME(6) NOT NULL,
    items_digest CHAR(64) NOT NULL,
    adjusted_at DATETIME(6) NOT NULL,
    source_amount DECIMAL(24,6) NOT NULL,
    original_units DECIMAL(18,6) NOT NULL,
    returned_units DECIMAL(18,6) NOT NULL,
    original_amount DECIMAL(24,6) NOT NULL,
    retained_amount DECIMAL(24,6) NOT NULL,
    payment_id BIGINT NOT NULL,
    receipt_no VARCHAR(128) NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    pricing_evidence VARCHAR(512) NOT NULL,
    recorded_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,connector_id,return_no),
    UNIQUE KEY uk_return_price_order (tenant_id,order_id),
    CONSTRAINT ck_price_proof CHECK (original_units>returned_units AND returned_units>0
        AND original_amount>retained_amount AND retained_amount>0 AND source_amount>0
        AND CHAR_LENGTH(TRIM(pricing_evidence))>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE OR REPLACE VIEW order_dhb_matched_price_v AS
SELECT a.tenant_id,a.order_id,a.return_no,a.original_amount-a.retained_amount AS comparable_amount
FROM order_dhb_return_price_proof a
JOIN order_dhb_sales_return r ON r.tenant_id=a.tenant_id AND r.connector_id=a.connector_id
    AND r.return_no=a.return_no AND r.source_no=a.source_no AND r.order_id=a.order_id
    AND r.status_code='refunded' AND r.review_reason IS NULL AND r.version_at=a.version_at
    AND r.net_amount=a.source_amount AND SHA2(CAST(r.items_json AS CHAR CHARACTER SET utf8mb4),256)=a.items_digest
JOIN order_sales_order o ON o.id=a.order_id AND o.tenant_id COLLATE utf8mb4_general_ci=a.tenant_id
    AND o.deleted=0 AND o.payment_status_code='PAID' AND o.paid_amount=o.payable_amount
    AND o.payable_amount=a.retained_amount AND o.settlement_not_before=a.adjusted_at
    AND o.settlement_reduction_amount=a.original_amount-a.retained_amount AND r.returned_at<=a.adjusted_at
JOIN order_payment_record p ON p.id=a.payment_id AND p.tenant_id=o.tenant_id AND p.order_id=o.id
    AND p.connector_id COLLATE utf8mb4_general_ci=a.connector_id
    AND p.source_document_no COLLATE utf8mb4_general_ci=a.receipt_no AND p.deleted=0
    AND p.payment_status_code='CHECKED' AND p.paid_amount=a.retained_amount AND p.payment_time<=a.adjusted_at
WHERE NOT EXISTS (SELECT 1 FROM order_payment_record other WHERE other.tenant_id=o.tenant_id
    AND other.order_id=o.id AND other.id<>p.id AND other.deleted=0
    AND other.payment_status_code IN ('RECEIVED','CHECKED') AND other.paid_amount>0)
    AND NOT EXISTS (SELECT 1 FROM order_dhb_receipt_reversal rev
        WHERE rev.tenant_id=a.tenant_id AND rev.order_id=a.order_id)
    AND NOT EXISTS (SELECT 1 FROM order_fund_document f WHERE f.tenant_id=o.tenant_id
        AND f.deleted=0 AND f.source_system_code='DINGHUOBAO' AND f.direction_code='PAYMENT'
        AND f.business_type_code='CUSTOMER_REFUND' AND f.document_status_code='CONFIRMED'
        AND (f.related_order_id=a.order_id OR f.source_order_no COLLATE utf8mb4_general_ci IN (a.source_no,a.return_no)))
    AND NOT EXISTS (SELECT 1 FROM order_refund_record fr WHERE fr.tenant_id=o.tenant_id
        AND fr.order_id=o.id AND fr.deleted=0 AND fr.refund_status_code='CONFIRMED');

-- 新退货、退款、红冲及凭证变更会使证明失效。原始退货金额始终保留。
CREATE OR REPLACE VIEW order_dhb_return_evidence_v AS
SELECT t.tenant_id,t.order_id,t.return_nos,t.return_count,
       COALESCE(m.comparable_amount,a.comparable_amount,t.return_amount) AS return_amount,
       t.returned_at,t.review_flag,t.reversal_nos,t.reversed_amount,t.refund_nos,
       t.return_amount AS source_return_amount,
       CASE WHEN m.order_id IS NULL THEN 0 ELSE 1 END AS rounding_verified,
       CASE WHEN a.order_id IS NULL THEN 0 ELSE 1 END AS price_verified
FROM order_dhb_source_return_totals_v t
LEFT JOIN order_dhb_matched_rounding_v m ON m.tenant_id=t.tenant_id AND m.order_id=t.order_id
    AND m.return_no=t.return_nos AND t.return_count=1 AND t.review_flag=0
    AND t.reversal_nos IS NULL AND t.refund_nos IS NULL
LEFT JOIN order_dhb_matched_price_v a ON a.tenant_id=t.tenant_id AND a.order_id=t.order_id
    AND a.return_no=t.return_nos AND t.return_count=1 AND t.review_flag=0
    AND t.reversal_nos IS NULL AND t.refund_nos IS NULL AND m.order_id IS NULL;
