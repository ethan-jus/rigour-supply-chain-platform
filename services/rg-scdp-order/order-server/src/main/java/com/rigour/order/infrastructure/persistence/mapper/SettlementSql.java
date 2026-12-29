package com.rigour.order.infrastructure.persistence.mapper;

/** 台账和销售薪酬使用相同的结清方式，o 为订单，p 为已核销结清贡献，ret 为退货证据。 */
public final class SettlementSql {
    private SettlementSql() {}

    public static final String METHOD = """
        CASE WHEN o.settlement_not_before IS NULL OR p.closing_time>=o.settlement_not_before THEN '正常回款结清'
            WHEN ret.order_id IS NULL THEN '其他调整结清'
            WHEN ret.review_flag=0 AND ret.return_count=1 AND ret.return_amount=o.settlement_reduction_amount
              AND DATE(CONVERT_TZ(ret.returned_at,'+00:00','+08:00'))=DATE(CONVERT_TZ(p.settled_at,'+00:00','+08:00'))
              THEN '退货结清'
            ELSE '调整结清（退货待核）' END
        """;
}
