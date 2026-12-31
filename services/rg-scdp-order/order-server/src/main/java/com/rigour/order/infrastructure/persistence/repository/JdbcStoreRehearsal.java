package com.rigour.order.infrastructure.persistence.repository;

import com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.order.application.port.out.StoreRehearsal;
import com.rigour.order.application.service.sales.RegisterPage;
import com.rigour.shared.context.AuthorizationContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class JdbcStoreRehearsal implements StoreRehearsal {
    private static final String FROM = """
            FROM order_sales_order o
            LEFT JOIN order_attribution_snapshot snap ON snap.tenant_id=o.tenant_id AND snap.order_id=o.id AND snap.state='FROZEN'
            """;
    private final JdbcTemplate db;
    private final OrderDataScope scope;

    public JdbcStoreRehearsal(JdbcTemplate db, OrderDataScope scope) {
        this.db = db;
        this.scope = scope;
    }

    @Override
    public List<OrderDates> orderDates(String tenant) {
        // 关联单来自历史导入，必须与当前门店、客户、关联 ID 同时吻合。保留没有有效单的关联。
        return db.query("""
                SELECT l.link_id,l.store_id,MIN(COALESCE(o.order_date,o.created_time)) first_at,
                       MAX(COALESCE(o.order_date,o.created_time)) last_at
                FROM order_customer_store_link l
                LEFT JOIN order_sales_order o ON o.tenant_id=? AND o.store_link_id=l.link_id
                  AND o.customer_id=l.customer_id AND o.store_id=l.store_id AND o.deleted=0
                  AND o.order_status_code IN ('SUBMITTED','COMPLETED')
                WHERE l.tenant_id=? AND l.status='ACTIVE'
                GROUP BY l.tenant_id,l.link_id,l.store_id
                """, (r,n) -> new OrderDates(r.getString("link_id"),r.getString("store_id"),
                instant(r,"first_at"),instant(r,"last_at")), tenant,tenant);
    }

    private static java.time.Instant instant(ResultSet r, String name) throws SQLException {
        var value = r.getObject(name, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static Long time(ResultSet r) throws SQLException {
        var date = r.getObject("order_date",LocalDateTime.class);
        return date == null ? null : date.toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    private static String where(String tenant, String region, OrderDataScope.Predicate allowed, List<Object> args) {
        args.add(tenant);
        args.add(region);
        args.addAll(allowed.args());
        return " WHERE o.tenant_id=? AND o.region_code=? AND (" + allowed.sql() + ")";
    }

    public List<History> history(String tenant, String region) {
        var args = new ArrayList<Object>();
        var allowed = scope.registerPredicate(RegisterPage.ORDERS);
        String filter=where(tenant,region,allowed,args);
        return db.query("SELECT o.customer_id,o.customer_code_snapshot,o.order_date " + FROM + filter
                + " AND o.deleted=0 AND o.customer_code_snapshot IS NOT NULL AND o.order_date IS NOT NULL AND o.customer_id IS NOT NULL",
                (r,i) -> new History(r.getString(1),r.getString(2),time(r)),args.toArray());
    }

    public List<History> linked(String tenant, Long storeId, String code) {
        if ((storeId == null) == (code == null)) throw new IllegalArgumentException("门店或编码必选其一");
        var allowed = scope.registerPredicate(RegisterPage.ORDERS);
        var args = new ArrayList<Object>();
        args.add(tenant);
        args.add(storeId != null ? storeId : code);
        args.addAll(allowed.args());
        String match = storeId != null ? "o.store_id=?" : "o.customer_code_snapshot=?";
        // 全国关联只有一个有效区间。单店及旧码查找只返回可见的、已核准的客户编码。
        var rows = db.query("SELECT o.customer_id,o.customer_code_snapshot,MIN(o.order_date) AS order_date " + FROM
                + " WHERE o.tenant_id=? AND " + match + " AND o.store_link_id IS NOT NULL AND (" + allowed.sql() + ")"
                + " AND o.deleted=0 AND o.customer_code_snapshot IS NOT NULL AND o.order_date IS NOT NULL AND o.customer_id IS NOT NULL"
                + " GROUP BY o.customer_id,o.customer_code_snapshot,BINARY o.customer_code_snapshot LIMIT 501",
                (r,i) -> new History(r.getString(1),r.getString(2),time(r)),args.toArray());
        if (rows.size() > 500) throw new IllegalStateException("门店历史编码超过查询上限");
        return rows;
    }

    // Child totals are independently authorised. No join to a one-to-many table may multiply an order.
    private String count(String permission, String table, String field, String expression, List<Object> args) {
        if (!AuthorizationContext.hasPermission(permission)) return "NULL";
        var allowed = scope.relatedPredicate(permission,table);
        args.addAll(allowed.args());
        return "(SELECT " + expression + " FROM " + table + " WHERE tenant_id=o.tenant_id AND "
                + field + "=o.id AND deleted=0 AND (" + allowed.sql() + "))";
    }

    private Integer unallocated(String tenant) {
        if (!AuthorizationContext.hasPermission("order:fund:read")) return null;
        var allowed = scope.relatedPredicate("order:fund:read","order_fund_document");
        var args = new ArrayList<Object>();
        args.add(tenant);
        args.addAll(allowed.args());
        return db.queryForObject("SELECT COUNT(*) FROM order_fund_document WHERE tenant_id=? AND related_order_id IS NULL"
                + " AND deleted=0 AND (" + allowed.sql() + ")",Integer.class,args.toArray());
    }

    public Snapshot read(String tenant, Directory directory) {
        var orders = scope.registerPredicate(RegisterPage.ORDERS);
        var payments = scope.registerPredicate(RegisterPage.PAYMENTS);
        var args = new ArrayList<Object>();
        String shipments = count("order:shipment:read","order_sales_shipment","sales_order_id","COUNT(*)",args);
        String refunds = count("order:refund:read","order_refund_record","order_id","COUNT(IF(refund_status_code<>'CANCELLED',1,NULL))",args);
        String refunded = count("order:refund:read","order_refund_record","order_id",
                "COALESCE(SUM(IF(refund_status_code<>'CANCELLED',refund_amount,0)),0)",args);
        String funds = count("order:fund:read","order_fund_document","related_order_id","COUNT(*)",args);
        String filter = where(tenant,directory.region(),orders,args);
        var rows = db.query("""
                SELECT o.id,o.order_no,o.customer_id,o.customer_code_snapshot,o.order_date,
                    CASE WHEN o.deleted<>0 THEN 'SOFT_DELETED' ELSE o.order_status_code END bucket,
                    o.payable_amount,o.paid_amount,o.unpaid_amount,o.owner_employee_code,
                    CASE WHEN snap.order_id IS NOT NULL THEN IF(snap.department_id IS NULL,'REVIEW','FROZEN')
                         WHEN o.register_department_id IS NOT NULL OR o.register_assignment_id IS NOT NULL
                         THEN IF(o.register_department_id IS NOT NULL AND BINARY o.register_employee_code=BINARY o.owner_employee_code
                            AND o.register_order_date=o.order_date,'REGISTER','REVIEW')
                         ELSE COALESCE(h.basis,'REVIEW') END,
                    %s,%s,%s,%s
                """.formatted(shipments,refunds,refunded,funds) + FROM + """
                LEFT JOIN order_register_history_department h ON h.tenant_id=o.tenant_id COLLATE utf8mb4_general_ci
                    AND h.order_id=o.id AND h.order_date=o.order_date AND BINARY h.employee_code <=> BINARY o.owner_employee_code
                """ + filter + " ORDER BY o.order_date,o.id", (r,i) ->
                new Order(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),time(r),r.getString(6),
                        r.getBigDecimal(7),r.getBigDecimal(8),r.getBigDecimal(9),r.getString(10),r.getString(11),
                        r.getObject(12,Integer.class),r.getObject(13,Integer.class),r.getBigDecimal(14),r.getObject(15,Integer.class)),
                args.toArray());
        var visible = rows.stream().filter(o -> directory.unrestricted() || o.customerId() != null && directory.accounts().containsKey(o.customerId())).toList();
        Set<Long> ids = new HashSet<>();
        visible.forEach(o -> ids.add(o.id()));
        args.clear();
        filter = where(tenant,directory.region(),orders,args);
        args.addAll(payments.args());
        var receipts = db.query("""
                SELECT p.id,p.order_id,p.payment_no,p.payment_status_code,p.paid_amount,p.payment_owner_code,
                    p.payment_owner_department_id IS NOT NULL AND p.payment_owner_evidence IS NOT NULL
                """ + FROM + """
                JOIN order_payment_record p ON p.tenant_id=o.tenant_id AND p.order_id=o.id AND p.deleted=0
                """ + filter + " AND (" + payments.sql() + ") ORDER BY p.order_id,p.payment_time,p.id",
                (r,i) -> new Payment(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getBigDecimal(5),
                        r.getString(6),r.getBoolean(7)),args.toArray());
        return new Snapshot(visible,receipts.stream().filter(p -> ids.contains(p.orderId())).toList(),
                directory.unrestricted() ? unallocated(tenant) : null);
    }
}
