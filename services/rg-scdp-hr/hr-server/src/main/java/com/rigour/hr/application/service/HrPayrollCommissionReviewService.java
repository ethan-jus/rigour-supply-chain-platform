package com.rigour.hr.application.service;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.*;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import java.util.stream.Collectors;

import static com.rigour.hr.application.port.out.HrPayrollSource.EXPORT_BATCH_SIZE;

/** 读权限核验后复用真正的提成计算器；不调用保存、状态转换或发放接口。 */
@Service
public final class HrPayrollCommissionReviewService {
    private final HrPayrollWorkflowService workflow;
    private final HrPayrollStore payroll;
    private final HrPayrollSchemeStore schemes;
    private final HrPayrollSource source;
    private final ConfiguredCommissionService commission;
    private final PayrollSettlementAttribution settlementAttribution;

    public HrPayrollCommissionReviewService(HrPayrollWorkflowService workflow, HrPayrollStore payroll,
            HrPayrollSchemeStore schemes, HrPayrollSource source, ConfiguredCommissionService commission,
            PayrollSettlementAttribution settlementAttribution) {
        this.workflow = workflow; this.payroll = payroll; this.schemes = schemes;
        this.source = source; this.commission = commission; this.settlementAttribution = settlementAttribution;
    }

    public List<PayrollCommissionReviewView> preview(PayrollQuery query) {
        var actor = HrPayrollService.actor("hr:payroll:calculate");
        return preview(actor.tenantId().toString(), query, workflow.exportSources(query));
    }

    public PayrollCommissionReviewReportView previewReport(PayrollQuery query) {
        var actor = HrPayrollService.actor("hr:payroll:calculate");
        var rows = workflow.export(query);
        return new PayrollCommissionReviewReportView(rows, preview(actor.tenantId().toString(), query, rows));
    }

    private List<PayrollCommissionReviewView> preview(String tenant, PayrollQuery query, List<PayrollDetailView> rows) {
        if (rows.isEmpty()) return List.of();
        for (var row : rows) {
            var snapshot = row.calculation().scheme();
            if (snapshot == null) throw HrPayrollService.bad("工资单缺少原核算规则快照，请先核对工资依据");
            // 本次只授权销售存量订单补算；城市总政策涉及任期，不以本人销售替代团队事实。
            if (!"SALES".equals(snapshot.scheme().definition().role()))
                throw HrPayrollService.bad("历史提成试算暂仅适用于销售人员，请单独选择销售工资单");
        }
        var month = YearMonth.parse(query.month());
        var versions = schemes.versions(tenant);
        var assignments = payroll.rules(tenant).stream()
                .filter(r -> "CITY_MANAGER".equals(r.data().kindCode()) && r.data().enabled()).toList();
        var computedByPayroll = new HashMap<String, ConfiguredCommissionResult>();
        var transferredLines = new HashMap<String, Set<String>>();
        boolean byPaymentOwner = settlementAttribution.applies(month);
        for (int offset = 0; offset < rows.size(); offset += EXPORT_BATCH_SIZE) {
            var batch = rows.subList(offset, Math.min(offset + EXPORT_BATCH_SIZE, rows.size()));
            var codes = batch.stream().map(PayrollDetailView::employeeCode).distinct().toList();
            var employees = payroll.employees(tenant, codes, "hr:payroll:calculate");
            var lines = source.payrollLinesBatch(tenant, codes, month.atDay(1), month.atEndOfMonth(), List.of());
            Map<String, ConfiguredCommissionService.SettlementSales> sales = new HashMap<>();
            Map<String, List<OrderPayrollLineView>> evidenceLines = new HashMap<>(lines);
            if (byPaymentOwner) {
                var settled = source.payrollSettlementsBatch(tenant, codes, month.atDay(1), month.atEndOfMonth());
                settlementAttribution.calculateBatch(tenant, month, settled).forEach((collector, settlement) -> {
                    var direct = ConfiguredCommissionService.settlementSales(settlement, lines.get(collector));
                    sales.put(collector, direct);
                    var combined = new ArrayList<>(lines.get(collector));
                    combined.addAll(direct.lines());
                    evidenceLines.put(collector, combined);
                });
            }
            var evidence = commission.exportEvidence(tenant, month, evidenceLines, assignments);
            for (var row : batch) {
                String code = row.employeeCode();
                var computed = commission.calculate(tenant, employees.get(code), month,
                        row.calculation().scheme().scheme(), versions, lines.get(code), assignments, evidence,
                        sales.get(code));
                computedByPayroll.put(row.id(), computed);
                if (byPaymentOwner) recordTransfers(code, computed, transferredLines);
            }
        }
        // 结清人可能在原销售之后的批次，所有已授权工资都完成试算后再比对原明细。
        return rows.stream().map(row -> compare(row, computedByPayroll.get(row.id()),
                transferredLines.getOrDefault(row.employeeCode(), Set.of()))).toList();
    }

