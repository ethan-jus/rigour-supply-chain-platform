package com.rigour.hr.application.service;

import com.rigour.hr.api.v1.model.*;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** 报表复用工资实际采用的绩效规则和考勤确认，不用当前规则悄悄改写已保存工资。 */
final class PayrollPerformanceReportFacts {
    private PayrollPerformanceReportFacts() {}

    static final String SETTLEMENT_CHANGED = "末笔有效回款人、整单结清金额或日期已变化，请重新核算工资";

    static final String PREVIOUS_COMMISSION = "本单为旧口径快照，请在月度薪酬按结清回款人重新核算后再核对提成";

    /** 结清凭据即使没有变化，旧工资也可能是按原销售的部门取标准。 */
    static boolean previousCommission(PayrollDetailView row) {
        if (row == null || !("READY".equals(row.statusCode()) || "REVIEW".equals(row.statusCode()))) return false;
        var c = row.calculation();
        if (c == null) return false;
        // 旧版本在生成商品行之前就因原销售缺失中止了计算。
        if (c.issues() != null && c.issues().stream().anyMatch(issue ->
                issue.endsWith("订单日期或原销售归属缺失，无法匹配提成规则"))) return true;
        if (c.details() == null) return false;
        boolean payerEvidence = c.settledOrders() != null
                && c.settledOrders().stream().anyMatch(o -> o.paymentOwnerCode() != null);
        for (var line : c.details()) {
            if (!"SALES".equals(line.recipientRoleCode())) continue;
            var d = line.trace() == null ? null : line.trace().diagnostic();
            if (d == null ? payerEvidence : d.closingPayerCode() != null
                    && !"CLOSING_PAYER_ASSIGNMENT".equals(d.departmentSource())) return true;
        }
        return false;
    }

    /** 仅比较有核算依据的未锁定工资。旧版本可能没有保存结清明细。 */
    static boolean settlementChanged(PayrollCalculationView calculation, List<PayrollCollectionEvidenceView> live) {
        if (calculation == null) return false;
        var saved = calculation.settledOrders();
        if (saved == null) {
            var detail = calculation.performanceDetail();
            if (detail == null || detail.sources() == null
                    || detail.sources().stream().noneMatch(s -> "FULLY_PAID".equals(s.kind()))) return false;
            saved = detail.sources().stream().filter(s -> "FULLY_PAID".equals(s.kind())).toList();
        }
        if (saved.size() != live.size()) return true;
        var current = new HashMap<String, PayrollCollectionEvidenceView>();
        for (var order : live) current.put(order.sourceId(), order);
        for (var order : saved) {
            var match = current.remove(order.sourceId());
            if (match == null || order.amount() == null || match.amount() == null
                    || order.amount().compareTo(match.amount()) != 0 || !Objects.equals(order.date(), match.date())
                    || order.paymentOwnerCode() != null && !order.paymentOwnerCode().equals(match.paymentOwnerCode())
                    || order.settlementPaymentId() != null && !order.settlementPaymentId().equals(match.settlementPaymentId()))
                return true;
        }
        return false;
    }

