package com.rigour.analytics.infrastructure.persistence.repository;

import static com.rigour.analytics.infrastructure.persistence.scope.OperatingCitySql.JDBC_REGION_SCOPE;

/** 已结清订单在 Order 认定一次，BI 按已授权的回款人及其历史部门汇总。 */
final class SalesSettlementSql {
    private SalesSettlementSql() {}

    static final String FACTS = """
        settled AS (
          SELECT c.*,d.region_code,d.city_name
            FROM bi_settlement_contribution c
            LEFT JOIN bi_sales_contact_city_dim d ON d.tenant_id=:tenant AND d.department_id=c.department_id
            LEFT JOIN bi_sales_order_fact o ON o.tenant_id=:tenant AND o.order_id=c.order_id
           WHERE c.tenant_id=:tenant AND c.owner_code IS NOT NULL AND UPPER(c.owner_code) NOT IN ('UNKNOWN','MULTI')
             AND (:owner IS NULL OR c.owner_code=:owner)
             AND (:region IS NULL OR d.region_code""" + JDBC_REGION_SCOPE + """
        )    AND (:customerType IS NULL OR o.customer_type_code=:customerType)
             AND (:source IS NULL OR o.source_system_code=:source)
        )
        """;
    static final String READY = """
        EXISTS(SELECT 1 FROM bi_source_snapshot_checkpoint WHERE tenant_id=:tenant
               AND dataset='ORDER_SETTLEMENT_CONTRIBUTION' AND source_version<>'UNINITIALIZED')
        """;
    static final String TOTAL = """
        CASE WHEN MAX(CASE WHEN c.needs_review=1 OR c.refund_at<=:to THEN 1 ELSE 0 END)=1
             THEN NULL ELSE COALESCE(SUM(c.contribution),0) END
        """;
}
