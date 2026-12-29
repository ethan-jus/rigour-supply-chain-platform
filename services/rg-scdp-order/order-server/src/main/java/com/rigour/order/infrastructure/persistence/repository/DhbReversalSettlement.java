package com.rigour.order.infrastructure.persistence.repository;

import com.rigour.order.api.v1.model.HistorySyncModels.Intake;
import com.rigour.order.api.v1.model.HistorySyncModels.ReversalEvidence;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * 红冲减少原收款在订单上的有效分配。订货宝资金单、原始收款和凭证不改写。
 * 调用方持有订单域事务，锁定来源和目标后先完整校验再写入，冲销记录与分配一并提交。
 */
final class DhbReversalSettlement {
    private final JdbcTemplate db;

    DhbReversalSettlement(JdbcTemplate db) {
        this.db = db;
    }

    List<String> pending(String tenant, UUID connector) {
        return db.queryForList("""
                SELECT DISTINCT f.source_order_no FROM order_fund_document f
                 WHERE f.tenant_id=? AND f.connector_id=? AND f.deleted=0
                   AND f.source_system_code='DINGHUOBAO' AND f.direction_code='RECEIPT'
                   AND f.business_type_code='REVERSAL' AND f.document_status_code='CONFIRMED'
                   AND f.amount>0 AND f.source_order_no IS NOT NULL
                   AND f.remark LIKE '%订单变更生成退款红冲%'
                   AND EXISTS (SELECT 1 FROM order_sync_source s WHERE s.tenant_id=? AND s.connector_id=?
                     AND s.source_no=f.source_order_no COLLATE utf8mb4_general_ci AND s.state IN ('NEW','BOUND'))
                   AND NOT EXISTS (SELECT 1 FROM order_manual_sync_protection m WHERE m.tenant_id=? AND m.connector_id=?
                     AND m.source_no=f.source_order_no COLLATE utf8mb4_general_ci)
                   AND NOT EXISTS (SELECT 1 FROM order_dhb_receipt_reversal a WHERE a.tenant_id=? AND a.connector_id=?
                     AND a.reversal_no=f.source_document_no COLLATE utf8mb4_general_ci)
                 ORDER BY f.source_order_no
                """,String.class,tenant,connector.toString(),tenant,connector.toString(),
                tenant,connector.toString(),tenant,connector.toString());
    }

    private static final Intake REVIEW = new Intake("REVIEW", null, "退款与原单、原收款或核销分配不一致，保留原账");