    static PayrollPerformanceExportView enrich(PayrollDetailView row, PayrollPerformanceExportView report,
            PayrollEmployeeView employee, AttendanceRow attendance,
            List<TargetSettingsModels.Target> targets, List<TargetSettingsModels.Subject> subjects) {
        var snapshot = row.calculation().scheme();
        var definition = snapshot == null || snapshot.scheme() == null ? null : snapshot.scheme().definition();
        var role = SalesPayrollBoardService.payrollRole(row, employee == null ? null : employee.payrollCategory());
        boolean confirmed = attendance != null && "CONFIRMED".equals(attendance.attendanceStatus());
        var entryDate = employee != null ? employee.entryDate() : confirmed ? attendance.entryDate() : null;
        var leaveDate = employee != null ? employee.leaveDate() : confirmed ? attendance.leaveDate() : null;
        var manager = SalesPayrollBoardService.managerRole(role)
                || definition != null && "MANAGER".equals(definition.performanceMode());
        var issues = new LinkedHashSet<>(report.issues());
        if (employee == null && entryDate == null) issues.add("可见快照缺少入职日期，入职阶段待核定");
        var subject = subjects.stream().filter(s -> "SALES_OWNER".equals(s.dimensionType()) && row.employeeCode().equals(s.code())).findFirst().orElse(null);
        String cityCode = subject != null && Objects.equals(row.cityName(), subject.cityName()) ? subject.cityCode() : null;
        var metrics = new ArrayList<PayrollPerformanceExportView.Metric>();
        for (var item : ManagerCityTargetResolver.METRICS.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            if (Set.of("CONTACTED_STORE_COUNT", "ORDERED_STORE_COUNT").contains(item.getKey()))
                continue;
            var configured = definition == null || definition.manager() == null ? null : definition.manager().metrics().stream()
                    .filter(m -> item.getKey().equals(ManagerCityTargetResolver.metric(m))).findFirst().orElse(null);
            var saved = snapshot == null || snapshot.metrics() == null ? null : snapshot.metrics().stream()
                    .filter(m -> item.getKey().equals(m.code()) || configured != null && configured.code().equals(m.code())).findFirst().orElse(null);
            var personal = manager ? null : targets.stream().filter(t -> row.month().equals(t.month())
                    && "SALES_OWNER".equals(t.dimensionType()) && row.employeeCode().equals(t.code())
                    && item.getKey().equals(t.metric())).findFirst().orElse(null);
            var target = saved != null ? saved.target() : personal != null ? personal.value() : null;
            // 管辖城市目标必须采用核算快照。只有固定目标规则可在没有快照时显示其配置值。
            if (saved == null && configured != null && definition.ruleReferences() == null
                    && !"ACTUAL_COMPLETION".equals(definition.manager().calculationMode()))
                target = configured.target();
            var actual = saved != null ? saved.actual() : null;
            String evidence = saved != null ? saved.evidence() : "";
            if (saved == null && !manager && "SALES_AMOUNT".equals(item.getKey())) {
                actual = report.salesAmount();
                evidence = "按订单业绩所属月份汇总原销售的销售额" + (personal == null ? "" : "，目标来自员工月度指标");
            }
            metrics.add(new PayrollPerformanceExportView.Metric(item.getKey(), item.getValue(), actual, target,
                    saved != null ? saved.weight() : configured == null ? null : configured.weight(), evidence));
        }
        var summary=processSummary(row,attendance,issues);
        BigDecimal target = report.collectionTarget();
        String basis = target == null ? "回款指标待匹配" : "工资快照的当月回款考核目标";
        var manualTarget = targets.stream().filter(t -> row.month().equals(t.month()) && "SALES_OWNER".equals(t.dimensionType())
                && row.employeeCode().equals(t.code()) && "FULLY_PAID_RECEIPT_BASIS".equals(t.metric())).findFirst().orElse(null);
        if (manualTarget != null && target != null && manualTarget.value().compareTo(target) == 0)
            basis = "工资采用的本月人工核定回款目标";
        else if (manualTarget != null && target != null)
            issues.add("本月核定目标已变更，报表保留工资原目标，需重新核算核对影响");
        if (definition != null && "SALES".equals(definition.performanceMode()) && entryDate != null) {
            long stage = ChronoUnit.MONTHS.between(YearMonth.from(entryDate), YearMonth.parse(row.month())) + 1;
            if (collectionExempt(YearMonth.parse(row.month()), entryDate, definition)) {
                target = BigDecimal.ZERO;
                basis = "入职首个自然月，回款免考核";
                issues.remove("回款指标未配置");
            } else if (stage > 0) {
                if (target == null) {
                    var stages = definition.sales().targets().stream().filter(s -> stage >= s.fromMonth() && (s.toMonth() == null || stage <= s.toMonth())).toList();
                    if (stages.size() == 1 && stages.getFirst().target() != null) {
                        target = stages.getFirst().target();
                        basis = "采用工资保存的绩效规则阶段回款目标";
                        issues.remove("回款指标未配置");
                    }
                }
                basis = "入职第" + stage + "个自然月；" + basis;
            }
        }
        if (!confirmed) issues.add("考勤尚未确认，应/实出勤待核定");
        if ("SALES".equals(role) && !manager) {
            var performance = row.calculation().performanceDetail();
            boolean archived = "CONFIRMED".equals(row.statusCode()) || "PAID".equals(row.statusCode());
            var actual = archived && performance != null ? performance.collections() : report.collectionAmount();
            var source = archived ? "按工资快照的结清业绩" : "按本次导出的个人结清回款汇总";
            metrics.add(new PayrollPerformanceExportView.Metric("FULLY_PAID_RECEIPT_BASIS",
                    "整单付清业绩", actual, target, null, source + "；" + basis));
        }
        return new PayrollPerformanceExportView(report.payrollId(), report.payrollRevision(), report.month(), report.employeeCode(), report.employeeName(), report.cityName(),
                report.categories(), report.clothSales(), report.salesAmount(), report.collectionAmount(), report.refundAmount(), target, report.salesTarget(), report.commission(),
                List.copyOf(issues), cityCode, role, entryDate, leaveDate, summary,
                List.copyOf(metrics), basis, report.cityBreakdown(), report.commissionCities());
    }