    private static void recordTransfers(String recipient, ConfiguredCommissionResult computed,
            Map<String, Set<String>> transferredLines) {
        for (var detail : computed.details()) {
            var original = detail.sourceEmployeeCode();
            if ("SALES".equals(detail.recipientRoleCode()) && detail.released() != null
                    && original != null && !original.equals(recipient)) {
                transferredLines.computeIfAbsent(original, code -> new HashSet<>()).add(detail.sourceLineId());
            }
        }
    }

    static PayrollCommissionReviewView compare(PayrollDetailView row, ConfiguredCommissionResult computed) {
        return compare(row, computed, Set.of());
    }

    static PayrollCommissionReviewView compare(PayrollDetailView row, ConfiguredCommissionResult computed,
            Set<String> transferredLines) {
        var original = row.calculation().details();
        var before = original == null ? Map.<String, PayrollCommissionDetailView>of()
                : original.stream().collect(Collectors.toMap(d -> d.sourceLineId() + "|" + d.recipientRoleCode(), d -> d));
        var after = computed.details().stream().collect(Collectors.toMap(d -> d.sourceLineId() + "|" + d.recipientRoleCode(), d -> d));
        var keys = new LinkedHashSet<>(before.keySet()); keys.addAll(after.keySet());
        var lines = new ArrayList<PayrollCommissionReviewView.Line>();
        var issues = new ArrayList<>(computed.issues());
        if (original == null) issues.add("原工资缺少提成明细，差额待核对");
        for (var key : keys) {
            var old = before.get(key); var next = after.get(key); var source = next == null ? old : next;
            boolean transferred = next == null && "SALES".equals(source.recipientRoleCode())
                    && transferredLines.contains(source.sourceLineId());
            lines.add(new PayrollCommissionReviewView.Line(source.sourceLineId(), source.recipientRoleCode(), source.orderNo(),
                    source.productName(), source.unitCode(), source.quantity(), old == null ? null : old.released(),
                    transferred ? BigDecimal.ZERO : next == null ? null : next.released(), next == null ? null : next.ruleName(),
                    transferred ? "整单结清归属其他回款人"
                            : next == null ? "当前规则不计提或已在其他工资计提，需核对原明细" : next.message()));
            if (next == null && !transferred)
                issues.add(source.orderNo() + "：原提成行在本次结果中缺失，请核对排除项、来源及已计提状态");
        }
        var adjustment = row.calculation().scheme().commissionAdjustment();
        var subtotal = computed.released().add(adjustment == null ? BigDecimal.ZERO : adjustment);
        BigDecimal preview = issues.isEmpty() ? subtotal : null;
        var saved = row.calculation().commission();
        return new PayrollCommissionReviewView(row.id(), row.revision(), row.month(), row.employeeCode(), row.employeeName(),
                row.calculation().sourceFingerprint(), saved, preview, saved == null || preview == null ? null : preview.subtract(saved),
                subtotal, List.copyOf(lines), List.copyOf(issues));
    }
}
