package com.rigour.hr.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrPayrollComponentStore;
import com.rigour.hr.application.port.out.HrPayrollStore.DepartmentDate;
import com.rigour.hr.application.port.out.HrPayrollStore.DepartmentEvidence;
import com.rigour.hr.application.port.out.HrPayrollStore.DepartmentInstant;
import com.rigour.order.api.v1.model.OrderPayrollLineView;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Isolates beneficiary transfer from the date selecting the commission rate. */
class CommissionTransferCombinationAcceptanceTest {
    final ConfiguredCommissionServiceTest fixture = new ConfiguredCommissionServiceTest();
    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void setup() {
        fixture.setup();
        when(fixture.store.payrollDepartmentAt(anyString(), anyString(), any())).thenAnswer(invocation -> {
            LocalDate date = invocation.getArgument(2);
            return date.isBefore(LocalDate.of(2026, 10, 1)) ? 1L : 2L;
        });
    }

    PayrollComponentVersionView commission(String id, int department, String from, String to,
            String attribution, String standard, String salesRate, String managerRate) {
        var original = fixture.scheme.definition().commission();
        var rules = original.rules().stream()
                .filter(rule -> rule.code().startsWith("NOODLE_"))
                .map(rule -> {
                    ObjectNode node = json.valueToTree(rule);
                    node.put("value", new BigDecimal("SALES".equals(rule.recipientRole()) ? salesRate : managerRate));
                    return json.treeToValue(node, PayrollSchemeCommissionRule.class);
                }).toList();
        return new PayrollComponentVersionView(id, "family-" + department, 1,
                new PayrollComponentDefinition("部门提成", "COMMISSION", "ALL", List.of((long) department),
                        LocalDate.parse(from), LocalDate.parse(to), null, null,
                        new PayrollSchemeCommissionPolicy(attribution, standard, rules), null, null, List.of()),
                "部门交接", "hr", Instant.EPOCH, "PCR-" + id);
    }

    @ParameterizedTest
    @CsvSource({"true,1,80,original-new", "false,2,90,transfer", "true,2,90,transfer"})
    void closingPayerUsesOwnDepartmentOnSettlementDayEvenWhenOrderHasASellerDepartment(
            boolean frozenDepartment, long payerDepartment, String amount, String matchedRule) {
        var line = withoutOrderDepartmentUnlessFrozen(frozenDepartment);
        configureDepartureRules(true);
        var date = new DepartmentDate("B", line.fullyPaidDate());
        doReturn(Map.of(date, new DepartmentEvidence(payerDepartment, 1, false)))
                .when(fixture.store).payrollDepartmentEvidenceAt("t", Set.of(date));
        var month = YearMonth.from(line.fullyPaidDate());
        var collector = new PayrollEmployeeView("B", "回款人", 3L, "回款部门", null,
                LocalDate.of(2026, 1, 1), null, "SALES");
        var settlement = new ConfiguredCommissionService.SettlementSales(List.of(line), List.of());
        var single = fixture.service.calculate("t", collector, month, fixture.scheme, List.of(fixture.scheme),
                List.of(), List.of(), null, settlement);
        var evidence = fixture.service.exportEvidence("t", month, Map.of("B", List.of(line)), List.of(), true);
        var batch = fixture.service.calculate("t", collector, month, fixture.scheme, List.of(fixture.scheme),
                List.of(), List.of(), evidence, settlement);

        assertThat(batch).isEqualTo(single);
        assertThat(single.issues()).isEmpty();
        assertThat(single.released()).isEqualByComparingTo(amount);
        assertThat(single.details()).singleElement().satisfies(detail -> {
            assertThat(detail.sourceEmployeeCode()).isEqualTo("A");
            assertThat(detail.trace().cityCode()).isEqualTo("C");
            assertThat(detail.trace().schemeVersionId()).isEqualTo(matchedRule);
            assertThat(detail.message()).doesNotContain("原销售已离职");
        });
        var snapshot = single.detailsWithDiagnostics().getFirst().trace().diagnostic();
        assertThat(snapshot.originalSellerCode()).isEqualTo("A");
        assertThat(snapshot.recipientEmployeeCode()).isEqualTo("B");
        assertThat(snapshot.closingPayerCode()).isEqualTo("B");
        assertThat(snapshot.departmentId()).isEqualTo(payerDepartment);
        assertThat(snapshot.departmentSource()).isEqualTo("CLOSING_PAYER_ASSIGNMENT");
        assertThat(snapshot.ruleDate()).isEqualTo(line.fullyPaidDate());
        assertThat(snapshot.ruleVersionId()).isEqualTo(matchedRule);
        assertThat(snapshot.ruleCode()).isEqualTo("PCR-" + matchedRule);
        assertThat(snapshot.skuCode()).isEqualTo("SKU1");
        assertThat(snapshot.issueCode()).isNull();
        var hashed = json.valueToTree(single);
        assertThat(hashed.has("diagnostics")).isFalse();
        assertThat(hashed.has("orderIssues")).isFalse();
        assertThat(hashed.path("details").get(0).path("trace").has("diagnostic")).isFalse();
        assertThat(json.valueToTree(single.detailsWithDiagnostics()).get(0).path("trace").has("diagnostic")).isTrue();
        verify(fixture.store, times(2)).payrollDepartmentEvidenceAt(eq("t"), anyCollection());
        verify(fixture.store, never()).payrollDepartmentAt(anyString(), anyString(), any());
    }

