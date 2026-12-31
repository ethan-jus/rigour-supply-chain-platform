package com.rigour.order.application.service.sales;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.order.application.port.out.StoreRehearsal;
import com.rigour.order.application.port.out.StoreRehearsal.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class StoreRehearsalService {
    public record Receipt(String number, String status, BigDecimal amount, boolean hasDepartment,
                          String biBasis, boolean discrepancy) {}
    public record Detail(String number, String customerId, String historicalCode, String currentCode, Long at,
                         String bucket, String mapping, String storeId, boolean changedCode, boolean multipleSources,
                         BigDecimal payable, BigDecimal paid, BigDecimal unpaid, String department, String biBasis,
                         boolean discrepancy, BigDecimal paidDelta, BigDecimal unpaidDelta, Integer shipments, Integer refunds, BigDecimal refunded, Integer funds,
                         List<Receipt> payments) {}
    public record Total(int count, BigDecimal amount) {}
    public record Report(Map<String,Integer> buckets, Map<String,Total> ledgerOrders, Map<String,Total> biOrders,
                         Map<String,Total> ledgerPayments, Map<String,Total> biPayments,
                         BigDecimal payable, BigDecimal paid, BigDecimal unpaid, Integer unallocatedFunds,
                         int draftPayments, int discrepancies, List<Detail> orders) {}

    private static final Set<String> VALID = Set.of("SUBMITTED","COMPLETED");
    private static final Set<String> RECEIVED = Set.of("RECEIVED","CHECKED");
    private final StoreRehearsal store;
    private final Evidence evidence;

    public StoreRehearsalService(StoreRehearsal store, Evidence evidence) {
        this.store = store;
        this.evidence = evidence;
    }

    public OrderSnapshot orderDates() {
        var caller = AuthorizationContext.requireCurrent();
        var crm = UUID.nameUUIDFromBytes(("service:" + CRM_SERVICE).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (!"SERVICE".equals(caller.principalScope()) || !crm.equals(caller.principalId()) || caller.tenantId() == null)
            throw new AuthorizationDeniedException(DATES_READ);
        AuthorizationContext.requirePermission(DATES_READ);
        String tenant = caller.tenantId().toString();
        return new OrderSnapshot(tenant, store.orderDates(tenant));
    }

    private String tenant() {
        var caller = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(caller.principalScope()) || caller.tenantId() == null || caller.userId() == null)
            throw new AuthorizationDeniedException(LEDGER);
        AuthorizationContext.requirePermission(LEDGER);
        AuthorizationContext.requirePermission(SOURCE_READ);
        AuthorizationContext.requirePermission(LIBRARY);
        return caller.tenantId().toString();
    }

    public List<History> history(String region, String storeId, String code) {
        String tenant = tenant();
        if ((region == null ? 0 : 1) + (storeId == null ? 0 : 1) + (code == null ? 0 : 1) != 1)
            throw new RequestValidationException("请选择唯一的查询条件");
        if (region != null && !region.isBlank() && region.length() <= 128)
            return store.history(tenant, region);
        if (code != null && !code.isBlank() && code.length() <= 50)
            return store.linked(tenant, null, code);
        if (storeId != null && storeId.matches("[1-9][0-9]{0,18}")) {
            try { return store.linked(tenant, Long.valueOf(storeId), null); }
            catch (NumberFormatException ignored) { /* 超过 BIGINT 上限 */ }
        }
        throw new RequestValidationException("请核对原销售地区、门店或客户编码");
    }

    public Report report() {
        String tenant = tenant();
        AuthorizationContext.requirePermission("order:register-payments:read");
        AuthorizationContext.requirePermission("crm:match:read");
        var directory = evidence.directory();
        var snapshot = store.read(tenant,directory);
        var orderIds = snapshot.orders().stream().filter(o -> VALID.contains(o.bucket())).map(Order::id).toList();
        var valid = new HashSet<>(orderIds);
        var paymentIds = snapshot.payments().stream().filter(p -> valid.contains(p.orderId()) && RECEIVED.contains(p.status()))
                .map(Payment::id).toList();
        var orders = new HashMap<Long,Fact>();
        var payments = new HashMap<Long,Fact>();
        for (int start = 0; start < Math.max(orderIds.size(),paymentIds.size()); start += 1000) {
            var ids = new FactIds(page(orderIds,start),page(paymentIds,start));
            var facts = evidence.basis(ids);
            facts.orders().forEach(f -> orders.put(f.id(),f));
            facts.payments().forEach(f -> payments.put(f.id(),f));
        }
        return reconcile(directory,snapshot,orders,payments);
    }

    private static List<Long> page(List<Long> ids, int start) {
        return ids.subList(Math.min(start,ids.size()),Math.min(start+1000,ids.size()));
    }

    private static void add(Map<String,Total> totals, String key, BigDecimal amount) {
        totals.merge(key,new Total(1,amount),(a,b) -> new Total(a.count()+1,a.amount().add(b.amount())));
    }

    private static String basis(Fact fact) {
        return fact == null || fact.basis() == null ? "MISSING" : fact.basis();
    }

    private static boolean differs(Fact fact, BigDecimal amount, String employee) {
        return "MISSING".equals(basis(fact)) || amount.compareTo(fact.amount()) != 0 || !Objects.equals(employee,fact.employee());
    }

    static Report reconcile(Directory directory, Snapshot snapshot, Map<Long,Fact> orders, Map<Long,Fact> payments) {
        var buckets = new LinkedHashMap<String,Integer>();
        for (String status : List.of("SUBMITTED","COMPLETED","CANCELLED","DRAFT","DELETED","SOFT_DELETED"))
            buckets.put(status,0);
        var ledgerOrders = new TreeMap<String,Total>();
        var biOrders = new TreeMap<String,Total>();
        var ledgerPayments = new TreeMap<String,Total>();
        var biPayments = new TreeMap<String,Total>();
        var byOrder = snapshot.payments().stream().collect(Collectors.groupingBy(Payment::orderId));
        var details = new ArrayList<Detail>();
        BigDecimal payable = BigDecimal.ZERO, paid = BigDecimal.ZERO, unpaid = BigDecimal.ZERO;
        int drafts = 0, discrepancies = 0;
        for (var o : snapshot.orders()) {
            buckets.merge(o.bucket(),1,Integer::sum);
            var account = o.customerId() == null ? null : directory.accounts().get(o.customerId());
            String current = account == null ? null : account.code();
            var applicable = account == null || o.at() == null ? List.<Interval>of() : account.links().stream()
                    .filter(l -> l.fromMs() <= o.at() && o.at() < l.untilMs()).toList();
            boolean multi = account != null && account.sourceCount() > 1;
            boolean changed = current != null && o.code() != null && !current.equals(o.code());
            String mapping = account == null || o.at() == null || account.sourceCount() == 0 ? "EXCLUDED"
                    : multi || applicable.size() > 1 || applicable.stream().anyMatch(l -> !l.branch().isBlank())
                    ? "SPLIT" : applicable.isEmpty() ? "PENDING" : "UNIQUE";
            String storeId = "UNIQUE".equals(mapping) ? applicable.getFirst().storeId() : null;
            boolean valid = VALID.contains(o.bucket());
            var fact = orders.get(o.id());
            boolean discrepancy = valid && differs(fact,o.payable(),o.employee());
            var receipts = new ArrayList<Receipt>();
            BigDecimal gross = BigDecimal.ZERO;
            for (var p : byOrder.getOrDefault(o.id(),List.of())) {
                boolean received = valid && RECEIVED.contains(p.status());
                var bi = payments.get(p.id());
                boolean mismatch = received && differs(bi,p.amount(),p.employee());
                if (received) {
                    gross = gross.add(p.amount());
                    add(ledgerPayments,p.department() ? "PAYMENT" : "REVIEW",p.amount());
                    add(biPayments,basis(bi),p.amount());
                }
                if ("DRAFT".equals(o.bucket())) drafts++;
                receipts.add(new Receipt(p.number(),p.status(),p.amount(),p.department(),received ? basis(bi) : null,mismatch));
                discrepancy |= mismatch;
            }
            BigDecimal paidDelta = null, unpaidDelta = null;
            if (valid) {
                // Use only visible evidence. Unavailable refunds must not be interpreted as zero.
                if (o.refunded() != null) paidDelta = o.paid().subtract(gross.subtract(o.refunded()).max(BigDecimal.ZERO));
                unpaidDelta = o.unpaid().subtract(o.payable().subtract(o.paid()).max(BigDecimal.ZERO));
                discrepancy |= paidDelta == null || paidDelta.signum() != 0 || unpaidDelta.signum() != 0;
                add(ledgerOrders,o.department(),o.payable());
                add(biOrders,basis(fact),o.payable());
                payable = payable.add(o.payable());
                paid = paid.add(o.paid());
                unpaid = unpaid.add(o.unpaid());
            }
            if (discrepancy) discrepancies++;
            details.add(new Detail(o.number(),o.customerId(),o.code(),current,o.at(),o.bucket(),mapping,storeId,
                    changed,multi,o.payable(),o.paid(),o.unpaid(),o.department(),valid ? basis(fact) : null,discrepancy,
                    paidDelta,unpaidDelta,o.shipments(),o.refunds(),o.refunded(),o.funds(),receipts));
        }
        return new Report(buckets,ledgerOrders,biOrders,ledgerPayments,biPayments,payable,paid,unpaid,
                snapshot.unallocatedFunds(),drafts,discrepancies,details);
    }
}