    static boolean collectionExempt(
            YearMonth period, java.time.LocalDate entryDate, PayrollSchemeDefinition rule) {
        return entryDate != null
                && period.equals(YearMonth.from(entryDate))
                && rule != null
                && "SALES".equals(rule.performanceMode())
                && rule.sales() != null
                && rule.sales().firstMonthExempt();
    }

    static PayrollPerformanceExportView.Summary processSummary(
            PayrollDetailView row, AttendanceRow attendance, Set<String> issues) {
        var snapshot = row.calculation().scheme();
        var definition = snapshot == null ? null : snapshot.scheme().definition();
        var performance = row.calculation().performanceDetail();
        var days = performance == null ? List.<PayrollPerformanceDayView>of() : performance.days();
        boolean complete =
                performance != null
                        && days.stream().allMatch(PayrollPerformanceDayView::evidenceComplete)
                        && (!days.isEmpty()
                                || snapshot != null
                                        && snapshot.assessedDays() == 0
                                        && performance.issues().isEmpty());
        var confirmed = attendance != null && "CONFIRMED".equals(attendance.attendanceStatus());
        var override =
                confirmed && attendance.assessmentOverride() != null
                        ? attendance.assessmentOverride()
                        : performance == null ? null : performance.assessmentOverride();
        Integer actualCheckins =
                complete ? days.stream().mapToInt(PayrollPerformanceDayView::checkins).sum() : null;
        Integer actualVisits =
                complete
                        ? days.stream().mapToInt(PayrollPerformanceDayView::effectiveVisits).sum()
                        : null;
        Integer expectedCheckins =
                complete
                        ? days.stream().mapToInt(d -> d.checkins() + d.missingCheckins()).sum()
                        : null;
        Integer expectedVisits =
                complete
                        ? days.stream().mapToInt(d -> d.effectiveVisits() + d.missingVisits()).sum()
                        : null;
        if (definition != null
                && definition.sales() != null
                && definition.calendar() != null
                && !days.isEmpty()) {
            var dates =
                    days.stream()
                            .map(PayrollPerformanceDayView::date)
                            .collect(java.util.stream.Collectors.toSet());
            var fractions =
                    PayrollProcessAssessment.fractions(
                            definition.calendar().window(),
                            dates,
                            confirmed ? attendance.exceptions() : List.of());
            expectedCheckins =
                    fractions.values().stream()
                            .mapToInt(
                                    f ->
                                            f.multiply(
                                                            BigDecimal.valueOf(
                                                                    definition
                                                                            .sales()
                                                                            .dailyCheckins()))
                                                    .setScale(0, java.math.RoundingMode.CEILING)
                                                    .intValueExact())
                            .sum();
            expectedVisits =
                    fractions.values().stream()
                            .mapToInt(
                                    f ->
                                            f.multiply(
                                                            BigDecimal.valueOf(
                                                                    definition
                                                                            .sales()
                                                                            .dailyVisits()))
                                                    .setScale(0, java.math.RoundingMode.CEILING)
                                                    .intValueExact())
                            .sum();
        }
        if (override != null) {
            if (override.expectedCheckins() != null) expectedCheckins = override.expectedCheckins();
            if (override.expectedVisits() != null) expectedVisits = override.expectedVisits();
            if (override.actualCheckins() != null) actualCheckins = override.actualCheckins();
            if (override.actualVisits() != null) actualVisits = override.actualVisits();
            if (override.actualCheckins() != null || override.actualVisits() != null)
                issues.add("打卡/拜访采用人工核定实绩");
            else if (actualCheckins == null || actualVisits == null)
                issues.add("已有缺失次数核定，实际总次数待录入，不能由缺失次数反推");
        }
        return new PayrollPerformanceExportView.Summary(
                confirmed && attendance.expectedDays() != null
                        ? BigDecimal.valueOf(attendance.expectedDays())
                        : null,
                confirmed ? attendance.actualDays() : null,
                expectedCheckins,
                actualCheckins,
                expectedVisits,
                actualVisits,
                performance == null || performance.processPay() == null
                        ? null
                        : performance.processDeduction(),
                collectionDeduction(performance));
    }

    private static BigDecimal collectionDeduction(PayrollPerformanceResultView performance) {
        if (performance == null || performance.collectionBudget() == null || performance.collectionPay() == null)
            return null;
        return performance.collectionBudget().subtract(performance.collectionPay()).max(BigDecimal.ZERO);
    }
}