    @Test
    void priorOrderWithoutPolicyUsesPaidDateRuleInVerifiedOrderDepartmentAfterSellerLeaves() {
        var line = withoutOrderDepartmentUnlessFrozen(false);
        configureDepartureRules(false);
        mockHistoricalDepartments(line, new DepartmentEvidence(1L, 1, false),
                new DepartmentEvidence(null, 0, true));

        var result = fixture.calculate(List.of(line), List.of());

        assertThat(result.issues()).isEmpty();
        assertThat(result.released()).isEqualByComparingTo("80");
        assertThat(result.details()).singleElement().satisfies(detail -> {
            assertThat(detail.trace().schemeVersionId()).isEqualTo("original-new");
            assertThat(detail.message()).contains("历史订单补算", "按订单部门整单付清日有效规则取值");
        });
    }

    @ParameterizedTest
    @CsvSource({"0,,CLOSING_PAYER_DEPARTMENT_MISSING", "2,,CLOSING_PAYER_DEPARTMENT_AMBIGUOUS",
            "1,3,CLOSING_PAYER_RULE_UNCONFIGURED"})
    void missingClosingPayerStandardCannotBorrowTheOriginalSellerRule(int count, Long dept, String issue) {
        var line = withoutOrderDepartmentUnlessFrozen(true);
        configureDepartureRules(true);
        var date = new DepartmentDate("B", line.fullyPaidDate());
        doReturn(Map.of(date, new DepartmentEvidence(dept, count, false)))
                .when(fixture.store).payrollDepartmentEvidenceAt("t", Set.of(date));
        var collector = new PayrollEmployeeView("B", "回款人", 1L, "当前部门", null,
                LocalDate.of(2026, 1, 1), null, "SALES");
        var settlement = new ConfiguredCommissionService.SettlementSales(List.of(line), List.of());
        var result = fixture.service.calculate("t", collector, YearMonth.from(line.fullyPaidDate()),
                fixture.scheme, List.of(fixture.scheme), List.of(), List.of(), null, settlement);
        assertThat(result.issues()).singleElement().asString().contains("结清回款人");
        var detail = result.detailsWithDiagnostics().getFirst();
        assertThat(detail.released()).isNull();
        assertThat(detail.trace().diagnostic().issueCode()).isEqualTo(issue);
        verify(fixture.source, never()).orderCityNames(anyString());
    }

