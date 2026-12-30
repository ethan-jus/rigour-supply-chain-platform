package com.rigour.analytics.infrastructure.persistence.repository;

import com.rigour.analytics.application.port.out.StoreLinkBasis;
import com.rigour.merchant.api.v1.model.SourceLink.*;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcStoreLinkBasis implements StoreLinkBasis {
    private final NamedParameterJdbcTemplate db;
    public JdbcStoreLinkBasis(NamedParameterJdbcTemplate db) { this.db = db; }

    @Transactional(readOnly = true)
    public Basis read(String tenant, FactIds ids) {
        return new Basis(facts(tenant, ids.orders(), """
                SELECT order_id,department_basis,payable_amount,owner_staff_code
                FROM bi_sales_order_fact WHERE tenant_id=:tenant AND deleted=0 AND order_id IN (:ids)
                """), facts(tenant, ids.payments(), """
                SELECT payment_id,department_basis,paid_amount,owner_staff_code
                FROM bi_sales_payment_fact WHERE tenant_id=:tenant AND deleted=0 AND payment_id IN (:ids)
                """));
    }

    private List<Fact> facts(String tenant, List<Long> ids, String sql) {
        if (ids.isEmpty()) return List.of();
        return db.query(sql,Map.of("tenant",tenant,"ids",ids),
                (r,i) -> new Fact(r.getLong(1),r.getString(2),r.getBigDecimal(3),r.getString(4)));
    }
}