    Intake apply(String tenant, ReversalEvidence e) {
        if (e == null || e.connectorId()==null || blank(e.sourceNo()) || blank(e.customerNo())
                || e.payable()==null || e.payable().signum()<=0 || !same(e.payable(),e.netPaid())
                || !valid(e.receipts()) || !valid(e.reversals())
                || !Collections.disjoint(e.receipts().keySet(),e.reversals().keySet())
                || !same(total(e.receipts()).subtract(total(e.reversals())), e.netPaid())) return REVIEW;
        String c=e.connectorId().toString(), n=e.sourceNo();
        var source=db.queryForList("""
                SELECT customer_id,group_id,state,amount FROM order_sync_source
                 WHERE tenant_id=? AND connector_id=? AND source_no=? FOR UPDATE
                """,tenant,c,n);
        if (source.size()!=1 || !same(amount(source.getFirst(),"amount"),e.payable())) return REVIEW;
        var s=source.getFirst();
        boolean bound="BOUND".equals(s.get("state"));
        String group=(String)s.get("group_id");
        List<Long> ids;
        if (bound && group!=null && count("SELECT COUNT(*) FROM order_sync_source WHERE tenant_id=? AND group_id=?",tenant,group)==1) {
            ids=db.queryForList("SELECT order_id FROM order_history_member WHERE tenant_id=? AND group_id=? FOR UPDATE",
                    Long.class,tenant,group);
        } else if (!bound && "NEW".equals(s.get("state")) && group==null) {
            ids=db.queryForList("""
                    SELECT id FROM order_sales_order WHERE tenant_id=? AND source_system_code='DINGHUOBAO'
                      AND source_order_no=? AND deleted=0
                    """,Long.class,tenant,n);
        } else return REVIEW;
        if (ids.size()!=1) return REVIEW;
        long id=ids.getFirst();
        var orders=db.queryForList("""
                SELECT customer_id,payable_amount,paid_amount FROM order_sales_order
                 WHERE tenant_id=? AND id=? AND deleted=0 AND order_status_code IN ('SUBMITTED','COMPLETED') FOR UPDATE
                """,tenant,id);
        if (orders.size()!=1) return REVIEW;
        var order=orders.getFirst();
        Object customer=order.get("customer_id");
        if (customer==null || !customer.equals(s.get("customer_id"))
                || !same(amount(order,"payable_amount"),e.payable())
                || count("SELECT COUNT(*) FROM order_manual_sync_protection WHERE tenant_id=? AND connector_id=? AND ((order_id=? AND source_no NOT LIKE 'FR.%') OR source_no=?)",tenant,c,id,n)>0
                || count("SELECT COUNT(*) FROM order_refund_record WHERE tenant_id=? AND order_id=? AND deleted=0",tenant,id)>0
                || count("SELECT COUNT(*) FROM order_sync_product_allocation WHERE tenant_id=? AND order_id=?",tenant,id)>0) return REVIEW;

        var funds=db.queryForList("""
                SELECT source_document_no,business_type_code,amount,customer_code_snapshot,related_order_id,customer_id,occurred_time
                  FROM order_fund_document WHERE tenant_id=? AND connector_id=? AND source_order_no=? AND deleted=0
                   AND source_system_code='DINGHUOBAO' AND direction_code='RECEIPT' AND document_status_code='CONFIRMED'
                 FOR UPDATE
                """,tenant,c,n);
        var red=new TreeMap<String,LocalDateTime>();
        var seen=new HashSet<String>();
        for (var f:funds) {
            String no=(String)f.get("source_document_no");
            boolean reversal="REVERSAL".equals(f.get("business_type_code"));
            if (blank(no) || !seen.add(no) || !e.customerNo().equals(f.get("customer_code_snapshot"))
                    || f.get("customer_id")!=null && !customer.equals(f.get("customer_id"))
                    || f.get("related_order_id")!=null && number(f,"related_order_id")!=id
                    || !same(amount(f,"amount"),(reversal?e.reversals():e.receipts()).get(no))) return REVIEW;
            if (reversal) {
                Object time=f.get("occurred_time");
                if (time==null) return REVIEW;
                red.put(no,time instanceof Timestamp ts ? ts.toLocalDateTime() : (LocalDateTime)time);
            }
        }
        if (seen.size()!=e.receipts().size()+e.reversals().size()) return REVIEW;

        var applied=db.queryForList("""
                SELECT reversal_no,receipt_no,payment_id,gross_amount,reversed_amount FROM order_dhb_receipt_reversal
                 WHERE tenant_id=? AND connector_id=? AND order_id=? AND source_no=? FOR UPDATE
                """,tenant,c,id,n);
        var previous=new HashMap<Long,BigDecimal>();
        for (var a:applied) {
            String key=(String)a.get("reversal_no");
            if (red.remove(key)==null || !same(amount(a,"reversed_amount"),e.reversals().get(key))
                    || !same(amount(a,"gross_amount"),e.receipts().get(a.get("receipt_no")))) return REVIEW;
            previous.merge(number(a,"payment_id"),amount(a,"reversed_amount"),BigDecimal::add);
        }
        var rows=db.queryForList("""
                SELECT id,customer_id,source_system_code,connector_id,source_document_no,paid_amount,payment_status_code,
                       payment_owner_code,payment_owner_department_id
                  FROM order_payment_record WHERE tenant_id=? AND order_id=? AND deleted=0 ORDER BY id FOR UPDATE
                """,tenant,id);
        var parts=new LinkedHashMap<String,Part>();
        var owners=new HashSet<String>();
        BigDecimal paid=BigDecimal.ZERO;
        for (var p:rows) {
            long pid=number(p,"id");
            String no=(String)p.get("source_document_no");
            BigDecimal value=amount(p,"paid_amount");
            if (!"CHECKED".equals(p.get("payment_status_code")) || !"DINGHUOBAO".equals(p.get("source_system_code"))
                    || !customer.equals(p.get("customer_id")) || !c.equals(p.get("connector_id")) || parts.containsKey(no)
                    || blank(no) || value.signum()<0 || p.get("payment_owner_code")==null
                    || !same(e.receipts().get(no),value.add(previous.getOrDefault(pid,BigDecimal.ZERO)))) return REVIEW;
            owners.add(p.get("payment_owner_code")+"/"+p.get("payment_owner_department_id"));
            var receipts=db.queryForList("""
                    SELECT amount,state FROM order_sync_receipt WHERE tenant_id=? AND connector_id=? AND receipt_no=?
                      AND customer_id=? AND source_order_no=? AND source_status='CONFIRMED' AND pending_payload IS NULL
                      AND state IN ('BASELINE_COVERED','ALLOCATED','NEW','SYNCED') FOR UPDATE
                    """,tenant,c,no,customer,n);
            if (receipts.size()!=1 || !same(amount(receipts.getFirst(),"amount"),e.receipts().get(no))
                    || count("SELECT COUNT(*) FROM order_manual_sync_protection WHERE tenant_id=? AND connector_id=? AND source_no=?",tenant,c,no)>0
                    || count("SELECT COUNT(*) FROM order_receipt_duplicate_decision WHERE tenant_id=? AND connector_id=? AND (receipt_no=? OR retained_receipt_no=?)",tenant,c,no,no)>0)
                return REVIEW;
            boolean allocated="ALLOCATED".equals(receipts.getFirst().get("state"));
            if (bound && !allocated && !"BASELINE_COVERED".equals(receipts.getFirst().get("state"))) return REVIEW;
            if (allocated && (!bound || count("SELECT COUNT(*) FROM order_sync_allocation WHERE tenant_id=? AND connector_id=? AND receipt_no=?",tenant,c,no)!=1)) return REVIEW;
            parts.put(no,new Part(pid,no,value,allocated));
            paid=paid.add(value);
        }
        if (!previous.keySet().stream().allMatch(pid->parts.values().stream().anyMatch(p->p.id()==pid))
                || parts.size()!=e.receipts().size() || !same(paid,amount(order,"paid_amount"))) return REVIEW;
        if (red.isEmpty()) return new Intake("UNCHANGED",group,null);
        if (owners.size()!=1) return REVIEW;
        var plan=plan(parts,red.keySet(),e.reversals());
        if (plan==null || !same(paid.subtract(red.keySet().stream().map(e.reversals()::get).reduce(BigDecimal.ZERO,BigDecimal::add)),e.netPaid())) return REVIEW;

        var now=LocalDateTime.now(ZoneOffset.UTC);
        for (var entry:plan.entrySet()) {
            var p=entry.getValue();
            String key=entry.getKey();
            BigDecimal delta=e.reversals().get(key);
            one(db.update("""
                    INSERT INTO order_dhb_receipt_reversal(tenant_id,connector_id,reversal_no,source_no,order_id,
                      payment_id,receipt_no,gross_amount,reversed_amount,order_net_paid,occurred_at,applied_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """,tenant,c,key,n,id,p.id(),p.no(),e.receipts().get(p.no()),delta,e.netPaid(),red.get(key),now));
            one(db.update("""
                    UPDATE order_payment_record SET paid_amount=paid_amount-?,revision=revision+1,updated_time=?,updated_by='SYSTEM'
                     WHERE tenant_id=? AND order_id=? AND id=? AND paid_amount>=? AND deleted=0
                    """,delta,now,tenant,id,p.id(),delta));
            if (p.allocated()) {
                one(db.update("""
                        UPDATE order_sync_allocation SET amount=amount-? WHERE tenant_id=? AND connector_id=?
                          AND order_id=? AND receipt_no=? AND payment_id=? AND amount=?
                        """,delta,tenant,c,id,p.no(),p.id(),p.value()));
            } else if (bound) {
                one(db.update("""
                        UPDATE order_history_member SET opening_paid=opening_paid-?
                         WHERE tenant_id=? AND group_id=? AND order_id=? AND opening_paid>=?
                        """,delta,tenant,group,id,delta));
            }
        }
        one(db.update("""
                UPDATE order_sales_order SET paid_amount=?,unpaid_amount=0,source_unpaid_amount=0,
                       payment_status_code='PAID',revision=revision+1,updated_by='SYSTEM',updated_time=?
                 WHERE tenant_id=? AND id=? AND paid_amount=? AND payable_amount=? AND deleted=0
                """,e.netPaid(),now,tenant,id,paid,e.payable()));
        return new Intake("APPLIED",group,null);
    }