    @Test
    void transferredOrdersBeforeHireUseClosingMonthAndPayerForAllFourProductLines() {
        configureDepartureRules(false);
        var catalog = mock(HrPayrollComponentStore.class);
        when(catalog.versions("t")).thenReturn(List.of(
                commission("old", 1, "2026-07-01", "9999-12-31", "ORDER_DATE", "ORDER_DATE", "9", "1"),
                commission("payer", 2, "2026-12-01", "9999-12-31", "ORDER_DATE", "ORDER_DATE", "4", "1")));
        fixture.service.setRules(new PayrollRuleResolver(catalog));
        var month = YearMonth.of(2026, 12);
        var date = new DepartmentDate("B", month.atDay(4));
        doReturn(Map.of(date, new DepartmentEvidence(2L, 1, false)))
                .when(fixture.store).payrollDepartmentEvidenceAt("t", Set.of(date));
        var collector = new PayrollEmployeeView("B", "接手人", 3L, "月底部门", null,
                LocalDate.of(2026, 8, 21), null, "SALES");
        var lines = new ArrayList<OrderPayrollLineView>();
        for (int i = 0; i < 4; i++) {
            var total = BigDecimal.valueOf(i < 2 ? 156 : 390);
            var lineAmount = BigDecimal.valueOf(i < 2 ? 78 : i == 2 ? 234 : 156);
            lines.add(new OrderPayrollLineView("L" + i, "O" + i / 2, "NO" + i / 2, "A", "C", null,
                    1L, 1L, "方便面", "BOX", LocalDate.of(2026, 7, 21), BigDecimal.ONE, lineAmount,
                    total, total, total, month.atDay(4), BigDecimal.ZERO, null, "COMPLETE"));
        }
        var settlement = new ConfiguredCommissionService.SettlementSales(lines, List.of());
        var single = fixture.service.calculate("t", collector, month, fixture.scheme, List.of(),
                List.of(), List.of(), null, settlement);
        var evidence = fixture.service.exportEvidence("t", month, Map.of("B", lines), List.of(), true);
        var batch = fixture.service.calculate("t", collector, month, fixture.scheme, List.of(),
                List.of(), List.of(), evidence, settlement);
        assertThat(batch).isEqualTo(single);
        assertThat(single.issues()).isEmpty();
        assertThat(single.released()).isEqualByComparingTo("21.84");
        assertThat(single.detailsWithDiagnostics()).hasSize(4).allSatisfy(detail -> {
            assertThat(detail.sourceEmployeeCode()).isEqualTo("A");
            assertThat(detail.trace().diagnostic().ruleDate()).isEqualTo(month.atDay(4));
            assertThat(detail.trace().diagnostic().ruleVersionId()).isEqualTo("payer");
        });
        verify(fixture.store, times(2)).payrollDepartmentEvidenceAt("t", Set.of(date));
    }

    @ParameterizedTest
    @CsvSource({"BEFORE,1,40,ORDER_TIME_ASSIGNMENT", "AFTER,2,90,ORDER_TIME_ASSIGNMENT", "ORDER_SNAPSHOT,1,40,ORDER_ATTRIBUTION",
            "PAID_STANDARD,2,90,PAID_DATE_ASSIGNMENT", "OVERLAP,,,", "OLDER_SOURCE,,,", "INCONSISTENT_DATE,,,"})
    void sameDayTransferOnlyUsesAnExactUniqueOrderAssignment(String scenario, Long appliedDepartment,
            String amount, String departmentSource) {
        var lineJson = (ObjectNode) json.valueToTree(withoutOrderDepartmentUnlessFrozen(scenario.equals("ORDER_SNAPSHOT")));
        if (!scenario.equals("OLDER_SOURCE")) lineJson.put("orderAtUtc", scenario.equals("INCONSISTENT_DATE")
                ? "2026-09-01T10:15:02.123456" : "2026-09-02T03:15:02.123456");
        var line = json.treeToValue(lineJson, OrderPayrollLineView.class);
        mockHistoricalDepartments(line, new DepartmentEvidence(null, 2, false), new DepartmentEvidence(2L, 1, false));
        var key = new DepartmentInstant("A", line.orderAtUtc());
        if (scenario.equals("BEFORE") || scenario.equals("PAID_STANDARD"))
            when(fixture.store.payrollDepartmentsAtOrderTime("t", Set.of(key))).thenReturn(Map.of(key, 1L));
        if (scenario.equals("AFTER"))
            when(fixture.store.payrollDepartmentsAtOrderTime("t", Set.of(key))).thenReturn(Map.of(key, 2L));

        if (scenario.equals("PAID_STANDARD")) {
            configureDepartureRules(true);
        } else {
            var catalog = mock(HrPayrollComponentStore.class);
            var original = fixture.scheme;
            fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                    "RESOLVED", original.definition(), original.reason(), original.createdBy(), null,
                    original.updatedTime(), null);
            when(catalog.versions("t")).thenReturn(List.of(
                    commission("before", 1, "2026-09-01", "9999-12-31", "ORDER_DATE", "ORDER_DATE", "4", "1"),
                    commission("after", 2, "2026-09-01", "9999-12-31", "ORDER_DATE", "ORDER_DATE", "9", "1")));
            fixture.service.setRules(new PayrollRuleResolver(catalog));
        }
        var facts = List.of(line);
        var month = YearMonth.from(line.fullyPaidDate());
        var standalone = fixture.calculate(facts, List.of());
        var evidence = fixture.service.exportEvidence("t", month, Map.of("A", facts), List.of());
        var batch = fixture.service.calculate("t", fixture.employee, month, fixture.scheme, List.of(fixture.scheme),
                facts, List.of(), evidence);

