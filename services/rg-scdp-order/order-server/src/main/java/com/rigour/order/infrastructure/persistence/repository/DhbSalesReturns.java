package com.rigour.order.infrastructure.persistence.repository;

import com.rigour.order.api.v1.model.HistorySyncModels.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 只保存来源事实及关联。已入账的退款、红冲和回款均不在此处改写。 */
final class DhbSalesReturns {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate db;

    DhbSalesReturns(JdbcTemplate db) { this.db = db; }

    /** 原订单或历史绑定可能后到。只重查已有退货凭据，不调用订货宝，也不重放资金。 */
    Intake recheck(String tenant, UUID connector) {
        var rows = db.query("""
                SELECT return_no,status_code,returned_at,version_at,net_amount,items_json
                FROM order_dhb_sales_return WHERE tenant_id=? AND connector_id=?
                  AND review_reason IS NOT NULL AND source_no IS NOT NULL
                  AND status_code IN ('refunded','finished')
                ORDER BY checked_at,return_no LIMIT 50 FOR UPDATE
                """, (rs,n) -> new SalesReturn(connector,rs.getString(1),rs.getString(2),
                rs.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getObject(4,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getBigDecimal(5),List.of(JSON.readValue(rs.getString(6), ReturnItem[].class))),
                tenant,connector.toString());
        int repaired = 0;
        var issues = new ArrayList<String>();
        for (var doc : rows) {
            var result = save(tenant, doc);
            if ("APPLIED".equals(result.state())) repaired++;
            else issues.add(doc.returnNo() + " " + result.reason());
            db.update("UPDATE order_dhb_sales_return SET checked_at=CURRENT_TIMESTAMP(6) "
                    + "WHERE tenant_id=? AND connector_id=? AND return_no=?",tenant,connector.toString(),doc.returnNo());
        }
        return new Intake(repaired > 0 ? "APPLIED" : "UNCHANGED", null,
                rows.isEmpty() ? null : "退货重新关联 " + repaired + " 张，待核 " + issues.size()
                        + " 张 " + String.join("，",issues.stream().limit(5).toList()));
    }

    Intake save(String tenant, SalesReturn doc) {
        if (blank(tenant) || doc == null || doc.connectorId() == null || blank(doc.returnNo()) || blank(doc.status())
                || doc.createdAt() == null || doc.updatedAt() == null || doc.items() == null
                || doc.items().isEmpty() && !"cancelled".equals(doc.status())
                || doc.amount() == null || doc.amount().signum() < 0)
            throw new IllegalArgumentException("退货单缺少单号、状态、金额或业务时间");
        String connector = doc.connectorId().toString();
        var version = LocalDateTime.ofInstant(doc.updatedAt(), ZoneOffset.UTC);
        var created = LocalDateTime.ofInstant(doc.createdAt(), ZoneOffset.UTC);
        String lines = JSON.writeValueAsString(doc.items());
        var old = db.query("""
                SELECT order_id,version_at,returned_at,status_code,net_amount,items_json,review_reason
                FROM order_dhb_sales_return WHERE tenant_id=? AND connector_id=? AND return_no=? FOR UPDATE
                """, (rs, n) -> new Previous(rs.getObject(1, Long.class), rs.getObject(2, LocalDateTime.class),
                rs.getObject(3, LocalDateTime.class), rs.getString(4), rs.getBigDecimal(5),
                rs.getString(6), rs.getString(7)), tenant, connector, doc.returnNo());
        Previous prior = old.isEmpty() ? null : old.getFirst();
        if (prior != null && prior.version().isAfter(version)) return new Intake("UNCHANGED", null, null);
        boolean replay = prior != null && prior.version().equals(version);
        if (replay && (!prior.created().equals(created) || !prior.status().equals(doc.status())
                || prior.amount().compareTo(doc.amount()) != 0
                || !JSON.readTree(prior.lines()).equals(JSON.readTree(lines))))
            throw new IllegalStateException("同一退货单版本内容不一致 " + doc.returnNo());

        var numbers = doc.items().stream().map(ReturnItem::orderNo).distinct().toList();
        String no = numbers.size() == 1 ? numbers.getFirst() : null;
        Long order = blank(no) ? null : match(tenant, connector, no);
        String review = null;
        if (blank(no)) review = "缺原订单号或涉及多张订单，需核对分摊";
        else if (order == null) review = no + " 无唯一有效原单或已人工保护";
        else if (prior != null && prior.order() != null && !prior.order().equals(order)) {
            throw new IllegalStateException("退货原单关联变更，需人工核对 " + no);
        } else if (Set.of("refunded","finished").contains(doc.status())) {
            var validLines = db.queryForList("""
                    SELECT source_line_id FROM order_sales_order_line
                    WHERE tenant_id=? AND order_id=? AND deleted=0 AND source_line_id IS NOT NULL
                    """, String.class, tenant, order);
            BigDecimal total = BigDecimal.ZERO;
            for (var line : doc.items()) {
                if (blank(line.sourceLineId()) || Collections.frequency(validLines, line.sourceLineId()) != 1
                        || line.confirmedQuantity() == null || line.confirmedPrice() == null
                        || line.confirmedQuantity().signum() <= 0 || line.confirmedPrice().signum() < 0) {
                    review = no + " 原商品行不唯一、缺失或确认数量单价异常";
                    break;
                }
                total = total.add(line.confirmedQuantity().multiply(line.confirmedPrice()));
            }
            if (review == null && total.compareTo(doc.amount()) != 0) review = no + " 确认商品金额与退货金额不一致";
        }
        if (replay && Objects.equals(prior.order(), order) && Objects.equals(prior.reason(), review))
            return new Intake(review == null ? "UNCHANGED" : "REVIEW", null, review);
        if (prior == null) {
            db.update("""
                    INSERT INTO order_dhb_sales_return
                    (tenant_id,connector_id,return_no,source_no,order_id,status_code,returned_at,
                     version_at,net_amount,items_json,review_reason) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    """, tenant,connector,doc.returnNo(),no,order,doc.status(),created,version,doc.amount(),lines,review);
        } else {
            db.update("""
                    UPDATE order_dhb_sales_return SET source_no=?,order_id=?,status_code=?,returned_at=?,
                    version_at=?,net_amount=?,items_json=?,review_reason=?
                    WHERE tenant_id=? AND connector_id=? AND return_no=?
                    """, no,order,doc.status(),created,version,doc.amount(),lines,review,tenant,connector,doc.returnNo());
        }
        return new Intake(review == null ? "APPLIED" : "REVIEW", null, review);
    }

    private Long match(String tenant, String connector, String no) {
        var ids = db.queryForList("""
                SELECT o.id FROM order_sync_source s
                LEFT JOIN order_history_member m ON m.tenant_id=s.tenant_id AND m.group_id=s.group_id
                JOIN order_sales_order o ON o.tenant_id=? AND o.customer_id=s.customer_id AND o.deleted=0
                  AND o.order_status_code IN ('SUBMITTED','COMPLETED')
                  AND ((s.state='NEW' AND s.group_id IS NULL AND o.source_system_code='DINGHUOBAO'
                    AND o.source_order_no=?) OR (s.state='BOUND' AND o.id=m.order_id
                    AND (SELECT COUNT(*) FROM order_sync_source b WHERE b.tenant_id=s.tenant_id
                         AND b.group_id=s.group_id)=1))
                WHERE s.tenant_id=? AND s.connector_id=? AND s.source_no=?
                  AND NOT EXISTS (SELECT 1 FROM order_manual_sync_protection p WHERE p.tenant_id=?
                      AND p.connector_id=? AND (p.source_no=? OR (p.order_id=o.id AND p.source_no NOT LIKE 'FR.%')))
                """, Long.class,tenant,no,tenant,connector,no,tenant,connector,no);
        return ids.size()==1 ? ids.getFirst() : null;
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private record Previous(Long order, LocalDateTime version, LocalDateTime created, String status,
                            BigDecimal amount, String lines, String reason) {}
}
