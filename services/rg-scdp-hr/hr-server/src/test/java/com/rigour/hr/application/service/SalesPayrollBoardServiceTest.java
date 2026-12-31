package com.rigour.hr.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.*;
import com.rigour.hr.infrastructure.persistence.repository.SalesStatementPublications;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.tenant.iam.client.SupplyAuthorizationClient;

import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

class SalesPayrollBoardServiceTest {
    @AfterEach
    void clear() {
        TestAuthorizationContext.clear();
    }

    @Test
    void keepsLockedOrderBasisAndWageSeparateAndDeduplicatesProductLines() {
        var month = YearMonth.of(2026, 10);
        var employee = mock(PayrollEmployeeView.class);
        when(employee.employeeCode()).thenReturn("A");
        var line = mock(OrderPayrollLineView.class);
        when(line.orderId()).thenReturn("1");
        when(line.orderNo()).thenReturn("S1");
        when(line.qualityStatus()).thenReturn("COMPLETE");
        when(line.fullyPaidDate()).thenReturn(month.atDay(12));
        when(line.orderAmount()).thenReturn(new BigDecimal("6000"));
        var sep =
                SalesPayrollBoardService.employee(
                        month.minusMonths(1), null, employee, List.of(line, line));
        var oct = SalesPayrollBoardService.employee(month, null, employee, List.of(line, line));
        var nov =
                SalesPayrollBoardService.employee(
                        month.plusMonths(1), null, employee, List.of(line));
        assertThat(sep.basis()).isZero();
        assertThat(oct.basis()).isEqualByComparingTo("6000");
        assertThat(oct.orders()).hasSize(1);
        assertThat(nov.basis()).isZero();
        assertThat(oct.commission()).isNull();
        var calculation = mock(PayrollCalculationView.class);
        var row = mock(PayrollDetailView.class);
        when(row.calculation()).thenReturn(calculation);
        when(row.employeeCode()).thenReturn("A");
        when(row.statusCode()).thenReturn("CONFIRMED");
        when(calculation.netPay()).thenReturn(new BigDecimal("5500"));
        when(calculation.settledOrders()).thenReturn(List.of());
        var locked = SalesPayrollBoardService.employee(month, row, null, List.of(line));
        assertThat(locked.net()).isEqualByComparingTo("5500");
        assertThat(locked.basis()).isZero();
        assertThat(locked.paid()).isZero();
        when(calculation.settledOrders())
                .thenReturn(
                        List.of(
                                new PayrollCollectionEvidenceView(
                                        "FULL:1",
                                        "S1",
                                        month.atDay(12),
                                        new BigDecimal("6000"),
                                        "FULLY_PAID")));
        when(calculation.commission()).thenReturn(new BigDecimal("120"));
        var confirmed = SalesPayrollBoardService.employee(month, row, null, List.of());
        assertThat(confirmed.basis()).isEqualByComparingTo("6000");
        assertThat(confirmed.commission()).isEqualByComparingTo("120");
    }

