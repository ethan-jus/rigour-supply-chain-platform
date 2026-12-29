-- 退货是订单净应收变更的依据。资金和红冲仍由原账本入账，不生成第二笔退款。
ALTER TABLE order_sales_order ADD COLUMN settlement_reduction_amount DECIMAL(24,6) NULL;

CREATE TABLE order_dhb_sales_return (
 tenant_id VARCHAR(64) NOT NULL,
 connector_id CHAR(36) NOT NULL,
 return_no VARCHAR(128) NOT NULL,
 source_no VARCHAR(128),
 order_id BIGINT,
 status_code VARCHAR(48) NOT NULL,
 returned_at DATETIME(6) NOT NULL,
 version_at DATETIME(6) NOT NULL,
 net_amount DECIMAL(24,6) NOT NULL,
 items_json JSON NOT NULL,
 checked_at DATETIME(6) NULL,
 review_reason VARCHAR(512),
 PRIMARY KEY (tenant_id,connector_id,return_no),
 KEY ix_return_order (tenant_id,order_id,returned_at),
 KEY ix_return_source (tenant_id,connector_id,source_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 同一订单只产生一行退货依据。按原单聚合已核销红冲，禁止与退货明细笛卡尔相乘。
CREATE OR REPLACE VIEW order_dhb_return_evidence_v AS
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