        assertThat(batch).isEqualTo(standalone);
        var detail = standalone.detailsWithDiagnostics().getFirst();
        var diagnostic = detail.trace().diagnostic();
        if (amount == null) {
            assertThat(detail.released()).isNull();
            assertThat(diagnostic.issueCode()).isEqualTo("ORDER_DEPARTMENT_AMBIGUOUS");
        } else {
            assertThat(detail.released()).isEqualByComparingTo(amount);
            assertThat(diagnostic.departmentId()).isEqualTo(appliedDepartment);
            assertThat(diagnostic.departmentSource()).isEqualTo(departmentSource);
            assertThat(diagnostic.orderAtUtc()).isEqualTo(line.orderAtUtc());
            assertThat(diagnostic.ruleDate()).isEqualTo(scenario.equals("PAID_STANDARD") ? line.fullyPaidDate() : line.orderDate());
        }
        int lookups = Set.of("ORDER_SNAPSHOT", "OLDER_SOURCE", "INCONSISTENT_DATE").contains(scenario) ? 0 : 2;
        verify(fixture.store, times(lookups)).payrollDepartmentsAtOrderTime(eq("t"), anyCollection());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE_GAP", "PAID_DATE_OVERLAP", "MISSING_ORDER_DEPARTMENT",
            "ORDER_DATE_OVERLAP", "ORDER_AFTER_DEPARTURE", "ORDER_BEFORE_HIRE"})
    void departureFallbackDoesNotGuessWhenHistoryIsMissingOrAmbiguous(String scenario) {
        boolean frozen = !Set.of("MISSING_ORDER_DEPARTMENT", "ORDER_DATE_OVERLAP", "ORDER_BEFORE_HIRE").contains(scenario);
        var line = withoutOrderDepartmentUnlessFrozen(frozen);
        configureDepartureRules(true);
        var order = switch (scenario) {
            case "MISSING_ORDER_DEPARTMENT" -> new DepartmentEvidence(null, 0, false);
            case "ORDER_DATE_OVERLAP" -> new DepartmentEvidence(null, 2, false);
            case "ORDER_AFTER_DEPARTURE" -> new DepartmentEvidence(null, 0, true);
            case "ORDER_BEFORE_HIRE" -> new DepartmentEvidence(null, 0, false, true);
            default -> new DepartmentEvidence(1L, 1, false);
        };
        var paid = switch (scenario) {
            case "ACTIVE_GAP" -> new DepartmentEvidence(null, 0, false);
            case "PAID_DATE_OVERLAP" -> new DepartmentEvidence(null, 2, true);
            case "ORDER_DATE_OVERLAP" -> new DepartmentEvidence(2L, 1, false);
            default -> new DepartmentEvidence(null, 0, true);
        };
        mockHistoricalDepartments(line, order, paid);

        var result = fixture.calculate(List.of(line), List.of());

        assertThat(result.issues()).isNotEmpty();
        assertThat(result.details()).singleElement().satisfies(d -> assertThat(d.released()).isNull());
        if (scenario.endsWith("OVERLAP"))
            assertThat(result.issues()).anyMatch(issue -> issue.contains("任职部门不唯一"));
        if (scenario.equals("ORDER_BEFORE_HIRE"))
            assertThat(result.diagnostic(result.details().getFirst()).issueCode()).isEqualTo("ORDER_BEFORE_HIRE");
    }

    private OrderPayrollLineView withoutOrderDepartmentUnlessFrozen(boolean frozenDepartment) {
        var line = fixture.line("departure", 1, "C", true);
        if (frozenDepartment) return line;
        ObjectNode node = json.valueToTree(line);
        node.putNull("departmentId");
        return json.treeToValue(node, OrderPayrollLineView.class);
    }

    private void configureDepartureRules(boolean hasOrderPolicy) {
        var original = fixture.scheme;
        fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                "RESOLVED", original.definition(), original.reason(), original.createdBy(), null,
                original.updatedTime(), null);
        String paidDate = "FULLY_PAID_DATE";
        List<PayrollComponentVersionView> rules = new ArrayList<>();
        if (hasOrderPolicy) rules.add(commission("original-old", 1, "2026-09-01", "2026-09-30",
                paidDate, paidDate, "4", "1"));
        rules.add(commission("original-new", 1, "2026-10-01", "9999-12-31", paidDate, paidDate, "8", "1"));
        rules.add(commission("transfer", 2, "2026-10-01", "9999-12-31", paidDate, paidDate, "9", "1"));
        var catalog = mock(HrPayrollComponentStore.class);
        when(catalog.versions("t")).thenReturn(rules);
        fixture.service.setRules(new PayrollRuleResolver(catalog));
    }

    private void mockHistoricalDepartments(OrderPayrollLineView line, DepartmentEvidence order, DepartmentEvidence paid) {
        var matches = Map.of(new DepartmentDate("A", line.orderDate()), order,
                new DepartmentDate("A", line.fullyPaidDate()), paid);
        doReturn(matches).when(fixture.store).payrollDepartmentEvidenceAt("t", matches.keySet());
    }

    @Test
    void formalCalculationUsesPaidDateStandardForHistoryAndKeepsItsBasis() {
        var catalog = mock(HrPayrollComponentStore.class);
        var original = fixture.scheme;
        fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                "RESOLVED", original.definition(), original.reason(), original.createdBy(), null, original.updatedTime(), null);
        when(catalog.versions("t")).thenReturn(List.of(commission("new", 2, "2026-10-01", "9999-12-31", "FULLY_PAID_DATE", "FULLY_PAID_DATE", "4", "1")));
        fixture.service.setRules(new PayrollRuleResolver(catalog));
        var facts = List.of(fixture.line("history", 1, "C", true));
        var preview = fixture.calculate(facts, List.of());
        assertThat(preview.issues()).isEmpty();
        assertThat(preview.released()).isEqualByComparingTo("40");
        assertThat(preview.details()).singleElement().satisfies(d -> {
            assertThat(d.sourceEmployeeCode()).isEqualTo("A");
            assertThat(d.trace().schemeVersionId()).isEqualTo("new");
            assertThat(d.message()).contains("历史订单补算", "订单日未配置政策", "保留订单原销售归属")
                    .doesNotContain("试算", "尚未保存工资");
            assertThat(d.trace().orderDate()).isEqualTo(LocalDate.of(2026, 9, 2));
            assertThat(d.trace().fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
            assertThat(d.trace().appliedRule().versionId()).isEqualTo("new");
        });
        when(catalog.versions("t")).thenReturn(List.of(commission("order-date", 2, "2026-10-01", "9999-12-31", "ORDER_DATE", "ORDER_DATE", "4", "1")));
        assertThat(fixture.calculate(facts, List.of()).issues())
                .anyMatch(i -> i.contains("历史提成规则待配置"));
        verify(fixture.store, never()).saveCalculation(anyString(), anyString(), anyString(), any(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING_HISTORY", "KNOWN_OTHER_DEPARTMENT", "MISSING_PAID_DEPARTMENT", "ORDER_DATE_POLICY"})
    void backdatedRuleHandlesMissingImportedHistoryWithoutInventingKnownDepartmentCoverage(String scenario) {
        var catalog = mock(HrPayrollComponentStore.class);
        var original = fixture.scheme;
        fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                "RESOLVED", original.definition(), original.reason(), original.createdBy(), null, original.updatedTime(), null);
        when(catalog.versions("t")).thenReturn(List.of(commission("may-rule", 2, "2026-05-01", "9999-12-31", "FULLY_PAID_DATE",
                scenario.equals("ORDER_DATE_POLICY") ? "ORDER_DATE" : "FULLY_PAID_DATE", "4", "1")));
        fixture.service.setRules(new PayrollRuleResolver(catalog));
        when(fixture.store.payrollDepartmentAt(eq("t"), eq("A"), any())).thenAnswer(i -> {
            LocalDate date = i.getArgument(2);
            return date.isBefore(LocalDate.of(2026, 9, 16))
                    ? scenario.equals("KNOWN_OTHER_DEPARTMENT") ? 1L : null
                    : scenario.equals("MISSING_PAID_DEPARTMENT") ? null : 2L;
        });
        ObjectNode node = json.valueToTree(fixture.line("imported", 1, "C", true));
        node.putNull("departmentId");
        var result = fixture.calculate(List.of(json.treeToValue(node, com.rigour.order.api.v1.model.OrderPayrollLineView.class)), List.of());
        if (scenario.equals("MISSING_HISTORY")) {
            assertThat(result.issues()).isEmpty();
            assertThat(result.released()).isEqualByComparingTo("40");
            assertThat(result.details()).singleElement().satisfies(d -> {
                assertThat(d.sourceEmployeeCode()).isEqualTo("A");
                assertThat(d.message()).contains("订单日任职部门未记录", "整单付清日任职部门", "保留订单原销售归属");
                assertThat(d.trace().schemeVersionId()).isEqualTo("may-rule");
            });
        } else {
            assertThat(result.issues()).isNotEmpty();
            assertThat(result.details()).singleElement().satisfies(d -> assertThat(d.released()).isNull());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"STOPPED_HISTORY", "CONFLICTING_HISTORY", "EXPIRED_CURRENT", "OTHER_DEPARTMENT", "ORDER_DATE"})
    void uncoveredPoliciesAreNotSilentlyReplaced(String scenario) {
        var catalog = mock(HrPayrollComponentStore.class);
        var original = fixture.scheme;
        fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                "RESOLVED", original.definition(), original.reason(), original.createdBy(), null, original.updatedTime(), null);
        var current = commission("new", scenario.equals("OTHER_DEPARTMENT") ? 3 : 2,
                "2026-10-01", scenario.equals("EXPIRED_CURRENT") ? "2026-10-01" : "9999-12-31",
                "FULLY_PAID_DATE", scenario.equals("ORDER_DATE") ? "ORDER_DATE" : "FULLY_PAID_DATE", "4", "1");
        var versions = new ArrayList<PayrollComponentVersionView>();
        versions.add(current);
        if (scenario.equals("STOPPED_HISTORY")) {
            var old = commission("old", 1, "2026-09-01", "2026-09-30", "ORDER_DATE", "ORDER_DATE", "8", "2");
            versions.add(new PayrollComponentVersionView(old.id(), old.ruleId(), old.version(), old.definition(),
                    old.reason(), old.createdBy(), old.createdTime(), old.ruleCode(), 2, false,
                    List.of(new PayrollComponentStateChange(1, "2026-09", false, "停用", "hr", Instant.EPOCH))));
        }
        if (scenario.equals("CONFLICTING_HISTORY")) {
            var old = commission("old", 1, "2026-09-01", "2026-09-30", "ORDER_DATE", "ORDER_DATE", "8", "2");
            versions.add(old);
            versions.add(new PayrollComponentVersionView("conflict", "another-family", 1, old.definition(), "冲突", "hr", Instant.EPOCH));
        }
        when(catalog.versions("t")).thenReturn(versions);
        fixture.service.setRules(new PayrollRuleResolver(catalog));
        var result = fixture.calculate(List.of(fixture.line("uncovered", 1, "C", true)), List.of());
        assertThat(result.issues()).isNotEmpty();
        assertThat(result.details()).singleElement().satisfies(d -> {
            assertThat(d.released()).isNull();
            assertThat(d.message()).doesNotContain("历史订单补算");
            if (scenario.equals("STOPPED_HISTORY")) assertThat(result.diagnostic(d).issueCode()).isEqualTo("RULE_DISABLED");
            if (scenario.equals("CONFLICTING_HISTORY")) assertThat(result.diagnostic(d).issueCode()).isEqualTo("RULE_CONFLICT");
        });
        if (scenario.equals("STOPPED_HISTORY")) assertThat(result.issues()).anyMatch(i -> i.contains("已停用"));
        if (scenario.equals("CONFLICTING_HISTORY")) assertThat(result.issues()).anyMatch(i -> i.contains("冲突"));
    }

    @Test
    void historicalFallbackDoesNotTurnMissingProductStandardsIntoZeroCommission() {
        var catalog = mock(HrPayrollComponentStore.class);
        var original = fixture.scheme;
        fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                "RESOLVED", original.definition(), original.reason(), original.createdBy(), null, original.updatedTime(), null);
        when(catalog.versions("t")).thenReturn(List.of(commission("new", 2, "2026-10-01", "9999-12-31", "FULLY_PAID_DATE", "FULLY_PAID_DATE", "4", "1")));
        fixture.service.setRules(new PayrollRuleResolver(catalog));
        var result = fixture.calculate(List.of(fixture.line("eagle", 3, "C", true)), List.of());
        assertThat(result.issues()).anyMatch(i -> i.contains("提成标准未配置"));
        assertThat(result.details()).singleElement().satisfies(d -> {
            assertThat(d.released()).isNull();
            assertThat(d.message()).doesNotContain("历史订单补算");
            assertThat(result.diagnostic(d).issueCode()).isEqualTo("PRODUCT_STANDARD_UNCONFIGURED");
            assertThat(result.diagnostic(d).skuCode()).isEqualTo("SKU3");
            assertThat(result.diagnostic(d).ruleVersionId()).isEqualTo("new");
        });
    }

    @Test
    void tieredSalaryCannotSilentlyApplyTheFixedSalaryMidMonthSwitch() {
        ObjectNode definition = json.valueToTree(PayrollSchemeTestFixture.definition());
        definition.set("personalPolicy", json.valueToTree(new PayrollPersonalPolicy(
                List.of(), null, null, null, null, LocalDate.of(2026, 9, 15),
                new BigDecimal("9000"), new BigDecimal("1600"))));
        assertThat(PayrollSchemeValidator.check(json.treeToValue(definition, PayrollSchemeDefinition.class)).errors())
                .contains("档位薪资请通过版本调整，月内金额切换仅适用固定薪资");
    }

    @ParameterizedTest(name = "manager owner={0}, rate date={1}")
    @CsvSource({
        "ORDER_DATE,ORDER_DATE,50,0,40,10,old",
        "ORDER_DATE,FULLY_PAID_DATE,100,0,80,20,new",
        "FULLY_PAID_DATE,ORDER_DATE,40,10,40,10,old",
        "FULLY_PAID_DATE,FULLY_PAID_DATE,80,20,80,20,new"
    })
    void delayedPaymentAfterDepartmentAndCityManagerHandoverKeepsIndependentPolicyDates(
            String attribution, String standard, String oldEmployeeTotal, String newEmployeeTotal,
            String salesAmount, String managerAmount, String ruleId) {
        var catalog = mock(HrPayrollComponentStore.class);
        var original = fixture.scheme;
        fixture.scheme = new PayrollSchemeVersionView(original.id(), original.schemeId(), 1, 1,
                "RESOLVED", original.definition(), original.reason(), original.createdBy(), null,
                original.updatedTime(), null);
        // The policy in force on the order date chooses owner and economic date. A new department
        // cannot retrospectively change those choices merely because payment happens after transfer.
        when(catalog.versions("t")).thenReturn(List.of(
                commission("old", 1, "2026-09-01", "2026-09-30", attribution, standard, "4", "1"),
                commission("new", 2, "2026-10-01", "9999-12-31", "FULLY_PAID_DATE", "FULLY_PAID_DATE", "8", "2")));
        fixture.service.setRules(new PayrollRuleResolver(catalog));
        var assignments = List.of(
                fixture.assignment("C", "A", LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30)),
                fixture.assignment("C", "B", LocalDate.of(2026, 10, 1), LocalDate.MAX));
        var facts = List.of(fixture.line("1", 1, "C", true));
        var before = fixture.calculate(facts, assignments);
        assertThat(before.issues()).isEmpty();
        assertThat(before.released()).isEqualByComparingTo(oldEmployeeTotal);
        assertThat(before.details()).filteredOn(detail -> "SALES".equals(detail.recipientRoleCode()))
                .singleElement().satisfies(detail -> {
                    assertThat(detail.released()).isEqualByComparingTo(salesAmount);
                    assertThat(detail.trace().schemeVersionId()).isEqualTo(ruleId);
                    assertThat(detail.trace().orderDate()).isEqualTo(LocalDate.of(2026, 9, 2));
                    assertThat(detail.trace().fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
                });
        fixture.employee = new PayrollEmployeeView("B", "新负责人", 2L, "新部门", null,
                LocalDate.of(2026, 1, 1), null, "CITY_MANAGER");
        var after = fixture.calculate(facts, assignments);
        assertThat(after.issues()).isEmpty();
        assertThat(after.released()).isEqualByComparingTo(newEmployeeTotal);
        var manager = java.util.stream.Stream.concat(before.details().stream(), after.details().stream())
                .filter(detail -> "CITY_MANAGER".equals(detail.recipientRoleCode())).toList();
        assertThat(manager).singleElement().satisfies(detail -> {
            assertThat(detail.released()).isEqualByComparingTo(managerAmount);
            assertThat(detail.trace().schemeVersionId()).isEqualTo(ruleId);
        });
    }
}
