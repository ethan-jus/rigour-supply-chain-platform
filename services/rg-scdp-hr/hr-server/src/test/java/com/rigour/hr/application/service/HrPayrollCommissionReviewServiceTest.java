package com.rigour.hr.application.service;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.*;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.shared.context.*;
import org.junit.jupiter.api.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HrPayrollCommissionReviewServiceTest {
    @AfterEach void clear() { TestAuthorizationContext.clear(); }
    @Test void readOnlyUsersAndOutOfScopeSelectionsCannotReachCalculationSources() {
        var workflow = mock(HrPayrollWorkflowService.class); var store = mock(HrPayrollStore.class);
        var schemes = mock(HrPayrollSchemeStore.class); var source = mock(HrPayrollSource.class);
        var engine = mock(ConfiguredCommissionService.class);
        var service = new HrPayrollCommissionReviewService(workflow, store, schemes, source, engine,
                new PayrollSettlementAttribution(source, store, "2026-11"));
        var query = new PayrollQuery(0, 200, "2026-10", null, null, null, null, null, null, List.of("P1"));
        UUID user = UUID.randomUUID(), tenant = UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("hr:payroll:read")));
        assertThatThrownBy(() -> service.preview(query)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.previewReport(query)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(workflow, store, schemes, source, engine);
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("hr:payroll:read", "hr:payroll:calculate")));
        when(workflow.exportSources(query)).thenThrow(new IllegalArgumentException("无权访问"));
        when(workflow.export(query)).thenThrow(new IllegalArgumentException("无权访问"));
        assertThatThrownBy(() -> service.preview(query)).hasMessageContaining("无权访问");
        assertThatThrownBy(() -> service.previewReport(query)).hasMessageContaining("无权访问");
        verifyNoInteractions(store, schemes, source, engine);
    }

    @Test void reconcilesResolvedTransfersAcrossEmployeeBatchesAndKeepsUnknownTransfersPending() {
        var workflow = mock(HrPayrollWorkflowService.class);
        var store = mock(HrPayrollStore.class);
        var schemes = mock(HrPayrollSchemeStore.class);
        var source = mock(HrPayrollSource.class);
        var engine = mock(ConfiguredCommissionService.class);
        var service = new HrPayrollCommissionReviewService(workflow, store, schemes, source, engine,
                new PayrollSettlementAttribution(source, store, "2026-11"));
        var tenantId = UUID.randomUUID();
        var tenant = tenantId.toString();
        var user = UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenantId, user, null, UUID.randomUUID(),
                0, 0, 0, Set.of(), Set.of("hr:payroll:read", "hr:payroll:calculate")));
        var month = YearMonth.of(2026, 11);
        var amount = new BigDecimal("15.60");
        var payerLine = reviewLine(amount);
        var calculation = new PayrollPerformanceReportFactsTest().row().calculation();
        var original = new tools.jackson.databind.json.JsonMapper();
        tools.jackson.databind.node.ObjectNode saved = original.valueToTree(calculation);
        saved.put("commission", amount);
        saved.set("details", original.valueToTree(List.of(payerLine)));
        var sellerCalculation = original.treeToValue(saved, PayrollCalculationView.class);
        saved.put("commission", BigDecimal.ZERO);
        saved.putArray("details");
        var payerCalculation = original.treeToValue(saved, PayrollCalculationView.class);
        var rows = new ArrayList<PayrollDetailView>();
        for (int i = 0; i < 21; i++) rows.add(new PayrollDetailView("P" + i, month.toString(), "E" + i,
                "员工 " + i, 1L, "北京", "北京", "READY", i + 1, i == 0 ? sellerCalculation : payerCalculation, Instant.EPOCH));
        var query = new PayrollQuery(0, 20, month.toString(), null, null, null, null, null, null,
                rows.stream().map(PayrollDetailView::id).toList());
        when(workflow.export(query)).thenReturn(rows);
        when(workflow.exportSources(query)).thenReturn(rows);
        when(store.employees(eq(tenant), anyList(), eq("hr:payroll:calculate"))).thenAnswer(call -> {
            List<String> codes = call.getArgument(1);
            var employees = new HashMap<String, PayrollEmployeeView>();
            codes.forEach(code -> employees.put(code,
                    new PayrollEmployeeView(code, code, 1L, "北京", "北京", month.atDay(1), null, "SALES")));
            return employees;
        });
        when(source.payrollLinesBatch(eq(tenant), anyList(), eq(month.atDay(1)), eq(month.atEndOfMonth()), eq(List.of())))
                .thenAnswer(call -> {
                    List<String> codes = call.getArgument(1);
                    var lines = new HashMap<String, List<OrderPayrollLineView>>();
                    codes.forEach(code -> lines.put(code, List.of()));
                    return lines;
                });
        var order = new OrderPayrollSettlementView("42", "DH.20261130.1244", "E0", "RC1", "RC1", "E20", "结清人",
                "财务确认", month.atEndOfMonth(), month.atEndOfMonth(), new BigDecimal("390.00"), BigDecimal.ZERO,
                "COMPLETE", List.of(new OrderPayrollSettlementView.ProductLine("41", 20L, 20L, "方便面", "BOX",
                        BigDecimal.ONE, new BigDecimal("390.00"))), "C1", month.atDay(29), 1L, new BigDecimal("390.00"));
        var settlementBatches = new ArrayList<List<String>>();
        when(source.payrollSettlementsBatch(eq(tenant), anyList(), eq(month.atDay(1)), eq(month.atEndOfMonth())))
                .thenAnswer(call -> {
                    List<String> codes = call.getArgument(1);
                    settlementBatches.add(codes);
                    var settlements = new HashMap<String, List<OrderPayrollSettlementView>>();
                    codes.forEach(code -> settlements.put(code, code.equals("E20") ? List.of(order) : List.of()));
                    return settlements;
                });
        var empty = new ConfiguredCommissionResult(BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of());
        when(engine.calculate(eq(tenant), any(), eq(month), any(), anyList(), anyList(), anyList(), isNull(), any()))
                .thenReturn(empty);
        var diagnostic = new PayrollCommissionDiagnosticView("E0", "E20", "E20", 1L, "ORDER_ATTRIBUTION",
                order.orderDate(), order.fullyPaidDate(), order.fullyPaidDate(), "v1", 1, "R1", "SKU1", null);
        var pendingDiagnosis = new PayrollCommissionDiagnosticView("E0", "E20", "E20", 1L, "ORDER_ATTRIBUTION",
                order.orderDate(), order.fullyPaidDate(), order.fullyPaidDate(), "v1", 1, "R1", "SKU1",
                "PRODUCT_STANDARD_UNCONFIGURED");
        var key = new ConfiguredCommissionResult.LineKey("41", "SALES");
        when(engine.calculate(eq(tenant), argThat(employee -> employee != null && "E20".equals(employee.employeeCode())),
                eq(month), any(), anyList(), anyList(), anyList(), isNull(), any())).thenReturn(
                new ConfiguredCommissionResult(amount, BigDecimal.ZERO, List.of(payerLine), List.of(),
                        Map.of(key, diagnostic), List.of()),
                new ConfiguredCommissionResult(BigDecimal.ZERO, BigDecimal.ZERO, List.of(reviewLine(null)),
                        List.of("原规则待核定"), Map.of(key, pendingDiagnosis), List.of()));

        var report = service.previewReport(query);
        assertThat(report.records()).containsExactlyElementsOf(rows);
        assertThat(report.facts()).extracting(PayrollCommissionReviewView::payrollId)
                .containsExactlyElementsOf(rows.stream().map(PayrollDetailView::id).toList());
        assertThat(report.facts()).extracting(PayrollCommissionReviewView::payrollRevision)
                .containsExactlyElementsOf(rows.stream().map(PayrollDetailView::revision).toList());
        assertThat(report.facts().getFirst().difference()).isEqualByComparingTo("-15.60");
        assertThat(report.facts().getFirst().lines()).singleElement().satisfies(line -> {
            assertThat(line.previewAmount()).isEqualByComparingTo("0");
            assertThat(line.basis()).isEqualTo("整单结清归属其他回款人");
            assertThat(line.diagnostic()).isEqualTo(diagnostic);
        });
        assertThat(report.facts().getLast().previewCommission()).isEqualByComparingTo("15.60");
        assertThat(report.facts().getLast().difference()).isEqualByComparingTo("15.60");
        assertThat(settlementBatches).extracting(List::size).containsExactly(20, 1);
        assertThat(settlementBatches.getFirst()).contains("E0").doesNotContain("E20");
        assertThat(settlementBatches.getLast()).containsExactly("E20");
        verify(workflow).export(query);
        verify(workflow, never()).exportSources(query);
        verify(source, times(2)).payrollLinesBatch(eq(tenant), anyList(), eq(month.atDay(1)), eq(month.atEndOfMonth()), eq(List.of()));

        var legacy = service.preview(query);
        assertThat(legacy.getFirst().previewCommission()).isNull();
        assertThat(legacy.getFirst().difference()).isNull();
        assertThat(legacy.getFirst().lines()).singleElement().satisfies(line -> {
            assertThat(line.previewAmount()).isNull();
            assertThat(line.basis()).contains("当前提成仍待核对");
            assertThat(line.diagnostic()).isEqualTo(pendingDiagnosis);
        });
        assertThat(legacy.getLast().previewCommission()).isNull();
        assertThat(legacy.getLast().issues()).contains("原规则待核定");
        verify(workflow).exportSources(query);
    }

    private static PayrollCommissionDetailView reviewLine(BigDecimal released) {
        return new PayrollCommissionDetailView("41", "SALES", "DH.20261130.1244", "方便面", "BOX", BigDecimal.ONE,
                "R1", "方便面", 1, released, released, "整单付清", "E0");
    }

    @Test void pendingAmountsDoNotBecomeZeroAndUnresolvedRowsKeepTheResultIncomplete() {
        var row = new PayrollPerformanceReportFactsTest().row();
        var partial = new ConfiguredCommissionResult(new BigDecimal("40"), BigDecimal.ZERO, List.of(), List.of("鹰眼缺少提成标准"));
        var pending = HrPayrollCommissionReviewService.compare(row, partial);
        assertThat(pending.savedCommission()).isNull(); assertThat(pending.previewCommission()).isNull(); assertThat(pending.difference()).isNull();
        assertThat(pending.resolvedSubtotal()).isEqualByComparingTo("40");
        var completed = HrPayrollCommissionReviewService.compare(row, new ConfiguredCommissionResult(new BigDecimal("40"), BigDecimal.ZERO, List.of(), List.of()));
        assertThat(completed.previewCommission()).isEqualByComparingTo("40");
        assertThat(completed.difference()).isNull();
    }

    @Test void missingClosingPayerHasOrderEvidenceWithoutInventingAProductOrRecipient() {
        var payroll = mock(HrPayrollStore.class);
        var source = mock(HrPayrollSource.class);
        var month = YearMonth.of(2026, 11);
        var fullyPaid = LocalDate.of(2026, 11, 29);
        var orderDate = LocalDate.of(2026, 11, 1);
        var settlement = new OrderPayrollSettlementView("42", "DH.20261101.0001", "E1", "RC1", "RC1", "E2", "待核人",
                null, fullyPaid, fullyPaid, BigDecimal.TEN, BigDecimal.ZERO, "PAYMENT_OWNER_PENDING", List.of(),
                "C1", orderDate, 1L, BigDecimal.TEN);
        var attributed = new PayrollSettlementAttribution(source, payroll, "2026-11")
                .calculateBatch("t", month, Map.of("E2", List.of(settlement))).get("E2");
        var sale = ConfiguredCommissionService.settlementSales(attributed, List.of());
        var preview = HrPayrollCommissionReviewService.compare(new PayrollPerformanceReportFactsTest().row(),
                new ConfiguredCommissionResult(BigDecimal.ZERO, BigDecimal.ZERO, List.of(), sale.issues(),
                        Map.of(), sale.orderIssues()));

        assertThat(preview.previewCommission()).isNull();
        assertThat(preview.lines()).isEmpty();
        assertThat(preview.orderIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.orderNo()).isEqualTo(settlement.orderNo());
            assertThat(issue.diagnostic().issueCode()).isEqualTo("CLOSING_PAYER_UNVERIFIED");
            assertThat(issue.diagnostic().originalSellerCode()).isEqualTo("E1");
            assertThat(issue.diagnostic().closingPayerCode()).isNull();
            assertThat(issue.diagnostic().recipientEmployeeCode()).isNull();
            assertThat(issue.diagnostic().skuCode()).isNull();
            assertThat(issue.diagnostic().orderDate()).isEqualTo(orderDate);
            assertThat(issue.diagnostic().fullyPaidDate()).isEqualTo(fullyPaid);
        });
        assertThat(new tools.jackson.databind.json.JsonMapper().valueToTree(attributed).has("orderIssues")).isFalse();
    }

    @Test void verifiedCollectionIsPreservedWhenOriginalSellerStillNeedsReview() {
        var payroll = mock(HrPayrollStore.class);
        var source = mock(HrPayrollSource.class);
        var month = YearMonth.of(2026, 11);
        var amount = new BigDecimal("156");
        var settlement = new OrderPayrollSettlementView("42", "DHB-DEFAULT", null, "RC1", "RC1", "E2", "回款人",
                "人工核实", month.atDay(18), month.atDay(18), amount, BigDecimal.ZERO, "COMPLETE",
                List.of(new OrderPayrollSettlementView.ProductLine("L1", 1L, 1L, "方便面", "BOX", BigDecimal.ONE, amount)),
                "NB", month.atDay(9), null, amount);
        var attributed = new PayrollSettlementAttribution(source, payroll, "2026-11")
                .calculateBatch("t", month, Map.of("E2", List.of(settlement))).get("E2");
        var commission = ConfiguredCommissionService.settlementSales(attributed, List.of());

        assertThat(attributed.amount()).isEqualByComparingTo(amount);
        assertThat(attributed.evidence()).singleElement().satisfies(receipt -> {
            assertThat(receipt.paymentOwnerCode()).isEqualTo("E2");
            assertThat(receipt.amount()).isEqualByComparingTo(amount);
        });
        assertThat(commission.lines()).isEmpty();
        assertThat(commission.orderIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.diagnostic().issueCode()).isEqualTo("ORIGINAL_SALE_UNVERIFIED");
            assertThat(issue.diagnostic().closingPayerCode()).isEqualTo("E2");
        });
    }
}
