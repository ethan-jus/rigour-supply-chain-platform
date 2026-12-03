package com.rigour.hr.application.service;

import com.rigour.erp.api.v1.model.*;
import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.api.v1.model.PayrollCommissionReviewView.OrderIssue;
import com.rigour.hr.application.port.out.*;
import com.rigour.hr.application.port.out.HrPayrollStore.DepartmentDate;
import com.rigour.hr.application.port.out.HrPayrollStore.DepartmentEvidence;
import com.rigour.hr.application.port.out.HrPayrollStore.DepartmentInstant;
import com.rigour.hr.application.service.ConfiguredCommissionResult.LineKey;
import com.rigour.hr.domain.payroll.SalarySchemeCalculator;
import com.rigour.order.api.v1.model.OrderPayrollLineView;

import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.*;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ConfiguredCommissionService {
    private final HrPayrollStore payroll;
    private final HrPayrollSource source;
    private PayrollRuleResolver rules;

    @org.springframework.beans.factory.annotation.Autowired
    void setRules(PayrollRuleResolver rules) {
        this.rules = rules;
    }

    public ConfiguredCommissionService(HrPayrollStore payroll, HrPayrollSource source) {
        this.payroll = payroll;
        this.source = source;
    }

    ConfiguredCommissionResult calculate(
            String tenant,
            PayrollEmployeeView employee,
            YearMonth month,
            PayrollSchemeVersionView selected,
            List<PayrollSchemeVersionView> versions,
            List<OrderPayrollLineView> facts,
            List<PayrollRuleView> assignments) {
        return calculate(tenant, employee, month, selected, versions, facts, assignments, null, null);
    }

    record SettlementSales(List<OrderPayrollLineView> lines, List<String> issues, List<OrderIssue> orderIssues) {
        SettlementSales(List<OrderPayrollLineView> lines, List<String> issues) {
            this(lines, issues, List.of());
        }
    }

    static SettlementSales settlementSales(
            PayrollSettlementAttribution.Result settlement, List<OrderPayrollLineView> original) {
        var originalByOrder = new HashMap<String, OrderPayrollLineView>();
        original.forEach(line -> originalByOrder.putIfAbsent(line.orderId(), line));
        var acceptedIds = settlement.evidence().stream().map(PayrollCollectionEvidenceView::sourceId)
                .collect(Collectors.toSet());
        var lines = new ArrayList<OrderPayrollLineView>();
        var issues = new ArrayList<>(settlement.issues());
        var orderIssues = new ArrayList<>(settlement.orderIssues());
        for (var row : settlement.rows()) {
            if (!acceptedIds.contains("FULL:" + row.orderId())) continue;
            var known = originalByOrder.get(row.orderId());
            LocalDate orderDate = row.orderDate() == null && known != null ? known.orderDate() : row.orderDate();
            Long department = row.originalDepartmentId() == null && known != null
                    ? known.departmentId() : row.originalDepartmentId();
            var orderAtUtc = row.orderAtUtc();
            if (orderAtUtc == null && known != null && Objects.equals(row.originalEmployeeCode(), known.employeeCode()))
                orderAtUtc = known.orderAtUtc();
            if (orderDate == null || row.originalEmployeeCode() == null || row.originalEmployeeCode().isBlank()) {
                String message = "订单日期或原销售归属缺失，无法匹配提成规则";
                issues.add(row.orderNo() + "：" + message);
                orderIssues.add(PayrollSettlementAttribution.orderIssue(row, "ORIGINAL_SALE_UNVERIFIED", message));
                continue;
            }
            if (row.lines().isEmpty() || row.lines().stream().anyMatch(line -> line.lineId() == null
                    || line.lineId().isBlank())
                    || row.lines().stream().map(line -> line.lineId()).distinct().count() != row.lines().size()) {
                String message = "整单付清商品明细缺失或重复，无法计提";
                issues.add(row.orderNo() + "：" + message);
                orderIssues.add(PayrollSettlementAttribution.orderIssue(row, "ORDER_LINES_UNVERIFIED", message));
                continue;
            }
            BigDecimal total = row.lines().stream().anyMatch(line -> line.lineAmount() == null
                    || line.lineAmount().signum() < 0) ? null
                    : row.lines().stream().map(line -> line.lineAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
            for (var line : row.lines()) {
                lines.add(new OrderPayrollLineView(line.lineId(), row.orderId(), row.orderNo(),
                        row.originalEmployeeCode(), row.orderCityCode(), department, line.productId(),
                        line.productVariantId(), line.productName(), line.unit(), orderDate, line.quantity(),
                        line.lineAmount(), total, row.orderAmount(), row.verifiedPaidAmount(), row.fullyPaidDate(),
                        row.refundedAmount(), null, row.qualityStatus(), orderAtUtc));
            }
        }
        return new SettlementSales(List.copyOf(lines), List.copyOf(issues), List.copyOf(orderIssues));
    }

    record ExportEvidence(Map<Long, ErpPayrollProductView> products, Map<Long, ErpPayrollCategoryView> categories,
            Map<String, Set<String>> released, PayrollRuleResolver.CommissionCatalog catalog,
            Map<DepartmentDate, DepartmentEvidence> departments, Map<String, RosterMatch> rosterDepartments,
            Map<DepartmentInstant, Long> orderTimeDepartments) {}

    ExportEvidence exportEvidence(String tenant, YearMonth month, Map<String, List<OrderPayrollLineView>> lines,
            List<PayrollRuleView> assignments) {
        return exportEvidence(tenant, month, lines, assignments, List.of());
    }

    ExportEvidence exportEvidence(String tenant, YearMonth month, Map<String, List<OrderPayrollLineView>> lines,
            List<PayrollRuleView> assignments, List<OrderPayrollLineView> settledSales) {
        var paid = lines.values().stream().flatMap(List::stream).filter(fact -> paidInMonth(month, fact)).toList();
        var lineIds = new HashMap<String, List<String>>();
        lines.forEach((code, facts) -> {
            var ids = facts.stream().filter(fact -> paidInMonth(month, fact)).map(OrderPayrollLineView::lineId)
                    .filter(Objects::nonNull).distinct().toList();
            if (!ids.isEmpty()) lineIds.put(code, ids);
        });
        var released = lineIds.isEmpty() ? Map.<String, Set<String>>of()
                : payroll.releasedForCalculation(tenant, lineIds, month.toString());
        var managersByCity = new HashMap<String, List<PayrollRuleView>>();
        assignments.forEach(assignment -> managersByCity
                .computeIfAbsent(assignment.data().cityCode(), code -> new ArrayList<>()).add(assignment));
        var dates = new HashSet<DepartmentDate>();
        for (var fact : paid) {
            addDepartmentDates(dates, fact.employeeCode(), fact);
            if (fact.orderDate() == null) continue;
            var managers = assignmentsAt(managersByCity.getOrDefault(fact.cityCode(), List.of()),
                    fact.cityCode(), fact.orderDate());
            if (managers.size() == 1) addDepartmentDates(dates, managers.getFirst().data().employeeCode(), fact);
        }
        var departments = dates.isEmpty() ? Map.<DepartmentDate, DepartmentEvidence>of()
                : payroll.payrollDepartmentEvidenceAt(tenant, dates);
        return new ExportEvidence(products(tenant, paid), paid.isEmpty() ? Map.of() : categories(tenant), released,
                paid.isEmpty() || rules == null ? null : rules.commissionCatalog(tenant), departments,
                rules == null ? Map.of() : rosterDepartments(tenant, settledSales, departments),
                rules == null ? Map.of() : orderTimeDepartments(tenant, paid, departments));
    }

    private static void addDepartmentDates(Set<DepartmentDate> dates, String employee, OrderPayrollLineView line) {
        if (employee == null) return;
        if (line.orderDate() != null) dates.add(new DepartmentDate(employee, line.orderDate()));
        dates.add(new DepartmentDate(employee, line.fullyPaidDate()));
    }

    private static boolean paidInMonth(YearMonth month, OrderPayrollLineView fact) {
        return fact.fullyPaidDate() != null && month.equals(YearMonth.from(fact.fullyPaidDate()));
    }

    private Map<Long, ErpPayrollProductView> products(String tenant, List<OrderPayrollLineView> facts) {
        var variants = facts.stream().map(OrderPayrollLineView::productVariantId)
                .filter(Objects::nonNull).distinct().toList();
        var products = new HashMap<Long, ErpPayrollProductView>();
        for (int i = 0; i < variants.size(); i += 100)
            source.productsByVariants(tenant, variants.subList(i, Math.min(i + 100, variants.size())))
                    .forEach(p -> products.put(p.productVariantId(), p));
        return products;
    }

    private Map<Long, ErpPayrollCategoryView> categories(String tenant) {
        return source.productCategories(tenant).stream()
                .collect(Collectors.toMap(ErpPayrollCategoryView::id, c -> c));
    }

    private Long departmentAt(String tenant, String employee, LocalDate date, ExportEvidence evidence) {
        if (evidence == null) return payroll.payrollDepartmentAt(tenant, employee, date);
        var match = evidence.departments().get(new DepartmentDate(employee, date));
        return match == null ? null : match.departmentId();
    }

    ConfiguredCommissionResult calculate(String tenant, PayrollEmployeeView employee, YearMonth month,
            PayrollSchemeVersionView selected, List<PayrollSchemeVersionView> versions,
            List<OrderPayrollLineView> facts, List<PayrollRuleView> assignments, ExportEvidence evidence) {
        return calculate(tenant, employee, month, selected, versions, facts, assignments, evidence, null);
    }

    ConfiguredCommissionResult calculate(String tenant, PayrollEmployeeView employee, YearMonth month,
            PayrollSchemeVersionView selected, List<PayrollSchemeVersionView> versions,
            List<OrderPayrollLineView> facts, List<PayrollRuleView> assignments, ExportEvidence evidence,
            SettlementSales settlementSales) {
        List<String> issues = new ArrayList<>();
        if (settlementSales != null) issues.addAll(settlementSales.issues());
        List<PayrollCommissionDetailView> details = new ArrayList<>();
        var orderIssues = settlementSales == null ? List.<OrderIssue>of() : settlementSales.orderIssues();
        var traceEvidence = new HashMap<LineKey, MatchDiagnostic>();
        Map<String, HistoricalFallback> historical = new HashMap<>();
        // 只有已整单付清的订单进入计提，未付清商品也不要求提前匹配经济标准。
        facts = facts.stream().filter(fact -> paidInMonth(month, fact)).toList();
        var sales = settlementSales == null
                ? facts.stream().filter(fact -> employee.employeeCode().equals(fact.employeeCode())).toList()
                : settlementSales.lines();
        if (facts.isEmpty() && sales.isEmpty())
            return new ConfiguredCommissionResult(
                    BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.copyOf(issues), Map.of(), orderIssues);
        var paid = settlementSales == null ? facts
                : java.util.stream.Stream.concat(facts.stream(), sales.stream()).toList();
        var released = evidence == null ? payroll.releasedForCalculation(tenant, employee.employeeCode(), month.toString())
                : evidence.released().getOrDefault(employee.employeeCode(), Set.of());
        var products = evidence == null ? products(tenant, paid) : evidence.products();
        var categories = evidence == null ? categories(tenant) : evidence.categories();
        boolean useComponentRules = rules != null && "RESOLVED".equals(selected.status());
        var salesDepartments = useComponentRules
                ? evidence == null ? salesDepartments(tenant, sales) : evidence.departments()
                : Map.<DepartmentDate, DepartmentEvidence>of();
        var rosterDepartments = useComponentRules && settlementSales != null
                ? evidence == null ? rosterDepartments(tenant, sales, salesDepartments) : evidence.rosterDepartments()
                : Map.<String, RosterMatch>of();
        var orderTimeDepartments = useComponentRules
                ? evidence == null ? orderTimeDepartments(tenant, sales, salesDepartments) : evidence.orderTimeDepartments()
                : Map.<DepartmentInstant, Long>of();
        var payerOrders = settlementSales == null ? Set.<String>of()
                : sales.stream().map(OrderPayrollLineView::orderId).collect(Collectors.toSet());
        if (settlementSales != null) {
            for (var fact : sales) {
                var diagnostic = matchDiagnostic(traceEvidence, fact, "SALES", employee.employeeCode(), payerOrders);
                if (released.contains(fact.lineId() + "|SALES")) {
                    diagnostic.issueCode = "ALREADY_RELEASED";
                    issues.add(fact.orderNo() + "：销售提成已在其他工资计提，请核对原工资单");
                    pending(fact, "SALES", "销售提成已在其他工资计提，请核对原工资单", details);
                    continue;
                }
                addSales(tenant, month, selected, versions, fact, products, categories,
                        released, details, issues, historical, evidence, salesDepartments, diagnostic,
                        rosterDepartments.get(fact.lineId()), orderTimeDepartments);
            }
        }
        for (var fact : facts) {
            if (settlementSales == null && employee.employeeCode().equals(fact.employeeCode()))
                addSales(tenant, month, selected, versions, fact, products, categories,
                        released, details, issues, historical, evidence, salesDepartments,
                        matchDiagnostic(traceEvidence, fact, "SALES", employee.employeeCode(), payerOrders), null,
                        orderTimeDepartments);
            // Only this employee's possible managerial entitlement can block their payroll.
            // Other managers' assignment conflicts must not invalidate earned sales commission.
            boolean possibleManager = java.util.stream.Stream.of(fact.orderDate(), fact.fullyPaidDate())
                    .filter(Objects::nonNull)
                    .flatMap(date -> assignmentsAt(assignments, fact.cityCode(), date).stream())
                    .anyMatch(row -> employee.employeeCode().equals(row.data().employeeCode()));
            if (!possibleManager) continue;
            var atOrder = assignmentsAt(assignments, fact.cityCode(), fact.orderDate());
            if (atOrder.size() > 1) {
                issues.add(fact.orderNo() + "：订单日城市总任职重叠");
                continue;
            }
            if (atOrder.isEmpty()) continue;
            String original = atOrder.getFirst().data().employeeCode();
            var diagnostic = matchDiagnostic(traceEvidence, fact, "CITY_MANAGER", employee.employeeCode(), payerOrders);
            var managerDepartment = departmentAt(tenant, original, fact.orderDate(), evidence);
            diagnostic.lookup(managerDepartment, "CITY_MANAGER_ASSIGNMENT", fact.orderDate());
            int orderIssuesBefore = issues.size();
            var execution =
                    execution(
                            tenant,
                            original,
                            managerDepartment,
                            fact.orderDate(),
                            selected,
                            versions,
                            issues,
                            fact.orderNo(), evidence);
            if (execution == null) {
                if (original.equals(employee.employeeCode())) {
                    diagnostic.issueCode = ruleFailure(issues, orderIssuesBefore, "ORDER_DATE_RULE_UNCONFIGURED");
                    issues.add(fact.orderNo() + "：订单发生时城市总提成规则未配置，需核定存量订单政策");
                    pending(fact, "CITY_MANAGER", "订单发生时城市总提成规则未配置", details);
                }
                continue;
            }
            var date =
                    "FULLY_PAID_DATE"
                                    .equals(
                                            execution
                                                    .definition()
                                                    .commission()
                                                    .managerAttribution())
                            ? fact.fullyPaidDate()
                            : fact.orderDate();
            if (date == null) continue;
            var recipients = assignmentsAt(assignments, fact.cityCode(), date);
            if (recipients.stream().noneMatch(row ->
                    employee.employeeCode().equals(row.data().employeeCode()))) continue;
            if (recipients.size() != 1) {
                issues.add(fact.orderNo() + "：归属时点城市总任职缺失或重叠");
                continue;
            }
            if (employee.employeeCode().equals(recipients.getFirst().data().employeeCode()))
                add(
                        tenant,
                        month,
                        "CITY_MANAGER",
                        fact,
                        execution,
                        versions,
                        products,
                        categories,
                        released,
                        details,
                        issues, evidence, null, diagnostic);
        }
        var metadata = rules == null ? Map.<String, PayrollAppliedRuleView>of()
                : evidence == null ? rules.metadata(tenant) : evidence.catalog().metadata();
        var byManagerLine = facts.stream().collect(Collectors.toMap(
                OrderPayrollLineView::lineId, f -> f, (a, b) -> a));
        var bySalesLine = sales.stream().collect(Collectors.toMap(
                OrderPayrollLineView::lineId, f -> f, (a, b) -> a));
        var diagnostics = new HashMap<LineKey, PayrollCommissionDiagnosticView>();
        details.replaceAll(
                d -> {
                    var t = d.trace();
                    var fact = ("SALES".equals(d.recipientRoleCode()) ? bySalesLine : byManagerLine)
                            .get(d.sourceLineId());
                    var p = products.get(t.variantId());
                    var key = new LineKey(d.sourceLineId(), d.recipientRoleCode());
                    var diagnostic = traceEvidence.get(key);
                    if (diagnostic != null) diagnostics.put(key, diagnostic.view(p == null ? null : p.variantCode(), metadata));
                    var product =
                            p == null
                                    ? null
                                    : new PayrollProductSnapshotView(
                                            p.productId(),
                                            p.productVariantId(),
                                            p.productCode(),
                                            p.variantCode(),
                                            p.specification(),
                                            p.categoryId(),
                                            p.categoryName(),
                                            categoryPath(p.categoryId(), categories));
                    var trace =
                            new PayrollCommissionTraceView(
                                    t.orderId(),
                                    t.cityCode(),
                                    t.variantId(),
                                    t.baseAmount(),
                                    t.rate(),
                                    t.method(),
                                    t.fullyPaidDate(),
                                    t.refundedAmount(),
                                    t.ruleCode(),
                                    t.schemeVersionId(),
                                    t.originalLineId(),
                                    product,
                                    t.schemeVersionId() == null
                                            ? null
                                            : metadata.get(t.schemeVersionId()),
                                    fact.orderDate(),
                                    new com.rigour.hr.api.v1.model.PayrollOrderSettlementView(
                                            fact.orderAmount(),
                                            fact.paidAmount(),
                                            fact.refundedAmount(),
                                            month.atEndOfMonth()),
                                    // Fully-paid goods receipts are allocated by line value, even
                                    // when the commission itself is based on quantity.
                                    baseAmount(
                                            fact, null, new ArrayList<>()));
                    var legacy = historical.get(d.sourceLineId());
                    return new PayrollCommissionDetailView(
                            d.sourceLineId(),
                            d.recipientRoleCode(),
                            d.orderNo(),
                            d.productName(),
                            d.unitCode(),
                            d.quantity(),
                            d.ruleId(),
                            d.ruleName(),
                            d.ruleRevision(),
                            d.accrued(),
                            d.released(),
                            d.message() + (legacy != null && d.released() != null
                                    && "SALES".equals(d.recipientRoleCode())
                                    ? legacy.message(settlementSales != null) : ""),
                            d.sourceEmployeeCode(),
                            trace);
                });
        return new ConfiguredCommissionResult(
                SalarySchemeCalculator.money(
                        details.stream()
                                .map(PayrollCommissionDetailView::released)
                                .filter(Objects::nonNull)
                                .reduce(BigDecimal.ZERO, BigDecimal::add)),
                BigDecimal.ZERO,
                List.copyOf(details),
                List.copyOf(new LinkedHashSet<>(issues)), Map.copyOf(diagnostics), orderIssues);
    }

    private static MatchDiagnostic matchDiagnostic(Map<LineKey, MatchDiagnostic> evidence, OrderPayrollLineView fact,
                                                   String role, String recipient, Set<String> payerOrders) {
        return evidence.computeIfAbsent(new LineKey(fact.lineId(), role), key -> new MatchDiagnostic(
                fact, recipient, fact.orderId() != null && payerOrders.contains(fact.orderId()) ? recipient : null));
    }

    private static final class MatchDiagnostic {
        private final OrderPayrollLineView fact;
        private final String recipient;
        private final String payer;
        private Long department;
        private String source;
        private LocalDate ruleDate;
        private PayrollSchemeVersionView rule;
        private String issueCode;

        private MatchDiagnostic(OrderPayrollLineView fact, String recipient, String payer) {
            this.fact = fact;
            this.recipient = recipient;
            this.payer = payer;
        }

        void lookup(Long department, String source, LocalDate date) {
            this.department = department;
            this.source = department == null ? null : source;
            ruleDate = date;
        }

        PayrollCommissionDiagnosticView view(String skuCode, Map<String, PayrollAppliedRuleView> metadata) {
            var matchedRule = rule == null ? null : metadata.get(rule.id());
            return new PayrollCommissionDiagnosticView(fact.employeeCode(), recipient, payer, department, source,
                    fact.orderDate(), fact.fullyPaidDate(), ruleDate, rule == null ? null : rule.id(),
                    rule == null ? null : rule.version(), matchedRule == null ? null : matchedRule.ruleCode(),
                    skuCode, issueCode, fact.orderAtUtc());
        }
    }

    private static String ruleFailure(List<String> issues, int fromIndex, String fallback) {
        for (String issue : issues.subList(fromIndex, issues.size())) {
            if (issue.endsWith("：提成规则已停用，请启用或配置替代规则")) return "RULE_DISABLED";
            if (issue.endsWith("：提成规则存在多条冲突配置")) return "RULE_CONFLICT";
        }
        return fallback;
    }

    private Map<DepartmentDate, DepartmentEvidence> salesDepartments(String tenant, List<OrderPayrollLineView> sales) {
        var dates = new HashSet<DepartmentDate>();
        for (var line : sales) addDepartmentDates(dates, line.employeeCode(), line);
        return dates.isEmpty() ? Map.of() : payroll.payrollDepartmentEvidenceAt(tenant, dates);
    }

    private Map<DepartmentInstant, Long> orderTimeDepartments(String tenant, List<OrderPayrollLineView> sales,
            Map<DepartmentDate, DepartmentEvidence> departments) {
        var instants = new HashSet<DepartmentInstant>();
        for (var sale : sales) {
            if (sale.departmentId() != null) continue;
            var match = departments.get(new DepartmentDate(sale.employeeCode(), sale.orderDate()));
            if (match == null || match.departmentCount() < 2 || match.beforeEntryDate()) continue;
            var instant = orderInstant(sale);
            if (instant != null) instants.add(instant);
        }
        return instants.isEmpty() ? Map.of() : payroll.payrollDepartmentsAtOrderTime(tenant, instants);
    }

    private static DepartmentInstant orderInstant(OrderPayrollLineView sale) {
        var originalTime = sale.orderAtUtc();
        return originalTime != null && originalTime.plusHours(8).toLocalDate().equals(sale.orderDate())
                ? new DepartmentInstant(sale.employeeCode(), originalTime) : null;
    }

    private record RosterMatch(Long departmentId, String issueCode) {}

    private Map<String, RosterMatch> rosterDepartments(String tenant, List<OrderPayrollLineView> settledSales,
            Map<DepartmentDate, DepartmentEvidence> assignments) {
        var candidates = settledSales.stream().filter(fact -> {
            if (fact.departmentId() != null || fact.orderDate() == null || fact.fullyPaidDate() == null) return false;
            var atOrder = assignments.get(new DepartmentDate(fact.employeeCode(), fact.orderDate()));
            var atPayment = assignments.get(new DepartmentDate(fact.employeeCode(), fact.fullyPaidDate()));
            return atOrder != null && atOrder.departmentCount() == 0 && !atOrder.leftBeforeDate()
                    && atPayment != null && atPayment.departedWithoutDepartment();
        }).toList();
        if (candidates.isEmpty()) return Map.of();
        var dates = candidates.stream().map(fact -> new DepartmentDate(fact.employeeCode(), fact.orderDate()))
                .collect(Collectors.toSet());
        var roster = payroll.commissionRosterDepartments(tenant, dates);
        if (roster.isEmpty()) return Map.of();

        Map<String, String> cityNames;
        boolean citySourceUnavailable = false;
        try {
            cityNames = source.orderCityNames(tenant);
        } catch (RuntimeException unavailable) {
            LoggerFactory.getLogger(getClass()).warn("Commission roster city could not be corroborated by CRM", unavailable);
            cityNames = Map.of();
            citySourceUnavailable = true;
        }
        var matches = new HashMap<String, RosterMatch>();
        for (var fact : candidates) {
            var original = roster.get(new DepartmentDate(fact.employeeCode(), fact.orderDate()));
            if (original == null) continue;
            String orderCity = fact.cityCode() == null ? null : cityNames.get(fact.cityCode());
            if (citySourceUnavailable) matches.put(fact.lineId(), new RosterMatch(null, "ORDER_CITY_EVIDENCE_UNAVAILABLE"));
            else if (orderCity == null || orderCity.isBlank())
                matches.put(fact.lineId(), new RosterMatch(null, "ORDER_CITY_EVIDENCE_MISSING"));
            else if (cityNameWithoutSuffix(orderCity).equals(cityNameWithoutSuffix(original.sourceCity())))
                matches.put(fact.lineId(), new RosterMatch(original.departmentId(), null));
            else matches.put(fact.lineId(), new RosterMatch(null, "ORDER_ROSTER_CITY_MISMATCH"));
        }
        return Map.copyOf(matches);
    }

    private static String cityNameWithoutSuffix(String name) {
        String trimmed = name.strip();
        return trimmed.endsWith("市") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private record SalesRuleDepartments(Long orderDepartment, String orderSource, DepartmentEvidence order, DepartmentEvidence paid) {
        boolean useOrderDepartmentAfterDeparture() {
            return orderDepartment != null && order != null && !order.leftBeforeDate()
                    && paid != null && paid.departedWithoutDepartment();
        }

        Long departmentAtPayment() {
            if (useOrderDepartmentAfterDeparture()) return orderDepartment;
            return paid == null ? null : paid.departmentId();
        }

        String paidSource() {
            if (!useOrderDepartmentAfterDeparture()) return "PAID_DATE_ASSIGNMENT";
            return switch (orderSource) {
                case "VERIFIED_ROSTER_CITY", "ORDER_TIME_ASSIGNMENT" -> orderSource;
                default -> "ORDER_DEPARTMENT_AFTER_DEPARTURE";
            };
        }
    }

    private record HistoricalFallback(String reason, boolean useOrderDepartment) {
        String message(boolean byPaymentOwner) {
            String standard = useOrderDepartment ? "，按订单部门整单付清日有效规则取值"
                    : byPaymentOwner ? "，按原销售人员整单付清日任职部门及有效规则取值"
                    : "，按整单付清日任职部门及有效规则取值，保留订单原销售归属";
            return "；历史订单补算：" + reason + standard;
        }
    }

    private void addSales(String tenant, YearMonth month, PayrollSchemeVersionView selected,
            List<PayrollSchemeVersionView> versions, OrderPayrollLineView fact,
            Map<Long, ErpPayrollProductView> products, Map<Long, ErpPayrollCategoryView> categories,
            Set<String> released, List<PayrollCommissionDetailView> details, List<String> issues,
            Map<String, HistoricalFallback> historical, ExportEvidence evidence,
            Map<DepartmentDate, DepartmentEvidence> salesDepartments, MatchDiagnostic diagnostic,
            RosterMatch rosterMatch, Map<DepartmentInstant, Long> orderTimeDepartments) {
        if (released.contains(fact.lineId() + "|SALES")) return;
        int issueCount = issues.size();
        Long orderDepartment = fact.departmentId();
        String orderSource = orderDepartment == null ? "ORDER_DATE_ASSIGNMENT" : "ORDER_ATTRIBUTION";
        var orderMatch = salesDepartments.get(new DepartmentDate(fact.employeeCode(), fact.orderDate()));
        if (orderDepartment == null) {
            if (orderMatch != null && orderMatch.departmentCount() > 1) {
                var instant = orderInstant(fact);
                orderDepartment = instant == null ? null : orderTimeDepartments.get(instant);
                if (orderDepartment == null) {
                    String message = "下单日期原销售人员任职部门不唯一";
                    diagnostic.lookup(null, null, fact.orderDate());
                    diagnostic.issueCode = "ORDER_DEPARTMENT_AMBIGUOUS";
                    issues.add(fact.orderNo() + "：" + message);
                    pending(fact, "SALES", message, details);
                    return;
                }
                orderSource = "ORDER_TIME_ASSIGNMENT";
            } else {
                orderDepartment = rules != null && "RESOLVED".equals(selected.status())
                        ? orderMatch == null ? null : orderMatch.departmentId()
                        : departmentAt(tenant, fact.employeeCode(), fact.orderDate(), evidence);
            }
        }
        if (orderDepartment == null && rosterMatch != null && rosterMatch.departmentId() != null) {
            orderDepartment = rosterMatch.departmentId();
            orderSource = "VERIFIED_ROSTER_CITY";
        }
        var departments = new SalesRuleDepartments(orderDepartment, orderSource, orderMatch,
                salesDepartments.get(new DepartmentDate(fact.employeeCode(), fact.fullyPaidDate())));
        diagnostic.lookup(orderDepartment, orderSource, fact.orderDate());
        var execution =
                execution(
                        tenant,
                        fact.employeeCode(),
                        orderDepartment,
                        fact.orderDate(),
                        selected,
                        versions,
                        issues,
                        fact.orderNo(), evidence);
        // 已确认的存量销售订单口径：只有订单日确实没有政策时，才允许使用
        // 付清日生效且明确按付清日期取值的政策。停用、冲突不能视为未配置。
        boolean missingOnly = issues.size() > issueCount
                && issues.subList(issueCount, issues.size()).stream()
                .allMatch(i -> i.equals(fact.orderNo() + "：提成规则未配置"));
        if (execution == null && missingOnly) {
            int paidIssuesBefore = issues.size();
            var paidPolicy = execution(tenant, fact.employeeCode(),
                    departments.departmentAtPayment(),
                    fact.fullyPaidDate(), selected, versions, issues, fact.orderNo(), evidence);
            if (paidPolicy != null && "FULLY_PAID_DATE".equals(paidPolicy.definition().commission().standardDate())
                    && (orderDepartment == null
                            || fact.orderDate().isBefore(paidPolicy.definition().effectiveFrom()))) {
                execution = paidPolicy;
                historical.put(fact.lineId(), new HistoricalFallback(orderDepartment == null
                        ? "订单日任职部门未记录" : "订单日未配置政策", departments.useOrderDepartmentAfterDeparture()));
                issues.subList(issueCount, issues.size()).removeIf(i -> i.equals(fact.orderNo() + "：提成规则未配置"));
            } else {
                String paidIssue = ruleFailure(issues, paidIssuesBefore, null);
                if (paidIssue != null) {
                    diagnostic.lookup(departments.departmentAtPayment(), departments.paidSource(), fact.fullyPaidDate());
                    diagnostic.issueCode = paidIssue;
                }
            }
        }
        if (execution == null && diagnostic.issueCode == null) {
            String orderIssue = orderDepartment == null ? "ORDER_DEPARTMENT_MISSING" : "ORDER_DATE_RULE_UNCONFIGURED";
            if (orderDepartment == null && orderMatch != null && orderMatch.beforeEntryDate())
                orderIssue = "ORDER_BEFORE_HIRE";
            if (orderDepartment == null && rosterMatch != null && rosterMatch.issueCode() != null)
                orderIssue = rosterMatch.issueCode();
            diagnostic.issueCode = ruleFailure(issues, issueCount, orderIssue);
        }
        add(
                tenant,
                month,
                "SALES",
                fact,
                execution,
                versions,
                products,
                categories,
                released,
                details,
                issues, evidence, departments, diagnostic);
    }

    private PayrollSchemeVersionView execution(
            String tenant,
            String employee,
            Long department,
            LocalDate date,
            PayrollSchemeVersionView template,
            List<PayrollSchemeVersionView> versions,
            List<String> issues,
            String orderNo, ExportEvidence evidence) {
        if (rules == null || !"RESOLVED".equals(template.status()))
            return PayrollSchemeSelector.select(versions, employee, department, date).orElse(null);
        try {
            var row = (evidence == null ? rules.commission(tenant, department, date)
                    : evidence.catalog().commission(department, date)).orElse(null);
            if (row == null) return null;
            var d = template.definition();
            var c = row.definition();
            var snapshot =
                    new PayrollSchemeDefinition(
                            c.name(),
                            d.role(),
                            List.of(),
                            List.of(employee),
                            c.effectiveFrom(),
                            c.effectiveTo(),
                            d.baseSalary(),
                            d.performanceBase(),
                            d.performanceMode(),
                            d.sales(),
                            d.manager(),
                            d.calendar(),
                            d.proration(),
                            d.allowances(),
                            c.commission(),
                            "按提成规则生效日期匹配",
                            new PayrollRuleReferences(null, null, row.id(), null, null));
            return new PayrollSchemeVersionView(
                    row.id(),
                    row.ruleId(),
                    row.version(),
                    row.version(),
                    "RESOLVED",
                    snapshot,
                    row.reason(),
                    row.createdBy(),
                    null,
                    row.createdTime(),
                    null);
        } catch (IllegalArgumentException conflict) {
            issues.add(orderNo + "：" + conflict.getMessage());
            return null;
        }
    }

    private void add(
            String tenant,
            YearMonth month,
            String role,
            OrderPayrollLineView f,
            PayrollSchemeVersionView execution,
            List<PayrollSchemeVersionView> versions,
            Map<Long, ErpPayrollProductView> products,
            Map<Long, ErpPayrollCategoryView> categories,
            Set<String> released,
            List<PayrollCommissionDetailView> details,
            List<String> issues, ExportEvidence evidence, SalesRuleDepartments salesDepartments,
            MatchDiagnostic diagnostic) {
        int before = details.size(), issueCount = issues.size();
        addResolved(
                tenant,
                month,
                role,
                f,
                execution,
                versions,
                products,
                categories,
                released,
                details,
                issues, evidence, salesDepartments, diagnostic);
        if (details.size() == before && issues.size() > issueCount)
            pending(f, role, String.join("；", issues.subList(issueCount, issues.size())), details);
    }

    private static void pending(
            OrderPayrollLineView f,
            String role,
            String message,
            List<PayrollCommissionDetailView> details) {
        details.add(
                new PayrollCommissionDetailView(
                        f.lineId(),
                        role,
                        f.orderNo(),
                        f.productName(),
                        f.unitCode(),
                        f.quantity(),
                        null,
                        null,
                        0,
                        null,
                        null,
                        message,
                        f.employeeCode(),
                        new PayrollCommissionTraceView(
                                f.orderId(),
                                f.cityCode(),
                                f.productVariantId(),
                                null,
                                null,
                                null,
                                f.fullyPaidDate(),
                                f.refundedAmount(),
                                null,
                                null,
                                f.lineId())));
    }

    private static String categoryPath(Long id, Map<Long, ErpPayrollCategoryView> categories) {
        var names = new ArrayList<String>();
        var visited = new HashSet<Long>();
        while (id != null && visited.add(id)) {
            var category = categories.get(id);
            if (category == null) break;
            names.addFirst(category.name());
            id = category.parentId();
        }
        return String.join(" / ", names);
    }

    private void addResolved(
            String tenant,
            YearMonth month,
            String role,
            OrderPayrollLineView f,
            PayrollSchemeVersionView execution,
            List<PayrollSchemeVersionView> versions,
            Map<Long, ErpPayrollProductView> products,
            Map<Long, ErpPayrollCategoryView> categories,
            Set<String> released,
            List<PayrollCommissionDetailView> details,
            List<String> issues, ExportEvidence evidence, SalesRuleDepartments salesDepartments,
            MatchDiagnostic diagnostic) {
        if (released.contains(f.lineId() + "|" + role)) return;
        if (execution == null) {
            issues.add(f.orderNo() + "：历史提成规则待配置");
            return;
        }
        var policy = execution.definition().commission();
        LocalDate standardDate =
                "FULLY_PAID_DATE".equals(policy.standardDate()) ? f.fullyPaidDate() : f.orderDate();
        if (standardDate == null) return;
        boolean departureFallback = false;
        int standardIssuesBefore = issues.size();
        String standardIssue = "RULE_DATE_UNMATCHED";
        PayrollSchemeVersionView standard;
        if (rules != null && "RESOLVED".equals(execution.status())) {
            String policyOwner = execution.definition().employeeCodes().getFirst();
            boolean orderDay = standardDate.equals(f.orderDate());
            Long department;
            if (salesDepartments != null) {
                if (!orderDay && salesDepartments.paid() != null && salesDepartments.paid().departmentCount() > 1) {
                    diagnostic.lookup(null, null, standardDate);
                    diagnostic.issueCode = "PAID_DATE_DEPARTMENT_AMBIGUOUS";
                    issues.add(f.orderNo() + "：付清日期原销售人员任职部门不唯一");
                    return;
                }
                department = orderDay ? salesDepartments.orderDepartment() : salesDepartments.departmentAtPayment();
                departureFallback = !orderDay && salesDepartments.useOrderDepartmentAfterDeparture();
                diagnostic.lookup(department, orderDay ? salesDepartments.orderSource() : salesDepartments.paidSource(),
                        standardDate);
                if (department == null) {
                    standardIssue = orderDay ? "ORDER_DEPARTMENT_MISSING" : "PAID_DATE_DEPARTMENT_MISSING";
                }
            } else {
                // City manager standards use the manager's own employment history.
                department = orderDay && Objects.equals(policyOwner, f.employeeCode()) && f.departmentId() != null
                        ? f.departmentId() : departmentAt(tenant, policyOwner, standardDate, evidence);
                diagnostic.lookup(department, "CITY_MANAGER_ASSIGNMENT", standardDate);
            }
            standard = execution(tenant, policyOwner, department, standardDate, execution, versions, issues,
                    f.orderNo(), evidence);
        } else {
            diagnostic.ruleDate = standardDate;
            if (!execution.definition().employeeCodes().isEmpty()) diagnostic.lookup(null, null, standardDate);
            standard = PayrollSchemeSelector.standard(versions, execution, standardDate);
        }
        if (standard == null) {
            diagnostic.issueCode = ruleFailure(issues, standardIssuesBefore, standardIssue);
            issues.add(f.orderNo() + "：标准日期未匹配提成规则");
            return;
        }
        diagnostic.rule = standard;
        if (standard.definition().commission().rules().stream()
                .noneMatch(r -> role.equals(r.recipientRole()))) return;
        var product = products.get(f.productVariantId());
        if (product == null) {
            diagnostic.issueCode = "PRODUCT_UNMAPPED";
            issues.add(f.orderNo() + "：商品未关联ERP规格");
            return;
        }
        List<PayrollSchemeCommissionRule> candidates = new ArrayList<>();
        int best = Integer.MAX_VALUE;
        boolean explicitlyExcluded = false;
        boolean unmatchedUnit = false;
        for (var rule : standard.definition().commission().rules()) {
            if (!role.equals(rule.recipientRole())) continue;
            int priority;
            if (!rule.variantIds().isEmpty()) {
                // Selected models restrict this row; its category must not act as a fallback.
                if (!rule.variantIds().contains(f.productVariantId())) continue;
                priority = 0;
            } else {
                int categoryDistance =
                        distance(product.categoryId(), rule.categoryIds(), categories);
                if (categoryDistance < 0) continue;
                priority = categoryDistance + 1;
            }
            if ("QUANTITY".equals(rule.method())
                    && (!rule.excluded() || rule.unitCode() != null && !rule.unitCode().isBlank())
                    && !Objects.equals(rule.unitCode(), f.unitCode())) {
                unmatchedUnit = true;
                continue;
            }
            if (rule.excludedVariantIds().contains(f.productVariantId())
                    || distance(product.categoryId(), rule.excludedCategoryIds(), categories)
                            >= 0) {
                explicitlyExcluded = true;
                continue;
            }
            if (priority < best) {
                candidates.clear();
                best = priority;
            }
            if (priority == best) candidates.add(rule);
        }
        // An explicit exception is a configured zero, not a missing commission standard.
        // A separate applicable SKU standard can still take precedence over a category exception.
        if (candidates.isEmpty() && explicitlyExcluded) return;
        if (candidates.size() != 1) {
            diagnostic.issueCode = candidates.isEmpty()
                    ? unmatchedUnit ? "UNIT_UNMATCHED" : "PRODUCT_STANDARD_UNCONFIGURED"
                    : "PRODUCT_RULE_CONFLICT";
            issues.add(
                    f.orderNo()
                            + " / "
                            + f.productName()
                            + "："
                            + (candidates.isEmpty()
                                    ? unmatchedUnit ? "计奖单位未匹配，请维护该订单单位的提成标准" : "提成标准未配置"
                                    : "同级商品规则冲突"));
            return;
        }
        var rule = candidates.getFirst();
        if (rule.excluded()) return;
        if (!"COMPLETE".equals(f.qualityStatus())) {
            diagnostic.issueCode = "ORDER_EVIDENCE_PENDING";
            issues.add(f.orderNo() + "：订单资料待核对");
            return;
        }
        if (f.refundedAmount() != null && f.refundedAmount().signum() > 0) {
            diagnostic.issueCode = "ORDER_REFUND_REVIEW";
            issues.add(f.orderNo() + "：存在退款，请通过工资更正按原人原标准核定");
            return;
        }
        var economic = standard.definition().commission();
        BigDecimal base;
        if ("QUANTITY".equals(rule.method())) {
            if (!Objects.equals(rule.unitCode(), f.unitCode()) || f.quantity() == null) {
                diagnostic.issueCode = "QUANTITY_EVIDENCE_PENDING";
                issues.add(f.orderNo() + "：计奖单位或数量待核对");
                return;
            }
            base = f.quantity();
        } else {
            base = baseAmount(f, economic, issues);
            if (base == null) {
                diagnostic.issueCode = "BASE_AMOUNT_UNVERIFIED";
                return;
            }
        }
        BigDecimal amount =
                SalarySchemeCalculator.money(
                        base.multiply(rule.value())
                                .divide(
                                        "PERCENT".equals(rule.method())
                                                ? new BigDecimal("100")
                                                : BigDecimal.ONE));
        BigDecimal pay =
                f.fullyPaidDate() != null && !f.fullyPaidDate().isAfter(month.atEndOfMonth())
                        ? amount
                        : BigDecimal.ZERO;
        var trace =
                new PayrollCommissionTraceView(
                        f.orderId(),
                        f.cityCode(),
                        f.productVariantId(),
                        base,
                        rule.value(),
                        rule.method(),
                        f.fullyPaidDate(),
                        f.refundedAmount(),
                        rule.code(),
                        standard.id(),
                        f.lineId());
        String name =
                f.productName()
                        + (product.specification() == null ? "" : " / " + product.specification());
        details.add(
                new PayrollCommissionDetailView(
                        f.lineId(),
                        role,
                        f.orderNo(),
                        name,
                        f.unitCode(),
                        f.quantity(),
                        standard.id() + ":" + rule.code(),
                        rule.name(),
                        standard.version(),
                        amount,
                        pay,
                        "规则 "
                                + standard.definition().name()
                                + " v"
                                + standard.version()
                                + "；"
                                + (f.fullyPaidDate() == null
                                        ? "整单未付清，暂不发放"
                                        : "整单付清 " + f.fullyPaidDate())
                                + (departureFallback ? "；原销售已离职，按订单部门付清日有效规则取值" : ""),
                        f.employeeCode(),
                        trace));
    }

    static List<PayrollRuleView> assignmentsAt(
            List<PayrollRuleView> assignments, String city, LocalDate date) {
        return assignments.stream()
                .filter(
                        r ->
                                Objects.equals(city, r.data().cityCode())
                                        && !date.isBefore(r.data().effectiveFrom())
                                        && !date.isAfter(r.data().effectiveTo()))
                .toList();
    }

    private static int distance(
            Long category, List<Long> selected, Map<Long, ErpPayrollCategoryView> categories) {
        Set<Long> visited = new HashSet<>();
        int depth = 0;
        while (category != null && visited.add(category)) {
            if (selected.contains(category)) return depth;
            var node = categories.get(category);
            category = node == null ? null : node.parentId();
            depth++;
        }
        return -1;
    }

    static BigDecimal baseAmount(
            OrderPayrollLineView f, PayrollSchemeCommissionPolicy p, List<String> issues) {
        if (f.orderAmount() == null
                || f.orderLineTotal() == null
                || f.orderLineTotal().signum() <= 0
                || f.lineAmount() == null
                || f.orderAmount().signum() < 0
                || f.lineAmount().signum() < 0) {
            issues.add(f.orderNo() + "：商品回款分摊依据缺失");
            return null;
        }
        return f.orderAmount()
                .multiply(f.lineAmount())
                .divide(f.orderLineTotal(), 12, RoundingMode.HALF_UP);
    }
}
