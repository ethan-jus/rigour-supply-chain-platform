package com.rigour.hr.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.rigour.erp.api.v1.model.*;
import com.rigour.hr.api.HrPayrollPerformanceExportController;
import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.*;
import com.rigour.order.api.v1.model.*;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.web.GlobalExceptionHandler;
import com.rigour.shared.context.*;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

class HrPayrollPerformanceExportServiceTest {
    static BigDecimal n(String value) { return new BigDecimal(value); }
    PayrollDetailView row() {
        var calculation = new PayrollCalculationView(n("3000"), n("1000"), null, n("0"), n("750"), n("0"), null, null,
                List.of("历史政策待核定"), List.of(), List.of(), null, "saved", null, null);
        return new PayrollDetailView("P1", "2026-10", "E1", "销售甲", 1L, "北京", "北京", "REVIEW", 2, calculation, Instant.EPOCH);
    }
    OrderPayrollLineView line(String id, String order, String date, long variant, String amount, String orderAmount) {
        return new OrderPayrollLineView(id, order, order, "E1", "C1", 1L, variant, variant, "商品", "SET", LocalDate.parse(date),
                n("1"), n(amount), n(orderAmount), n(orderAmount), n("0"), order.equals("UNPAID") ? null : LocalDate.of(2026, 10, 2), n(order.equals("OLD") ? "10" : "0"), null, "COMPLETE");
    }
    Map<Long, ErpPayrollCategoryView> categories() {
        return Map.of(1L, new ErpPayrollCategoryView(1L, null, "台球周边", 0),
                2L, new ErpPayrollCategoryView(2L, 1L, "台呢", 0),
                3L, new ErpPayrollCategoryView(3L, null, "方便面", 0));
    }
    Map<Long, ErpPayrollProductView> products() {
        return Map.of(10L, new ErpPayrollProductView(10L, 10L, "P10", "V10", "澳洋台呢", "A300", "SET", 2L, "台呢"),
                20L, new ErpPayrollProductView(20L, 20L, "P20", "V20", "方便面", "", "BUCKET", 3L, "方便面"));
    }

    OrderPayrollLineView quantityLine(String id, long variant, String ordered, String paid, String unit, String quantity) {
        return new OrderPayrollLineView(id, id, id, "E1", "C1", 1L, variant, variant, "台呢", unit,
                LocalDate.parse(ordered), quantity == null ? null : n(quantity), n("100"), n("100"), n("100"),
                n(paid == null ? "50" : "100"), paid == null ? null : LocalDate.parse(paid), n("0"), null, "COMPLETE");
    }

    @AfterEach void clear() { TestAuthorizationContext.clear(); }