    @Test
    void confirmedMonthlyWagesRemainPayableWithZeroOrDelayedCommission() {
        var september = YearMonth.of(2026, 9);
        var october = september.plusMonths(1);
        var row = mock(PayrollDetailView.class);
        var c = mock(PayrollCalculationView.class);
        var performance = mock(PayrollPerformanceResultView.class);
        when(row.employeeCode()).thenReturn("A");
        when(row.employeeName()).thenReturn("销售甲");
        when(row.cityName()).thenReturn("杭州");
        when(row.departmentName()).thenReturn("销售部");
        when(row.revision()).thenReturn(1);
        when(row.statusCode()).thenReturn("CONFIRMED");
        when(row.updatedTime()).thenReturn(Instant.parse("2026-11-01T01:00:00Z"));
        when(row.calculation()).thenReturn(c);
        when(c.performanceDetail()).thenReturn(performance);
        when(performance.processPay()).thenReturn(new BigDecimal("800"));
        when(performance.collectionTarget()).thenReturn(new BigDecimal("6000"));
        when(c.performance()).thenReturn(new BigDecimal("800"));
        when(c.baseSalary()).thenReturn(new BigDecimal("5000"));
        when(c.allowance()).thenReturn(new BigDecimal("200"));
        when(c.deduction()).thenReturn(new BigDecimal("500"));
        when(c.heldCommission()).thenReturn(BigDecimal.ZERO);
        when(c.correctionAmount()).thenReturn(BigDecimal.ZERO);
        when(c.settledOrders()).thenReturn(List.of());
        when(c.commission()).thenReturn(BigDecimal.ZERO);
        when(c.grossPay()).thenReturn(new BigDecimal("6000"));
        when(c.netPay()).thenReturn(new BigDecimal("5500"));
        var before = SalesPayrollBoardService.employee(september, row, null, List.of());
        assertThat(before.basis()).isZero();
        assertThat(before.commission()).isZero();
        assertThat(before.net()).isEqualByComparingTo("5500");
        assertThat(before.paid()).isZero();
        when(c.settledOrders())
                .thenReturn(
                        List.of(
                                new PayrollCollectionEvidenceView(
                                        "FULL:1",
                                        "S1",
                                        october.atDay(12),
                                        new BigDecimal("6000"),
                                        "FULLY_PAID")));
        when(c.commission()).thenReturn(new BigDecimal("120"));
        when(c.grossPay()).thenReturn(new BigDecimal("6120"));
        when(c.netPay()).thenReturn(new BigDecimal("5620"));
        var detail = mock(PayrollCommissionDetailView.class);
        when(detail.orderNo()).thenReturn("S1");
        when(detail.productName()).thenReturn("示例商品");
        when(detail.ruleName()).thenReturn("示例规则 2%");
        when(detail.ruleRevision()).thenReturn(1);
        when(detail.quantity()).thenReturn(BigDecimal.ONE);
        when(detail.accrued()).thenReturn(new BigDecimal("120"));
        when(detail.released()).thenReturn(new BigDecimal("120"));
        when(c.details()).thenReturn(List.of(detail));
        var after = SalesPayrollBoardService.employee(october, row, null, List.of());
        assertThat(after.basis()).isEqualByComparingTo("6000");
        assertThat(after.net()).isEqualByComparingTo("5620");
        assertThat(after.withPayment(new BigDecimal("300")).status()).isEqualTo("CONFIRMED");
        assertThat(after.withPayment(new BigDecimal("5620")).status()).isEqualTo("PAID");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SALES", "CITY_MANAGER", "TRAINEE_MANAGER", "TRAINEE_CITY_MANAGER"})
    void personalReceiptsFollowSettlementMonthAndPaymentOwnerAcrossSalesRoles(String role) {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var action = "hr:payroll:read";
        TestAuthorizationContext.set(new CallerIdentity(
                "TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0,
                Set.of(), Set.of(action)));
        var month = YearMonth.of(2026, 11);
        var source = mock(HrPayrollSource.class);
        var store = mock(HrPayrollStore.class);
        var attribution = new PayrollSettlementAttribution(source, store, month.toString());
        var closing = new OrderPayrollSettlementView(
                "1", "SO-1", "A", "P-2", "RC-2", "B", "回款人乙", "MANUAL",
                month.atDay(4), month.minusMonths(1).atEndOfMonth(), new BigDecimal("10000"), BigDecimal.ZERO,
                "COMPLETE", List.of());
        when(source.payrollSettlementsBatch(tenant.toString(), List.of("A", "B"), month.atDay(1), month.atEndOfMonth()))
                .thenReturn(Map.of("A", List.of(), "B", List.of(closing)));
        when(store.employees(tenant.toString(), action))
                .thenReturn(List.of(salesperson("A"), new PayrollEmployeeView(
                        "B", "回款人乙", 1L, "销售部", null, null, null, role)));
        var service = new SalesPayrollBoardService(
                store, source, mock(SupplyAuthorizationClient.class),
                mock(SalesStatementPublications.class), mock(HrAttendanceStore.class), attribution);

        var rows = service.team(month.toString()).employees();
        assertThat(rows).hasSize(2);
        assertThat(rows.getFirst().basis()).isZero();
        assertThat(rows.getFirst().orders()).isEmpty();
        assertThat(rows.getLast().basis()).isEqualByComparingTo("10000");
        assertThat(rows.getLast().basisSource()).isEqualTo("SETTLEMENT_PAYMENT");
        assertThat(rows.getLast().role()).isEqualTo(role);
        assertThat(rows.getLast().orders()).singleElement().satisfies(order -> {
            assertThat(order.orderNo()).isEqualTo("SO-1");
            assertThat(order.settledOn()).isEqualTo(month.atDay(4));
            assertThat(order.settlementPaymentNo()).isEqualTo("RC-2");
            assertThat(order.paymentOwnerCode()).isEqualTo("B");
        });
        verify(source, never()).payrollLines(anyString(), any(), any(), any());
    }

    @Test
    void teamBatchesVisibleEmployeesAndNeverTreatsMissingSourcesAsZero() {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var read = "hr:payroll:read";
        TestAuthorizationContext.set(new CallerIdentity(
                "TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(read)));
        var month = YearMonth.of(2026, 10);
        var source = mock(HrPayrollSource.class);
        var store = mock(HrPayrollStore.class);
        var service = new SalesPayrollBoardService(store, source, mock(SupplyAuthorizationClient.class),
                mock(SalesStatementPublications.class), mock(HrAttendanceStore.class),
                new PayrollSettlementAttribution(source, store, ""));
        var employees = new ArrayList<PayrollEmployeeView>();
        var rows = new LinkedHashMap<String, List<OrderPayrollSettlementView>>();
        for (int i = 0; i < HrPayrollSource.EXPORT_BATCH_SIZE; i++) {
            employees.add(salesperson("E" + i));
            rows.put("E" + i, List.of());
        }
        employees.add(salesperson("C"));
        employees.add(salesperson("D"));
        when(store.employees(tenant.toString(), read)).thenReturn(employees);
        var confirmed = saved("C", "CONFIRMED", "1200");
        when(store.monthRecords(tenant.toString(), month.toString(), read)).thenReturn(List.of(confirmed));
        when(source.payrollSettlementsBatch(tenant.toString(), List.copyOf(rows.keySet()),
                month.atDay(1), month.atEndOfMonth())).thenReturn(rows);
        when(source.payrollSettlementsBatch(tenant.toString(), List.of("D"), month.atDay(1), month.atEndOfMonth()))
                .thenReturn(Map.of());
        var team = service.team(month.toString()).employees();
        assertThat(team).hasSize(employees.size());
        assertThat(team.getFirst().basis()).isZero();
        assertThat(team.get(rows.size()).basis()).isEqualByComparingTo("1200");
        assertThat(team.getLast().basis()).isNull();
        assertThat(team.getLast().issues()).anyMatch(issue -> issue.contains("来源暂不可用"));
        verify(source).payrollSettlementsBatch(eq(tenant.toString()), eq(List.of("D")), any(), any());
        verify(source, times(2)).payrollSettlementsBatch(any(), any(), any(), any());
        verify(source, never()).payrollSettlements(any(), any(), any(), any());
    }

    private static PayrollEmployeeView salesperson(String employeeCode) {
        return new PayrollEmployeeView(
                employeeCode, employeeCode, 1L, "销售部", null, null, null, "SALES");
    }

    @Test
    void closingOwnerReceivesWholeOrderAndStaleSplitPayIsNotMixedWithLiveReceipts() {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var read = "hr:payroll:read";
        var analytics = "analytics:dashboard:read";
        TestAuthorizationContext.set(new CallerIdentity(
                "TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(read, analytics)));
        var month = YearMonth.of(2026, 10);
        var source = mock(HrPayrollSource.class);
        var store = mock(HrPayrollStore.class);
        var service = new SalesPayrollBoardService(
                store, source, mock(SupplyAuthorizationClient.class), mock(SalesStatementPublications.class),
                mock(HrAttendanceStore.class), new PayrollSettlementAttribution(source, store, ""));
        var closing = new OrderPayrollSettlementView(
                "1", "SO-1", "A", "P-2", "RC-2", "B", "乙", "MANUAL",
                month.atDay(4), month.atDay(3), new BigDecimal("10000"), BigDecimal.ZERO,
                "COMPLETE", List.of());
        var records = List.of(saved("A", "READY", "3000"), saved("B", "READY", "7000"),
                saved("C", "PAID", "1200"));
        when(store.monthRecords(eq(tenant.toString()), eq(month.toString()), anyString())).thenReturn(records);
        when(source.payrollSettlementsBatch(tenant.toString(), List.of("A", "B"), month.atDay(1), month.atEndOfMonth()))
                .thenReturn(Map.of("A", List.of(), "B", List.of(closing)));

        var team = service.team(month.toString()).employees();
        assertThat(team).hasSize(3);
        assertThat(team.getFirst().basis()).isZero();
        assertThat(team.get(1).basis()).isEqualByComparingTo("10000");
        assertThat(team.subList(0, 2)).allSatisfy(row -> {
            assertThat(row.commission()).isNull();
            assertThat(row.performance()).isNull();
            assertThat(row.net()).isNull();
            assertThat(row.issues()).anyMatch(issue -> issue.contains("重新核算工资"));
        });
        assertThat(team.getLast().basis()).isEqualByComparingTo("1200");
        assertThat(team.getLast().commission()).isEqualByComparingTo("90");
        assertThat(team.getLast().issues()).isEmpty();
        verify(source, never()).payrollSettlements(anyString(), eq("C"), any(), any());
        var projection = service.performance(month.toString());
        assertThat(projection.getFirst().settled()).isZero();
        assertThat(projection.get(1).settled()).isEqualByComparingTo("10000");
        assertThat(projection.getLast().settled()).isEqualByComparingTo("1200");
    }

    @Test
    void unchangedReceiptDoesNotValidateAnUnconfirmedOriginalSellerStandard() {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var read = "hr:payroll:read";
        TestAuthorizationContext.set(new CallerIdentity(
                "TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(read)));
        var month = YearMonth.of(2026, 10);
        var source = mock(HrPayrollSource.class);
        var store = mock(HrPayrollStore.class);
        var service = new SalesPayrollBoardService(store, source, mock(SupplyAuthorizationClient.class),
                mock(SalesStatementPublications.class), mock(HrAttendanceStore.class),
                new PayrollSettlementAttribution(source, store, ""));
        var row = saved("B", "READY", "10000");
        var line = mock(PayrollCommissionDetailView.class);
        var trace = mock(PayrollCommissionTraceView.class);
        var diagnostic = mock(PayrollCommissionDiagnosticView.class);
        when(line.recipientRoleCode()).thenReturn("SALES");
        when(line.trace()).thenReturn(trace);
        when(trace.diagnostic()).thenReturn(diagnostic);
        when(diagnostic.closingPayerCode()).thenReturn("B");
        when(diagnostic.departmentSource()).thenReturn("PAID_DATE_ASSIGNMENT");
        when(row.calculation().details()).thenReturn(List.of(line));
        var closing = new OrderPayrollSettlementView("1", "SO-1", "A", "P-2", "RC-2", "B", "乙", "MANUAL",
                month.atDay(4), month.atDay(3), new BigDecimal("10000"), BigDecimal.ZERO, "COMPLETE", List.of());
        when(store.monthRecords(tenant.toString(), month.toString(), read)).thenReturn(List.of(row));
        when(source.payrollSettlementsBatch(tenant.toString(), List.of("B"), month.atDay(1), month.atEndOfMonth()))
                .thenReturn(Map.of("B", List.of(closing)));
        var old = service.team(month.toString()).employees().getFirst();
        assertThat(old.issues()).containsExactly(PayrollPerformanceReportFacts.PREVIOUS_COMMISSION);
        assertThat(old.commission()).isNull();
        assertThat(old.net()).isNull();
        assertThat(old.basis()).isEqualByComparingTo("10000");
        when(row.statusCode()).thenReturn("CONFIRMED");
        assertThat(PayrollPerformanceReportFacts.previousCommission(row)).isFalse();
        when(row.statusCode()).thenReturn("READY");
        when(diagnostic.departmentSource()).thenReturn("CLOSING_PAYER_ASSIGNMENT");
        assertThat(service.team(month.toString()).employees().getFirst().commission()).isEqualByComparingTo("90");
    }

    private static PayrollDetailView saved(String code, String status, String share) {
        var row = mock(PayrollDetailView.class);
        var calculation = mock(PayrollCalculationView.class);
        when(row.employeeCode()).thenReturn(code);
        when(row.calculation()).thenReturn(calculation);
        when(row.statusCode()).thenReturn(status);
        when(calculation.salarySource()).thenReturn(new PayrollSalarySourceView("SALES", null, null, null, null, null));
        when(calculation.commission()).thenReturn(new BigDecimal("90"));
        when(calculation.performance()).thenReturn(new BigDecimal("600"));
        when(calculation.netPay()).thenReturn(new BigDecimal("4000"));
        String order = "C".equals(code) ? "2" : "1";
        when(calculation.settledOrders()).thenReturn(List.of(new PayrollCollectionEvidenceView(
                "FULL:" + order, "SO-" + order, LocalDate.of(2026, 10, 4), new BigDecimal(share), "FULLY_PAID")));
        return row;
    }

    @Test
    void personalReadsUseOnlyBoundEmployeeAndExplicitPublication() {
        String action = "hr:payroll:self";
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var actor =
                new CallerIdentity(
                        "TENANT",
                        user,
                        tenant,
                        user,
                        null,
                        UUID.randomUUID(),
                        1,
                        1,
                        1,
                        Set.of(),
                        Set.of(action));
        TestAuthorizationContext.set(actor);
        var iam = mock(SupplyAuthorizationClient.class);
        var policy = mock(SupplyAuthorizationView.class);
        when(iam.authorization(actor, action)).thenReturn(policy);
        when(policy.mode()).thenReturn("ACTIVE");
        when(policy.functionAllowed()).thenReturn(true);
        when(policy.tenantId()).thenReturn(tenant);
        when(policy.userId()).thenReturn(user);
        when(policy.action()).thenReturn(action);
        when(policy.employeeCode()).thenReturn("A");
        var store = mock(HrPayrollStore.class);
        var published = mock(SalesStatementPublications.class);
        var service =
                new SalesPayrollBoardService(store, mock(HrPayrollSource.class), iam, published,
                        mock(HrAttendanceStore.class), mock(PayrollSettlementAttribution.class));
        assertThat(service.personal("2026-10").employees()).isEmpty();
        verify(published).published(tenant.toString(), "A", "2026-10");
        verifyNoInteractions(store);
        when(policy.employeeCode()).thenReturn(null);
        assertThatThrownBy(() -> service.personal("2026-10"))
                .isInstanceOf(AuthorizationDeniedException.class);
    }
}
