package com.rigour.hr.application.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.rigour.hr.api.v1.model.PayrollCollectionEvidenceView;
import com.rigour.hr.api.v1.model.PayrollCommissionDiagnosticView;
import com.rigour.hr.api.v1.model.PayrollCommissionReviewView.OrderIssue;
import com.rigour.hr.application.port.out.HrPayrollSource;
import com.rigour.hr.application.port.out.HrPayrollStore;
import com.rigour.hr.domain.payroll.SalarySchemeCalculator;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class PayrollSettlementAttribution {
    private static final Logger log = LoggerFactory.getLogger(PayrollSettlementAttribution.class);

    private final HrPayrollSource source;
    private final HrPayrollStore payroll;
    private final YearMonth effectiveMonth;

    public PayrollSettlementAttribution(
            HrPayrollSource source,
            HrPayrollStore payroll,
            @Value("${rigour.hr.payroll.settlement-owner-effective-month:}") String effectiveMonth) {
        this.source = source;
        this.payroll = payroll;
        // 新试算、重算默认都使用结清人。显式配置过切换月的环境保留原有历史规则。
        this.effectiveMonth = hasText(effectiveMonth) ? YearMonth.parse(effectiveMonth) : null;
    }

    public boolean applies(YearMonth month) {
        return effectiveMonth == null || !month.isBefore(effectiveMonth);
    }

    public Result calculate(String tenant, String employee, YearMonth month) {
        List<OrderPayrollSettlementView> rows;
        try {
            rows = source.payrollSettlements(tenant, employee, month.atDay(1), month.atEndOfMonth());
        } catch (RuntimeException unavailable) {
            log.warn("Payroll settlement source unavailable for month {}", month, unavailable);
            return unavailable();
        }
        var sourceIds = sourceIds(employee, rows);
        var lockedSources = sourceIds.isEmpty() ? Set.<String>of()
                : payroll.lockedSalesSettlementIds(tenant, employee, month.toString(), sourceIds);
        return evaluate(employee, month, rows, lockedSources);
    }

    Map<String, Result> loadBatch(String tenant, YearMonth month, List<String> employees) {
        if (employees.isEmpty()) return Map.of();
        Map<String, List<OrderPayrollSettlementView>> rows;
        try {
            rows = source.payrollSettlementsBatch(tenant, employees, month.atDay(1), month.atEndOfMonth());
            if (!rows.keySet().equals(Set.copyOf(employees)) || rows.values().stream().anyMatch(Objects::isNull))
                throw new IllegalStateException("回款人整单付清来源未完整返回");
        } catch (RuntimeException unavailable) {
            log.warn("Payroll settlement batch unavailable for month {}", month, unavailable);
            return employees.stream().collect(Collectors.toMap(code -> code, code -> unavailable()));
        }
        return calculateBatch(tenant, month, rows);
    }

    Map<String, Result> calculateBatch(String tenant, YearMonth month,
            Map<String, List<OrderPayrollSettlementView>> rowsByEmployee) {
        // 有效结清事实必须按整单唯一归属。批量导出不能将异常的多人份额误当作各自业绩。
        var closingOwners = new HashMap<String, String>();
        rowsByEmployee.forEach((employee, rows) -> {
            for (var row : rows) {
                if (!"COMPLETE".equals(row.qualityStatus()) || !hasText(row.orderId())) continue;
                var previous = closingOwners.putIfAbsent(row.orderId(), employee);
                if (previous != null && !previous.equals(employee))
                    throw HrPayrollService.bad("同一订单出现多个结清回款人，请核对回款归属后重试");
            }
        });
        var idsByEmployee = new HashMap<String, List<String>>();
        rowsByEmployee.forEach((employee, rows) -> {
            var ids = sourceIds(employee, rows);
            if (!ids.isEmpty()) idsByEmployee.put(employee, ids);
        });
        var locked = idsByEmployee.isEmpty() ? Map.<String, Set<String>>of()
                : payroll.lockedSalesSettlementIds(tenant, month.toString(), idsByEmployee);
        var results = new HashMap<String, Result>();
        rowsByEmployee.forEach((employee, rows) -> results.put(employee,
                evaluate(employee, month, rows, locked.getOrDefault(employee, Set.of()))));
        return Map.copyOf(results);
    }

    static Result unavailable() {
        String message = "回款人整单付清来源暂不可用，不能按零业绩确认工资";
        return new Result(null, List.of(), List.of(message), List.of(),
                List.of(orderIssue(null, "SETTLEMENT_SOURCE_UNAVAILABLE", message)));
    }

    private static List<String> sourceIds(String employee, List<OrderPayrollSettlementView> rows) {
        return rows.stream()
                .filter(row -> hasText(row.orderId()) && employee.equals(row.paymentOwnerCode()))
                .map(row -> "FULL:" + row.orderId()).distinct().toList();
    }

    private static Result evaluate(String employee, YearMonth month, List<OrderPayrollSettlementView> sourceRows,
            Set<String> lockedSources) {
        var rows = sourceRows.stream().sorted(Comparator.comparing(
                OrderPayrollSettlementView::orderId, Comparator.nullsLast(Comparator.naturalOrder()))).toList();
        var orderCounts = rows.stream().filter(row -> hasText(row.orderId()))
                .collect(Collectors.groupingBy(OrderPayrollSettlementView::orderId, Collectors.counting()));
        List<String> issues = new ArrayList<>();
        List<PayrollCollectionEvidenceView> evidence = new ArrayList<>();
        List<OrderIssue> orderIssues = new ArrayList<>();
        boolean complete = true;
        BigDecimal amount = BigDecimal.ZERO;
        for (var row : rows) {
            String order = Objects.toString(row.orderNo(), "未知订单");
            if ("PAYMENT_OWNER_PENDING".equals(row.qualityStatus())
                    || !hasText(row.paymentOwnerCode()) || !hasText(row.paymentOwnerEvidence())) {
                String message = "整单结清的最后一笔有效收款缺少回款人归属依据";
                issues.add(order + "：" + message);
                orderIssues.add(orderIssue(row, "CLOSING_PAYER_UNVERIFIED", message));
                complete = false;
                continue;
            }
            if (!employee.equals(row.paymentOwnerCode())
                    || !"COMPLETE".equals(row.qualityStatus())
                    || !hasText(row.orderId()) || orderCounts.get(row.orderId()) != 1
                    || !hasText(row.paymentId()) || row.fullyPaidDate() == null
                    || !month.equals(YearMonth.from(row.fullyPaidDate()))
                    || row.orderAmount() == null || row.orderAmount().signum() <= 0) {
                String message = "首次付清业绩基数或归属待核定";
                issues.add(order + "：" + message);
                orderIssues.add(orderIssue(row, "SETTLEMENT_EVIDENCE_PENDING", message));
                complete = false;
                continue;
            }
            String sourceId = "FULL:" + row.orderId();
            if (lockedSources.contains(sourceId)) {
                String message = "已计入确认或发放的薪酬，归属变更须核对原工资单";
                issues.add(order + "：" + message);
                orderIssues.add(orderIssue(row, "ALREADY_RELEASED", message));
                complete = false;
                continue;
            }
            if ("调整结清（退货待核）".equals(row.settlementMethod()) || hasText(row.refundNos())) {
                issues.add(order + "：请核实退货、退款与原单调减的分配，未重复扣减。退货单 "
                        + Objects.toString(row.returnNos(), "无") + "，退款单 " + Objects.toString(row.refundNos(), "无"));
            }
            if (row.refundedAmount() != null && row.refundedAmount().signum() > 0) {
                issues.add(order + "：退款对业绩及档位的影响需核定，不能按本月新标准扣减");
            }
            amount = amount.add(row.orderAmount());
            var lines = row.lines().stream()
                    .map(line -> new PayrollCollectionEvidenceView.ProductLine(
                            line.lineId(), line.productId(), line.productVariantId(), line.productName(),
                            line.unit(), line.quantity(), line.lineAmount()))
                    .toList();
            evidence.add(new PayrollCollectionEvidenceView(
                    sourceId, row.orderNo(), row.fullyPaidDate(), row.orderAmount(),
                    "FULLY_PAID", row.paymentId(), row.paymentNo(), row.paymentOwnerCode(),
                    row.paymentOwnerName(), row.paymentOwnerEvidence(), row.actualCashDate(),
                    row.refundedAmount(), lines, row.settlementMethod(), row.returnNos(), row.reversalNos(), row.refundNos()));
        }
        return new Result(complete ? SalarySchemeCalculator.money(amount) : null,
                List.copyOf(evidence), issues.stream().distinct().toList(), rows,
                orderIssues.stream().distinct().toList());
    }

    static OrderIssue orderIssue(OrderPayrollSettlementView row, String code, String message) {
        if (row == null) return new OrderIssue(null, new PayrollCommissionDiagnosticView(
                null, null, null, null, null, null, null, null, null, null, null, null, code), message);
        String payer = hasText(row.paymentOwnerEvidence()) && !"PAYMENT_OWNER_PENDING".equals(row.qualityStatus())
                ? row.paymentOwnerCode() : null;
        return new OrderIssue(row.orderNo(), new PayrollCommissionDiagnosticView(row.originalEmployeeCode(), null,
                payer, row.originalDepartmentId(), row.originalDepartmentId() == null ? null : "ORDER_ATTRIBUTION",
                row.orderDate(), row.fullyPaidDate(), null, null, null, null, null, code, row.orderAtUtc()), message);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public record Result(
            BigDecimal amount,
            List<PayrollCollectionEvidenceView> evidence,
            List<String> issues,
            List<OrderPayrollSettlementView> rows,
            @JsonIgnore List<OrderIssue> orderIssues) {
        public Result(BigDecimal amount, List<PayrollCollectionEvidenceView> evidence, List<String> issues,
                      List<OrderPayrollSettlementView> rows) {
            this(amount, evidence, issues, rows, List.of());
        }
    }
}