    @Test void salesAndReceiptsUseTheSettlementMonthAcrossOrderDatesAndExcludeUnpaidOrders() {
        var lines = List.of(line("L1", "OLD", "2026-09-30", 10, "200", "200"),
                line("L2", "NEW", "2026-10-01", 10, "100", "150"),
                line("L3", "NEW", "2026-10-01", 20, "100", "150"),
                line("L4", "UNPAID", "2026-10-31", 20, "25", "25"));
        var result = HrPayrollPerformanceExportService.summarize(row(), lines, products(), categories(), n("200"), n("350"));
        assertThat(result.salesAmount()).isEqualByComparingTo("350");
        assertThat(result.collectionAmount()).isEqualByComparingTo("350");
        assertThat(result.collectionAmount()).isEqualByComparingTo(ConfiguredPayrollService.achievement(lines, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), new ArrayList<>()));
        assertThat(result.refundAmount()).isEqualByComparingTo("10");
        assertThat(result.categories()).filteredOn(c -> c.code().equals("CLOTH")).singleElement().satisfies(c -> {
            assertThat(c.salesAmount()).isEqualByComparingTo("275");
            assertThat(c.collectionAmount()).isEqualByComparingTo("275");
        });
        assertThat(result.clothSales()).filteredOn(c -> c.code().equals("A300_A500")).singleElement()
                .satisfies(c -> {
                    assertThat(c.salesAmount()).isEqualByComparingTo("275");
                    assertThat(c.quantities()).singleElement().satisfies(q -> {
                        assertThat(q.unitCode()).isEqualTo("SET");
                        assertThat(q.quantity()).isEqualByComparingTo("2");
                    });
                });
        assertThat(result.commission()).isNull();
        assertThat(result.salesTarget()).isEqualByComparingTo("350");
        assertThat(result.issues()).contains("提成待核对，详见核对事项");
    }

    @Test void clothQuantitiesFollowFullyPaidMonthAcrossAllGroupsAndKeepOriginalUnits() {
        var products = new HashMap<>(products());
        for (var spec : Map.of(11L, "A500", 12L, "A500B", 13L, "A600", 14L, "A700", 15L, "A800").entrySet())
            products.put(spec.getKey(), new ErpPayrollProductView(spec.getKey(), spec.getKey(), "P", "V", "澳洋台呢", spec.getValue(), "SET", 2L, "台呢"));
        products.put(16L, new ErpPayrollProductView(16L, 16L, "P", "V", "澳洋斯诺克台呢", "Apex", "ROLL", 2L, "台呢"));
        var lines = List.of(
                quantityLine("old-a300", 10, "2026-09-30", "2026-10-01", "BED", "3"),
                quantityLine("old-a500", 11, "2026-05-10", "2026-10-31", "SET", "2"),
                quantityLine("current-a500b", 12, "2026-10-01", "2026-10-31", "ROLL", "1.5"),
                quantityLine("old-a600", 13, "2026-09-20", "2026-10-05", "BED", "2"),
                quantityLine("current-a700", 14, "2026-10-15", "2026-10-15", "SET", "4"),
                quantityLine("old-a800", 15, "2026-08-01", "2026-10-20", "BED", "1"),
                quantityLine("snooker", 16, "2026-10-01", "2026-10-01", "ROLL", "0.5"),
                quantityLine("unpaid", 10, "2026-10-15", null, "SET", "77"),
                quantityLine("next-month-paid", 10, "2026-10-31", "2026-11-01", "BED", "88"),
                quantityLine("previous-month-paid", 10, "2026-09-25", "2026-09-30", "BED", "99"));
        var result = HrPayrollPerformanceExportService.summarize(row(), lines, products, categories(), n("7000"), null);
        assertThat(result.salesAmount()).isEqualByComparingTo("700");
        assertThat(result.collectionAmount()).isEqualByComparingTo("700");
        var groups = result.clothSales().stream().collect(java.util.stream.Collectors.toMap(PayrollPerformanceExportView.ClothSales::code, java.util.function.Function.identity()));
        assertThat(groups.get("A300_A500").quantities().stream().collect(java.util.stream.Collectors.toMap(PayrollPerformanceExportView.UnitQuantity::unitCode, PayrollPerformanceExportView.UnitQuantity::quantity)))
                .containsExactlyInAnyOrderEntriesOf(Map.of("BED", n("3"), "SET", n("2"), "ROLL", n("1.5")));
        assertThat(groups.get("A600_A800").quantities().stream().collect(java.util.stream.Collectors.toMap(PayrollPerformanceExportView.UnitQuantity::unitCode, PayrollPerformanceExportView.UnitQuantity::quantity)))
                .containsExactlyInAnyOrderEntriesOf(Map.of("BED", n("3"), "SET", n("4")));
        assertThat(groups.get("SNOOKER").quantities()).containsExactly(new PayrollPerformanceExportView.UnitQuantity("ROLL", n("0.5")));
    }

    @Test void missingPaidClothQuantityOrUnitStopsExportButUnpaidQuantityIsNotRequired() {
        for (var line : List.of(
                quantityLine("missing-count", 10, "2026-09-30", "2026-10-01", "SET", null),
                quantityLine("negative-count", 10, "2026-09-30", "2026-10-01", "SET", "-1"),
                quantityLine("missing-unit", 10, "2026-09-30", "2026-10-01", null, "1"),
                quantityLine("blank-unit", 10, "2026-09-30", "2026-10-01", " ", "1")))
            assertThatThrownBy(() -> HrPayrollPerformanceExportService.summarize(row(), List.of(line), products(), categories(), null, null))
                    .hasMessageContaining("整单付清台呢的数量或单位缺失");
        var unpaid = quantityLine("unpaid-missing-count", 10, "2026-10-01", null, null, null);
        var result = HrPayrollPerformanceExportService.summarize(row(), List.of(unpaid), products(), categories(), null, null);
        assertThat(result.clothSales()).allSatisfy(group -> assertThat(group.quantities()).isEmpty());
        assertThat(result.salesAmount()).isZero();
        assertThat(result.collectionAmount()).isZero();
    }

    @Test void zeroInputsMissingTargetsAndUnclassifiedGoodsAreNotFabricated() {
        var result = HrPayrollPerformanceExportService.summarize(row(), List.of(line("L1", "SETTLED", "2026-10-01", 99, "12.34", "12.34")),
                Map.of(), categories(), null, null);
        assertThat(result.salesAmount()).isEqualByComparingTo("12.34");
        assertThat(result.collectionAmount()).isEqualByComparingTo("12.34");
        assertThat(result.collectionTarget()).isNull();
        assertThat(result.salesTarget()).isNull();
        assertThat(result.issues()).contains("回款指标未配置", "部分商品未关联ERP分类，计入其他品类");
        assertThat(result.issues()).doesNotContain("销售指标未配置");
        assertThat(result.categories()).filteredOn(c -> c.code().equals("OTHER")).singleElement()
                .satisfies(c -> assertThat(c.salesAmount()).isEqualByComparingTo("12.34"));
    }

    @Test void centAllocationPreservesTotalsWithoutNegativeTailOrDuplicateOrderAmounts() {
        assertThat(HrPayrollPerformanceExportService.allocate(n("0.01"), List.of(n("1"), n("1"), n("1"))))
                .containsExactly(n("0.00"), n("0.01"), n("0.00"));
        assertThat(HrPayrollPerformanceExportService.allocate(n("100"), List.of(n("1"), n("2"))))
                .containsExactly(n("33.33"), n("66.67"));
        assertThatThrownBy(() -> HrPayrollPerformanceExportService.allocate(n("1"), List.of(n("0"))))
                .hasMessageContaining("商品金额为零");
    }

    @Test void duplicateOrIncompleteOrderEvidenceStopsExportInsteadOfInflatingSales() {
        var line = line("L1", "O1", "2026-10-01", 10, "10", "10");
        assertThatThrownBy(() -> HrPayrollPerformanceExportService.summarize(row(), List.of(line, line), products(), categories(), null, null))
                .hasMessageContaining("销售订单行重复");
        var bad = new OrderPayrollLineView(line.lineId(), line.orderId(), line.orderNo(), line.employeeCode(), line.cityCode(), line.departmentId(), line.productId(), line.productVariantId(), line.productName(), line.unitCode(), line.orderDate(), line.quantity(), line.lineAmount(), line.orderLineTotal(), line.orderAmount(), line.paidAmount(), line.fullyPaidDate(), line.refundedAmount(), null, "ATTRIBUTION_PENDING");
        assertThatThrownBy(() -> HrPayrollPerformanceExportService.summarize(row(), List.of(bad), products(), categories(), null, null))
                .hasMessageContaining("订单资料待核定");
    }

    @Test void sameDisplayNumberDoesNotMergeDifferentOrdersOrTheirSettlementMonths() {
        var settled = line("L1", "OLD", "2026-09-15", 10, "100", "100");
        var unpaid = new OrderPayrollLineView("L2", "OTHER", settled.orderNo(), "E1", "C1", 1L,
                20L, 20L, "方便面", "BUCKET", LocalDate.of(2026, 10, 1),
                n("1"), n("50"), n("50"), n("50"), n("0"), null, n("0"), null, "COMPLETE");
        var report = HrPayrollPerformanceExportService.summarize(
                row(), List.of(unpaid, settled), products(), categories(), null, null);
        assertThat(report.salesAmount()).isEqualByComparingTo("100");
        assertThat(report.collectionAmount()).isEqualByComparingTo("100");
        assertThat(report.categories()).filteredOn(c -> c.code().equals("CLOTH"))
                .singleElement().satisfies(c -> assertThat(c.salesAmount()).isEqualByComparingTo("100"));
    }

    @Test void sellerAndPayerKeepSeparateAmountsWhenAnEarlierOrderSettlesThisMonth() {
        var month = YearMonth.of(2026, 10);
        var seller = row();
        var recipient = new PayrollDetailView("P2", seller.month(), "E2", "回款人乙",
                seller.departmentId(), "北京", "北京", "REVIEW", 1, seller.calculation(), Instant.EPOCH);
        var sellerLines = List.of(
                line("L1", "ORDER", "2026-09-01", 10, "3000", "10000"),
                line("L2", "ORDER", "2026-09-01", 20, "7000", "10000"),
                quantityLine("UNPAID", 10, "2026-10-01", null, "SET", "1"),
                quantityLine("NEXT", 10, "2026-10-02", "2026-11-01", "SET", "1"));
        var evidence = new PayrollCollectionEvidenceView(
                "FULL:ORDER", "ORDER", month.atDay(2), n("10000"), "FULLY_PAID", "P2", "RC-2",
                "E2", "回款人乙", "MANUAL", month.minusMonths(1).atEndOfMonth(), BigDecimal.ZERO,
                List.of(
                        new PayrollCollectionEvidenceView.ProductLine(
                                "L1", 10L, 10L, "澳洋台呢", "SET", n("5"), n("3000")),
                        new PayrollCollectionEvidenceView.ProductLine(
                                "L2", 20L, 20L, "方便面", "BUCKET", n("100"), n("7000"))));
        var noReceipts = new HrPayrollPerformanceExportService.ReceiptFacts(BigDecimal.ZERO, List.of(), List.of());
        var settlement = new OrderPayrollSettlementView("ORDER", "ORDER", "E1", "P2", "RC-2",
                "E2", "回款人乙", "MANUAL", month.atDay(2), month.minusMonths(1).atEndOfMonth(), n("10000"),
                BigDecimal.ZERO, "COMPLETE", List.of(), "NINGBO");
        var closingReceipts = new HrPayrollPerformanceExportService.ReceiptFacts(
                n("10000"), List.of(evidence), List.of(), List.of(settlement));

        var sales = HrPayrollPerformanceExportService.summarize(
                seller, sellerLines, noReceipts, products(), categories(), null, null);
        assertThat(sales.salesAmount()).isEqualByComparingTo("10000");
        assertThat(sales.collectionAmount()).isZero();
        assertThat(sales.cityBreakdown()).singleElement().satisfies(city -> {
            assertThat(city.salesAmount()).isEqualByComparingTo("10000");
            assertThat(city.collectionAmount()).isZero();
        });
        assertThat(sales.clothSales()).allSatisfy(group -> assertThat(group.quantities()).isEmpty());

        var receipts = HrPayrollPerformanceExportService.summarize(
                recipient, List.of(), closingReceipts, products(), categories(), null, null);
        assertThat(receipts.salesAmount()).isZero();
        assertThat(receipts.collectionAmount()).isEqualByComparingTo("10000");
        assertThat(receipts.cityBreakdown()).singleElement().satisfies(city -> {
            assertThat(city.cityCode()).isEqualTo("NINGBO");
            assertThat(city.salesAmount()).isZero();
            assertThat(city.collectionAmount()).isEqualByComparingTo("10000");
        });
        assertThat(receipts.categories()).filteredOn(c -> c.code().equals("CLOTH")).singleElement()
                .satisfies(c -> assertThat(c.collectionAmount()).isEqualByComparingTo("3000"));
        assertThat(receipts.clothSales()).filteredOn(c -> c.code().equals("A300_A500")).singleElement()
                .satisfies(c -> assertThat(c.quantities())
                        .containsExactly(new PayrollPerformanceExportView.UnitQuantity("SET", n("5"))));
    }

    @Test void cityExportUsesOrderCitiesAndLeavesTheSavedCommissionTotalIntact() {
        var wage = mock(PayrollDetailView.class);
        var calc = mock(PayrollCalculationView.class);
        when(wage.month()).thenReturn("2026-10");
        when(wage.employeeCode()).thenReturn("E1");
        when(wage.cityName()).thenReturn("金华市");
        when(wage.calculation()).thenReturn(calc);
        when(calc.commission()).thenReturn(n("17"));
        var jinhua = lineInCity("J1", "J", "JINHUA", "100");
        var ningbo = lineInCity("N1", "N", "NINGBO", "200");
        when(calc.details()).thenReturn(List.of(
                commission(jinhua, "JINHUA", "5"),
                commission(ningbo, "JINHUA", "10")));

        var report = HrPayrollPerformanceExportService.summarize(wage, List.of(jinhua, ningbo), null,
                products(), categories(), null, null, Map.of("JINHUA", "金华市", "NINGBO", "宁波市"));
        assertThat(report.cityName()).isEqualTo("金华市");
        assertThat(report.salesAmount()).isEqualByComparingTo("300");
        assertThat(report.collectionAmount()).isEqualByComparingTo("300");
        assertThat(report.commission()).isEqualByComparingTo("17");
        assertThat(report.commissionCities()).containsExactly(
                new PayrollPerformanceExportView.CommissionCity("J1", "JINHUA", "金华市"),
                new PayrollPerformanceExportView.CommissionCity("N1", "NINGBO", "宁波市"));
        assertThat(report.cityBreakdown()).satisfiesExactly(j -> {
            assertThat(j.cityName()).isEqualTo("金华市");
            assertThat(j.salesAmount()).isEqualByComparingTo("100");
            assertThat(j.collectionAmount()).isEqualByComparingTo("100");
            assertThat(j.commission()).isEqualByComparingTo("5");
        }, n -> {
            assertThat(n.cityName()).isEqualTo("宁波市");
            assertThat(n.salesAmount()).isEqualByComparingTo("200");
            assertThat(n.collectionAmount()).isEqualByComparingTo("200");
            assertThat(n.commission()).isEqualByComparingTo("10");
        }, unassigned -> {
            assertThat(unassigned.cityCode()).isNull();
            assertThat(unassigned.commission()).isEqualByComparingTo("2");
        });
    }

    @Test void historicalAmountsWithoutOrderCityRemainUnassigned() {
        var line = lineInCity("L1", "UNKNOWN", null, "100");
        var result = HrPayrollPerformanceExportService.summarize(row(), List.of(line), products(), categories(),
                null, null);
        assertThat(result.cityBreakdown()).singleElement().satisfies(city -> {
            assertThat(city.cityCode()).isNull();
            assertThat(city.salesAmount()).isEqualByComparingTo("100");
            assertThat(city.collectionAmount()).isEqualByComparingTo("100");
            assertThat(city.commission()).isNull();
        });
    }

    @Test void cityTotalsReconcileWhenOrdersStoreSubCentAmounts() {
        var lines = List.of(lineInCity("J1", "J", "JINHUA", "0.005"), lineInCity("N1", "N", "NINGBO", "0.005"));
        var report = HrPayrollPerformanceExportService.summarize(row(), lines, products(), categories(), null, null);
        assertThat(report.cityBreakdown()).hasSize(2).noneMatch(city -> city.cityCode() == null);
        assertThat(report.cityBreakdown().stream().map(PayrollPerformanceExportView.CityPerformance::salesAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(report.salesAmount());
        assertThat(report.cityBreakdown().stream().map(PayrollPerformanceExportView.CityPerformance::collectionAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(report.collectionAmount());
        assertThat(report.cityBreakdown()).allSatisfy(city -> {
            assertThat(city.categories().stream().map(PayrollPerformanceExportView.Category::salesAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(city.salesAmount());
            assertThat(city.categories().stream().map(PayrollPerformanceExportView.Category::collectionAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(city.collectionAmount());
        });
    }

    private OrderPayrollLineView lineInCity(String id, String order, String city, String amount) {
        return new OrderPayrollLineView(id, order, order, "E1", city, 1L, 20L, 20L, "方便面", "BUCKET",
                LocalDate.of(2026, 10, 1), BigDecimal.ONE, n(amount), n(amount), n(amount), n(amount),
                LocalDate.of(2026, 10, 2), BigDecimal.ZERO, null, "COMPLETE");
    }

    private PayrollCommissionDetailView commission(OrderPayrollLineView line, String traceCity, String amount) {
        var trace = new PayrollCommissionTraceView(line.orderId(), traceCity, line.productVariantId(),
                line.orderAmount(), null, null, line.fullyPaidDate(), BigDecimal.ZERO, null, null, line.lineId());
        return new PayrollCommissionDetailView(line.lineId(), "SALES", line.orderNo(), line.productName(),
                line.unitCode(), line.quantity(), null, null, 0, n(amount), n(amount), null, "E1", trace);
    }

    @Test void confirmedExportKeepsFrozenReceiptBasisAfterLiveOrdersChange() {
        var month = YearMonth.of(2026, 10);
        var row = mock(PayrollDetailView.class);
        var calculation = mock(PayrollCalculationView.class);
        when(row.month()).thenReturn(month.toString());
        when(row.employeeCode()).thenReturn("E1");
        when(row.statusCode()).thenReturn("CONFIRMED");
        when(row.calculation()).thenReturn(calculation);
        when(calculation.settledOrders()).thenReturn(List.of(
                new PayrollCollectionEvidenceView("FULL:OLD", "OLD", month.atDay(2), n("10000"), "FULLY_PAID")));
        var lines = List.of(
                line("L1", "OLD", "2026-09-30", 10, "5000", "5000"),
                line("L2", "NEW", "2026-10-01", 20, "20000", "20000"));
        var saved = HrPayrollPerformanceExportService.archivedReceipts(month, row, lines);
        var report = HrPayrollPerformanceExportService.summarize(row, lines, saved, products(), categories(), null, null);
        assertThat(report.collectionAmount()).isEqualByComparingTo("10000");
        assertThat(report.salesAmount()).isEqualByComparingTo("25000");
    }

    @Test void unknownCollectionBasisRemainsPending() {
        var pending = new HrPayrollPerformanceExportService.ReceiptFacts(
                null, List.of(), List.of("SO-1：结清回款人待核"));
        var result = HrPayrollPerformanceExportService.summarize(
                row(), List.of(), pending, products(), categories(), null, null);
        assertThat(result.collectionAmount()).isNull();
        assertThat(result.issues()).contains("SO-1：结清回款人待核");
    }

    @Test void onlyTheClosingPayerGetsPersonalSalesCommissionAndReceiptsAcrossTheWholeOrder() {
        var workflow = mock(HrPayrollWorkflowService.class);
        var source = mock(HrPayrollSource.class);
        var store = mock(HrPayrollStore.class);
        var attendance = mock(HrAttendanceStore.class);
        var service = new HrPayrollPerformanceExportService(workflow, source, mock(TargetSettingsStore.class),
                store, attendance, new PayrollSettlementAttribution(source, store, ""));
        var month = YearMonth.of(2026, 10);
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        String action = "hr:payroll:read";
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(),
                0, 0, 0, Set.of(), Set.of(action)));
        var codes = List.of("E1", "E2");
        var query = new PayrollQuery(0, 200, month.toString(), null, null, null, null, null, null, List.of("P1", "P2"));
        var seller = mock(PayrollCalculationView.class);
        var closingPayer = mock(PayrollCalculationView.class);
        var day = month.atDay(2);
        when(seller.commission()).thenReturn(BigDecimal.ZERO);
        when(seller.settledOrders()).thenReturn(List.of());
        when(closingPayer.commission()).thenReturn(n("100"));
        when(closingPayer.settledOrders()).thenReturn(List.of(
                new PayrollCollectionEvidenceView("FULL:42", "42", day, n("10000"), "FULLY_PAID")));
        when(workflow.exportSources(query)).thenReturn(List.of(
                new PayrollDetailView("P1", month.toString(), "E1", "甲", 1L, "北京", "北京", "READY", 2, seller, Instant.EPOCH),
                new PayrollDetailView("P2", month.toString(), "E2", "乙", 1L, "北京", "北京", "READY", 2, closingPayer, Instant.EPOCH)));
        when(store.employeesInScope(tenant.toString(), codes, action)).thenReturn(Map.of(
                "E1", new PayrollEmployeeView("E1", "甲", 1L, "北京", null, month.minusMonths(3).atDay(1), null, "SALES"),
                "E2", new PayrollEmployeeView("E2", "乙", 1L, "北京", null, month.minusMonths(3).atDay(1), null, "SALES")));
        when(attendance.confirmationsInScope(tenant.toString(), month, codes, action))
                .thenReturn(new HrAttendanceStore.ScopedConfirmations(Set.of(), Map.of()));
        when(source.productCategories(tenant.toString())).thenReturn(List.copyOf(categories().values()));
        when(source.productsByVariants(tenant.toString(), List.of(10L))).thenReturn(List.of(products().get(10L)));
        when(source.payrollLinesBatch(tenant.toString(), codes, month.atDay(1), month.atEndOfMonth(), List.of()))
                .thenReturn(Map.of("E1", List.of(line("L1", "42", "2026-08-01", 10, "10000", "10000")), "E2", List.of()));
        var settled = new OrderPayrollSettlementView("42", "42", "E1", "P-2", "RC-2", "E2", "乙",
                "MANUAL", day, month.minusMonths(1).atEndOfMonth(), n("10000"), BigDecimal.ZERO, "COMPLETE",
                List.of(new OrderPayrollSettlementView.ProductLine("L1", 10L, 10L, "澳洋台呢", "SET", n("1"), n("10000"))), "C1");
        when(source.payrollSettlementsBatch(tenant.toString(), codes, month.atDay(1), month.atEndOfMonth()))
                .thenReturn(Map.of("E1", List.of(), "E2", List.of(settled)));
        var reports = service.export(query);
        assertThat(reports.getFirst().salesAmount()).isEqualByComparingTo("10000");
        assertThat(reports.getFirst().collectionAmount()).isZero();
        assertThat(reports.getFirst().commission()).isZero();
        assertThat(reports.getLast().salesAmount()).isZero();
        assertThat(reports.getLast().collectionAmount()).isEqualByComparingTo("10000");
        assertThat(reports.getLast().commission()).isEqualByComparingTo("100");
        assertThat(reports.getLast().clothSales().getFirst().quantities()).containsExactly(
                new PayrollPerformanceExportView.UnitQuantity("SET", BigDecimal.ONE));
        for (var report : reports)
            assertThat(report.metrics()).filteredOn(m -> "FULLY_PAID_RECEIPT_BASIS".equals(m.code()))
                    .singleElement().satisfies(m -> assertThat(m.actual()).isEqualByComparingTo(report.collectionAmount()));

        when(seller.settledOrders()).thenReturn(List.of(
                new PayrollCollectionEvidenceView("FULL:42", "42", day, n("3000"), "FULLY_PAID")));
        assertThatThrownBy(() -> service.export(query)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("E1").hasMessageContaining("重新核算工资");

        var pending = new OrderPayrollSettlementView("42", "42", "E1", "P-2", "RC-2",
                null, null, null, day, day, n("10000"), BigDecimal.ZERO, "PAYMENT_OWNER_PENDING", List.of());
        when(source.payrollSettlementsBatch(tenant.toString(), codes, month.atDay(1), month.atEndOfMonth()))
                .thenReturn(Map.of("E1", List.of(pending), "E2", List.of(pending)));
        assertThatThrownBy(() -> service.export(query)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("E1").hasMessageContaining("重新核算工资");
    }

    @Test void exportKeepsArchivedSalesCollectionsAndPreservesManagerReportRules() {
        var workflow = mock(HrPayrollWorkflowService.class);
        var source = mock(HrPayrollSource.class);
        var targets = mock(TargetSettingsStore.class);
        var store = mock(HrPayrollStore.class);
        var attendance = mock(HrAttendanceStore.class);
        var attribution = mock(PayrollSettlementAttribution.class);
        var service = new HrPayrollPerformanceExportService(workflow, source, targets, store, attendance, attribution);
        var month = YearMonth.of(2026, 10);
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        String action = "hr:payroll:read";
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(),
                0, 0, 0, Set.of(), Set.of(action)));
        var query = new PayrollQuery(0, 200, month.toString(), null, null, null, null, null, null, List.of("P1"));
        var wage = mock(PayrollDetailView.class);
        when(wage.month()).thenReturn(month.toString());
        when(wage.employeeCode()).thenReturn("E1");
        when(wage.statusCode()).thenReturn("PAID");
        var calc = mock(PayrollCalculationView.class);
        when(wage.calculation()).thenReturn(calc);
        when(calc.settledOrders()).thenReturn(List.of(
                new PayrollCollectionEvidenceView("FULL:42", "OLD", month.atDay(4), n("9000"), "FULLY_PAID")));
        var employee = mock(PayrollEmployeeView.class);
        when(store.employeesInScope(tenant.toString(), List.of("E1"), action)).thenReturn(Map.of("E1", employee));
        when(attendance.confirmationsInScope(tenant.toString(), month, List.of("E1"), action))
                .thenReturn(new HrAttendanceStore.ScopedConfirmations(Set.of(), Map.of()));
        when(workflow.exportSources(query)).thenReturn(List.of(wage));
        when(source.payrollLinesBatch(tenant.toString(), List.of("E1"), month.atDay(1), month.atEndOfMonth(), List.of(42L)))
                .thenReturn(Map.of("E1", List.of(line("L1", "42", "2026-09-21", 10, "5000", "5000"))));

        when(employee.payrollCategory()).thenReturn("SALES");
        assertThat(service.export(query)).singleElement()
                .satisfies(report -> assertThat(report.collectionAmount()).isEqualByComparingTo("9000"));
        when(employee.payrollCategory()).thenReturn("CITY_MANAGER");
        assertThat(service.export(query)).singleElement()
                .satisfies(report -> assertThat(report.collectionAmount()).isEqualByComparingTo("5000"));
        when(attribution.applies(month)).thenReturn(true);
        assertThat(service.export(query)).singleElement().satisfies(report -> {
            assertThat(report.collectionAmount()).isEqualByComparingTo("9000");
            assertThat(report.issues()).anyMatch(issue -> issue.contains("历史回款缺少结清回款人依据"));
        });
        verify(attribution, never()).calculateBatch(anyString(), any(), anyMap());
    }

    @Test void oneReportReadsNinetyEightPayrollsOnceAndRetriesOnlyTheFailedOrderBatch() {
        var workflow = mock(HrPayrollWorkflowService.class);
        var source = mock(HrPayrollSource.class);
        var targets = mock(TargetSettingsStore.class);
        var store = mock(HrPayrollStore.class);
        var attendance = mock(HrAttendanceStore.class);
        var attribution = new PayrollSettlementAttribution(source, store, "2026-10");
        var service = new HrPayrollPerformanceExportService(workflow, source, targets, store, attendance, attribution);
        var month = YearMonth.of(2026, 10);
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(),
                0, 0, 0, Set.of(), Set.of("hr:payroll:read")));
        var wages = new ArrayList<PayrollDetailView>();
        for (int i = 1; i <= 98; i++) wages.add(new PayrollDetailView("P" + i, month.toString(), "E" + i,
                "Sales " + i, 1L, "宁波市", "宁波市", "READY", i, row().calculation(), Instant.EPOCH));
        var ids = wages.stream().map(PayrollDetailView::id).toList();
        var query = new PayrollQuery(0, 200, month.toString(), null, null, null, null, null, null, ids);
        when(workflow.export(query)).thenReturn(wages);
        when(attendance.confirmationsInScope(eq(tenant.toString()), eq(month), anyList(), eq("hr:payroll:read")))
                .thenReturn(new HrAttendanceStore.ScopedConfirmations(Set.of(), Map.of()));
        when(store.employeesInScope(eq(tenant.toString()), anyList(), eq("hr:payroll:read"))).thenAnswer(call -> {
            List<String> codes = call.getArgument(1);
            var employees = new HashMap<String, PayrollEmployeeView>();
            for (var code : codes) employees.put(code, new PayrollEmployeeView(code, code, 1L,
                    "宁波市", null, month.minusMonths(4).atDay(1), null, code.equals("E61") ? "CITY_MANAGER" : "SALES"));
            return employees;
        });
        var orderBatchSizes = new ArrayList<Integer>();
        when(source.payrollLinesBatch(eq(tenant.toString()), anyList(), eq(month.atDay(1)),
                eq(month.atEndOfMonth()), eq(List.of()))).thenAnswer(call -> {
            List<String> codes = call.getArgument(1);
            orderBatchSizes.add(codes.size());
            var orders = new HashMap<String, List<OrderPayrollLineView>>();
            for (var code : codes) orders.put(code, List.of(new OrderPayrollLineView(code, code, code, code,
                    "C1", 1L, 20L, 20L, "方便面", "BUCKET", month.atDay(1), n("1"), n("100"), n("100"),
                    n("100"), BigDecimal.ZERO, month.atDay(2), BigDecimal.ZERO, null, "COMPLETE")));
            return orders;
        });
        var settlementBatchStarts = new ArrayList<String>();
        when(source.payrollSettlementsBatch(eq(tenant.toString()), anyList(), eq(month.atDay(1)),
                eq(month.atEndOfMonth()))).thenAnswer(call -> {
            List<String> codes = call.getArgument(1);
            var first = codes.getFirst();
            boolean firstAttempt = !settlementBatchStarts.contains(first);
            settlementBatchStarts.add(first);
            if (first.equals("E61") && firstAttempt)
                throw new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR, "settlement source failure");
            var receipts = new HashMap<String, List<OrderPayrollSettlementView>>();
            for (var code : codes) receipts.put(code, List.of());
            if (receipts.containsKey("E61")) receipts.put("E61", List.of(new OrderPayrollSettlementView(
                    "61", "结清单", "E1", "PAY1", "PAY1", "E61", "收款人", "确认凭证", month.atDay(2),
                    month.atDay(2), n("936"), n("0"), "COMPLETE",
                    List.of(new OrderPayrollSettlementView.ProductLine("61", 20L, 20L, "方便面", "BUCKET", n("1"), n("936"))), "C1")));
            return receipts;
        });
        when(source.productsByVariants(tenant.toString(), List.of(20L))).thenReturn(List.of(products().get(20L)));
        when(source.productCategories(tenant.toString())).thenReturn(List.copyOf(categories().values()));

        var combined = service.exportReport(query);
        assertThat(combined.records()).containsExactlyElementsOf(wages);
        var reports = combined.facts();
        assertThat(reports).extracting(PayrollPerformanceExportView::payrollId).containsExactlyElementsOf(ids);
        assertThat(reports).extracting(PayrollPerformanceExportView::payrollRevision)
                .containsExactlyElementsOf(wages.stream().map(PayrollDetailView::revision).toList());
        assertThat(reports).allSatisfy(report -> {
            assertThat(report.salesAmount()).isEqualByComparingTo("100");
            assertThat(report.collectionAmount()).isEqualByComparingTo(report.employeeCode().equals("E61") ? "936" : "0");
        });
        assertThat(orderBatchSizes).containsExactly(20, 20, 20, 20, 18);
        assertThat(settlementBatchStarts).containsExactly("E1", "E21", "E41", "E61", "E61", "E81");
        verify(workflow).export(query);
        verify(workflow, never()).exportSources(query);
        verify(attendance).confirmationsInScope(eq(tenant.toString()), eq(month), anyList(), anyString());
        verify(store).employeesInScope(eq(tenant.toString()), anyList(), anyString());
        verify(source).productsByVariants(tenant.toString(), List.of(20L));
        verify(source, never()).payrollLines(anyString(), any(), any(), any());
        verify(store, never()).employee(anyString(), anyString(), anyString());

        settlementBatchStarts.clear();
        when(source.payrollSettlementsBatch(eq(tenant.toString()), anyList(), eq(month.atDay(1)),
                eq(month.atEndOfMonth()))).thenAnswer(call -> {
            List<String> codes = call.getArgument(1);
            var first = codes.getFirst();
            settlementBatchStarts.add(first);
            if (first.equals("E61")) throw new ResourceAccessException("persistent connection failure");
            var receipts = new HashMap<String, List<OrderPayrollSettlementView>>();
            for (var code : codes) receipts.put(code, List.of());
            return receipts;
        });
        assertThatThrownBy(() -> service.exportReport(query))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.HR_PAYROLL_REPORT_SOURCE_UNAVAILABLE);
                    assertThat(error.getMessage()).contains("整单付清回款", "未生成报表");
                });
        assertThat(settlementBatchStarts).containsExactly("E1", "E21", "E41", "E61", "E61");
    }

    @Test void authorizationAndSelectionMustPassBeforeReadingOtherDomains() {
        var workflow = mock(HrPayrollWorkflowService.class);
        var source = mock(HrPayrollSource.class);
        var targets = mock(TargetSettingsStore.class);
        var service = new HrPayrollPerformanceExportService(workflow, source, targets,
                mock(HrPayrollStore.class), mock(HrAttendanceStore.class), mock(PayrollSettlementAttribution.class));
        var query = new PayrollQuery(0, 200, "2026-10", null, null, null, null, null, null, List.of("P1"));
        assertThatThrownBy(() -> service.exportReport(query)).isInstanceOf(AuthorizationDeniedException.class);
        UUID user = UUID.randomUUID(), tenant = UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("hr:payroll:read")));
        when(workflow.export(query)).thenThrow(new IllegalArgumentException("无权导出所选工资单"));
        assertThatThrownBy(() -> service.exportReport(query)).hasMessageContaining("无权导出");
        verifyNoInteractions(source, targets);
    }

    @Test void reportHttpRouteReturnsBothSectionsAndPreservesTheSourceFailureStatus() throws Exception {
        var service = mock(HrPayrollPerformanceExportService.class);
        var row = row();
        var report = HrPayrollPerformanceExportService.summarize(row, List.of(), products(), categories(), null, null);
        var query = new PayrollQuery(0, 20, "2026-10", null, null, null, null, null, null, List.of("P1"));
        var mvc = MockMvcBuilders.standaloneSetup(new HrPayrollPerformanceExportController(service,
                mock(HrPayrollCommissionReviewService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(service.exportReport(query)).thenReturn(new PayrollReportExportView(List.of(row), List.of(report)))
                .thenThrow(new BusinessException(ErrorCode.HR_PAYROLL_REPORT_SOURCE_UNAVAILABLE, "整单付清回款数据读取失败", List.of()));

        var request = post("/api/v1/hr/payroll/report-export").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"begin":0,"step":20,"month":"2026-10","payrollIds":["P1"]}
                        """);
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.data.records[0].id").value("P1"))
                .andExpect(jsonPath("$.data.facts[0].payrollId").value("P1"));
        mvc.perform(request).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("HR_PAYROLL_REPORT_SOURCE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }
}
