package com.rigour.order.infrastructure.persistence.mapper;

/** 台账和销售薪酬使用相同的结清方式，o 为订单，p 为已核销结清贡献，ret 为退货证据。 */
public final class SettlementSql {
    private SettlementSql() {}

    private static final String RECEIPT = "o.settlement_not_before IS NULL OR p.closing_time>=o.settlement_not_before";
    private static final String VERIFIED_RETURN = """
        ret.review_flag=0 AND ret.return_count=1 AND ret.return_amount=o.settlement_reduction_amount
        AND DATE(CONVERT_TZ(ret.returned_at,'+00:00','+08:00'))=DATE(CONVERT_TZ(p.settled_at,'+00:00','+08:00'))
        """;

    // 保留薪酬核查原文；台账另按稳定编码解析租户字典。
    public static final String METHOD = "CASE WHEN " + RECEIPT + " THEN '正常回款结清'"
            + " WHEN ret.order_id IS NULL THEN '其他调整结清'"
            + " WHEN " + VERIFIED_RETURN + " THEN '退货结清' ELSE '调整结清（退货待核）' END";

    // 只有结清时点已核销的退款红冲与原单调减相符才细分为退款，历史红冲不改变后来收款的分类。
    public static final String REGISTER_CODE = "CASE WHEN " + RECEIPT + " THEN 'RECEIPT' " + """
             WHEN o.settlement_reduction_amount>0
               AND (ret.order_id IS NULL OR (ret.review_flag=0 AND ret.return_count=1
                    AND ret.returned_at<=p.settled_at AND ret.return_amount>=0
                    AND ret.reversed_amount+ret.return_amount=o.settlement_reduction_amount))
               AND o.settlement_reduction_amount-COALESCE(ret.return_amount,0)=(
                   SELECT SUM(rev.reversed_amount) FROM order_dhb_receipt_reversal rev
                    WHERE rev.tenant_id=p.tenant_id COLLATE utf8mb4_general_ci AND rev.order_id=p.order_id
                      AND rev.occurred_at=p.settled_at AND rev.reversed_amount>0
               ) THEN 'REFUND'
             WHEN ret.order_id IS NULL THEN 'ADJUSTMENT'
             """ + " WHEN " + VERIFIED_RETURN + " THEN 'RETURN' ELSE 'REVIEW' END";
}