    private record Part(long id,String no,BigDecimal value,boolean allocated) {}

    // 没有明确原收款编号时，仅接受同一归属且能唯一匹配的整笔或剩余单笔，不做跨人推测。
    private static Map<String,Part> plan(Map<String,Part> parts, Set<String> pending, Map<String,BigDecimal> amounts) {
        var remaining=new HashMap<>(parts);
        var result=new LinkedHashMap<String,Part>();
        var keys=pending.stream().sorted(Comparator.<String,BigDecimal>comparing(amounts::get).reversed()).toList();
        for (String key:keys) {
            var delta=amounts.get(key);
            var matches=remaining.values().stream().filter(p->p.value().compareTo(delta)>=0).toList();
            var exact=matches.stream().filter(p->same(p.value(),delta)).toList();
            if (exact.size()==1) matches=exact;
            if (matches.size()!=1) return null;
            var part=matches.getFirst();
            result.put(key,part);
            remaining.put(part.no(),new Part(part.id(),part.no(),part.value().subtract(delta),part.allocated()));
        }
        return result;
    }

    private int count(String sql,Object... args) { return db.queryForObject(sql,Integer.class,args); }
    private static void one(int rows) { if (rows!=1) throw new IllegalStateException("退款核销记录已变化，事务回滚"); }
    private static boolean valid(Map<String,BigDecimal> amounts) {
        return amounts!=null && !amounts.isEmpty() && amounts.entrySet().stream().allMatch(
                a->!blank(a.getKey()) && a.getValue()!=null && a.getValue().signum()>0 && a.getValue().stripTrailingZeros().scale()<=2);
    }
    private static BigDecimal total(Map<String,BigDecimal> amounts) {
        return amounts.values().stream().reduce(BigDecimal.ZERO,BigDecimal::add);
    }
    private static long number(Map<String,Object> row,String name) { return ((Number)row.get(name)).longValue(); }
    private static BigDecimal amount(Map<String,Object> row,String name) { return (BigDecimal)row.get(name); }
    private static boolean blank(String s) { return s==null || s.isBlank(); }
    private static boolean same(BigDecimal a,BigDecimal b) { return a!=null && b!=null && a.compareTo(b)==0; }
}
