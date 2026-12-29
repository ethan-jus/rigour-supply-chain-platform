-- 仅记录已逐行核实的单价先取整差异。保留退货原额、调减前价格和原始版本，不改应收与资金流水。
CREATE TABLE order_dhb_return_rounding_proof (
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
    exact_unit_price DECIMAL(18,6) NOT NULL,
    payment_id BIGINT NOT NULL,
    receipt_no VARCHAR(128) NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    recorded_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,connector_id,return_no),
    CONSTRAINT ck_return_units CHECK (original_units>returned_units AND returned_units>0 AND exact_unit_price>0),
    CONSTRAINT ck_return_gross CHECK (source_amount=ROUND(exact_unit_price,2)*returned_units)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE OR REPLACE VIEW order_dhb_source_return_totals_v AS
SELECT r.tenant_id,r.order_id,
       GROUP_CONCAT(DISTINCT r.return_no ORDER BY r.return_no) AS return_nos,
       COUNT(*) AS return_count,
       SUM(r.net_amount) AS return_amount,
       MAX(r.returned_at) AS returned_at,
       MAX(CASE WHEN r.review_reason IS NOT NULL THEN 1 ELSE 0 END) AS review_flag,
       MAX(v.reversal_nos) AS reversal_nos,MAX(v.reversed_amount) AS reversed_amount,
       GROUP_CONCAT(DISTINCT f.refund_nos ORDER BY f.refund_nos) AS refund_nos
FROM order_dhb_sales_return r
LEFT JOIN (
 SELECT tenant_id,connector_id,source_no,order_id,
        GROUP_CONCAT(DISTINCT reversal_no ORDER BY reversal_no) AS reversal_nos,
        SUM(reversed_amount) AS reversed_amount
 FROM order_dhb_receipt_reversal GROUP BY tenant_id,connector_id,source_no,order_id
) v ON v.tenant_id=r.tenant_id AND v.connector_id=r.connector_id
   AND v.source_no=r.source_no AND v.order_id=r.order_id
LEFT JOIN (
 SELECT tenant_id COLLATE utf8mb4_general_ci AS tenant_key,
        connector_id COLLATE utf8mb4_general_ci AS connector_key,
        source_order_no COLLATE utf8mb4_general_ci AS source_key,
        GROUP_CONCAT(DISTINCT source_document_no ORDER BY source_document_no) AS refund_nos
 FROM order_fund_document
 WHERE deleted=0 AND source_system_code='DINGHUOBAO' AND direction_code='PAYMENT'
   AND business_type_code='CUSTOMER_REFUND' AND document_status_code='CONFIRMED'
 GROUP BY tenant_key,connector_key,source_key
) f ON f.tenant_key=r.tenant_id AND f.connector_key=r.connector_id AND f.source_key=r.source_no
WHERE r.order_id IS NOT NULL AND r.status_code IN ('refunded','finished')
GROUP BY r.tenant_id,r.order_id;

-- 仅当来源、原单调减、收款和逐行复算仍一致时，才以订单精度核对结清。
-- 单据有改版、新退货、红冲或退款时自动回到原规则。此视图只供结清比对使用。
CREATE OR REPLACE VIEW order_dhb_matched_rounding_v AS
SELECT r.tenant_id,r.connector_id,r.order_id,r.return_no,
       o.settlement_reduction_amount AS comparable_amount
FROM order_dhb_return_rounding_proof a
JOIN order_dhb_sales_return r ON r.tenant_id=a.tenant_id AND r.connector_id=a.connector_id
    AND r.return_no=a.return_no AND r.order_id=a.order_id AND r.source_no=a.source_no
    AND r.status_code='refunded' AND r.review_reason IS NULL AND r.version_at=a.version_at
    AND r.net_amount=a.source_amount AND SHA2(CAST(r.items_json AS CHAR CHARACTER SET utf8mb4),256)=a.items_digest
JOIN order_sales_order o ON o.id=a.order_id AND o.tenant_id COLLATE utf8mb4_general_ci=a.tenant_id
    AND o.deleted=0 AND o.payment_status_code='PAID' AND o.paid_amount=o.payable_amount
    AND o.settlement_not_before=a.adjusted_at AND r.returned_at<=a.adjusted_at
JOIN order_payment_record p ON p.id=a.payment_id AND p.tenant_id=o.tenant_id AND p.order_id=o.id
    AND p.source_document_no COLLATE utf8mb4_general_ci=a.receipt_no AND p.deleted=0
    AND p.payment_status_code='CHECKED' AND p.paid_amount=o.payable_amount
WHERE o.payable_amount=ROUND((a.original_units-a.returned_units)*a.exact_unit_price,2)
    AND o.payable_amount+o.settlement_reduction_amount=ROUND(a.original_units*a.exact_unit_price,2)
    AND o.settlement_reduction_amount<>r.net_amount;

-- return_amount 是工资查询使用的可比金额。source_return_amount 始终是订货宝原始退货额。
CREATE OR REPLACE VIEW order_dhb_return_evidence_v AS
SELECT t.tenant_id,t.order_id,t.return_nos,t.return_count,
       COALESCE(m.comparable_amount,t.return_amount) AS return_amount,
       t.returned_at,t.review_flag,t.reversal_nos,t.reversed_amount,t.refund_nos,
       t.return_amount AS source_return_amount,
       CASE WHEN m.order_id IS NULL THEN 0 ELSE 1 END AS rounding_verified
FROM order_dhb_source_return_totals_v t
LEFT JOIN order_dhb_matched_rounding_v m ON m.tenant_id=t.tenant_id AND m.order_id=t.order_id
    AND m.return_no=t.return_nos AND t.return_count=1 AND t.review_flag=0
    AND t.reversal_nos IS NULL AND t.refund_nos IS NULL;
