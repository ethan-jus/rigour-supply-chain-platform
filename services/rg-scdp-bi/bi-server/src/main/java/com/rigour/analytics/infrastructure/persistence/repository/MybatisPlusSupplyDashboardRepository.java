package com.rigour.analytics.infrastructure.persistence.repository;

import com.rigour.analytics.api.v1.AnalyticsSupplyDashboardApi.OverviewRankingKind;
import com.rigour.analytics.api.v1.model.SupplyDashboardReceiptDetailsView;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.rigour.analytics.application.model.BiBusinessTime;
import com.rigour.analytics.application.model.SupplyDashboardFilter;
import com.rigour.analytics.application.port.out.SupplyDashboardStore;
import com.rigour.analytics.infrastructure.persistence.entity.SupplyDashboardSourceMarkerEntity;
import com.rigour.analytics.infrastructure.persistence.mapper.SupplyDashboardQueryMapper;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/** MyBatis-Plus 供应链 BI 看板仓储。 */
@Repository
public class MybatisPlusSupplyDashboardRepository
        extends ServiceImpl<SupplyDashboardQueryMapper, SupplyDashboardSourceMarkerEntity>
        implements SupplyDashboardStore {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.rigour.shared.cache.QueryCache queryCache = com.rigour.shared.cache.QueryCache.disabled();

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate scopeJdbc;

    /** 导入操作既核验新地区，也锁定并核验既有记录，避免把范围外成本搬入本地区后覆盖。 */
    private void requireCityCostScope(String tenant, List<CityCostImportRow> rows) {
        var context =
                com.rigour.tenant.iam.client.SupplyAuthorizationContext.current().orElse(null);
        if (context == null || !context.active()) return;
        var policy =
                com.rigour.tenant.iam.client.SupplyAuthorizationContext.requireAction(
                        "analytics:city-cost:write");
        if (!policy.functionAllowed())
            throw new com.rigour.shared.context.AuthorizationDeniedException(
                    "analytics:city-cost:write");
        var predicate =
                com.rigour.analytics.infrastructure.persistence.scope.BiScopePredicates.predicate(
                        policy, "CITY");
        for (var row : rows) {
            var regions = new java.util.ArrayList<String>();
            regions.add(row.regionCode());
            regions.addAll(
                    scopeJdbc.queryForList(
                            "SELECT region_code FROM bi_city_cost_record WHERE tenant_id=? AND"
                                    + " source_system_code=? AND source_record_id=? FOR UPDATE",
                            String.class,
                            tenant,
                            row.sourceSystemCode(),
                            row.sourceRecordId()));
            for (String region : regions) {
                var args = new java.util.ArrayList<Object>(List.of(region, tenant));
                args.addAll(predicate.args());
                int count =
                        scopeJdbc.queryForObject(
                                "SELECT COUNT(*) FROM (SELECT ? AS region_code) f LEFT JOIN"
                                        + " bi_region_authority a ON a.tenant_id=? AND"
                                        + " a.region_code=f.region_code WHERE "
                                        + predicate.text(),
                                Integer.class,
                                args.toArray());
                if (count != 1)
                    throw new com.rigour.shared.context.AuthorizationDeniedException(
                            "analytics:city-cost:write");
            }
        }
    }

    private static final BigDecimal BACKFILL_AMOUNT_TOLERANCE = new BigDecimal("0.01");

    private final HrDashboardTargets targets;

    public MybatisPlusSupplyDashboardRepository(SupplyDashboardQueryMapper mapper, HrDashboardTargets targets) {
        this.targets=targets;
        this.baseMapper = mapper;
    }

    @Override
    @Transactional(readOnly = true)
    public SupplyDashboardReceiptDetailsView receiptDetails(String tenantId,
            SupplyDashboardFilter filter, String kind, int begin, int step) {
        var mapper = getBaseMapper();
        var summary = mapper.receiptDetails(tenantId, local(filter.from()), local(filter.to()),
                filter.regionCode(), filter.ownerStaffCode(), filter.customerTypeCode(),
                filter.sourceSystemCode(), kind, true, begin, step).getFirst();
        var rows = mapper.receiptDetails(tenantId, local(filter.from()), local(filter.to()),
                filter.regionCode(), filter.ownerStaffCode(), filter.customerTypeCode(),
                filter.sourceSystemCode(), kind, false, begin, step);
        return new SupplyDashboardReceiptDetailsView(((Number) summary.get("total")).longValue(),
                decimal(summary, "amount"), rows.stream().map(row -> new SupplyDashboardReceiptDetailsView.Row(
                        text(row, "id"), text(row, "paymentNo"), text(row, "orderNo"),
                        text(row, "customerName"), text(row, "regionName"), text(row, "ownerStaffName"),
                        instant(row, "occurredAt"), decimal(row, "orderAmount"), decimal(row, "paidAmount"),
                        decimal(row, "unpaidAmount"))).toList());
    }

    @Override
    @Transactional(readOnly = true)
    public SupplyDashboardData overview(String tenantId, SupplyDashboardFilter filter) {
        return queryCache.read(tenantId, "overview", filter, 60,
                new tools.jackson.core.type.TypeReference<>() {}, () -> loadOverview(tenantId, filter));
    }

    @Override
    @Transactional(readOnly = true)
    public OperatingOverviewData operatingOverview(
            String tenantId, SupplyDashboardFilter filter, boolean comparison, boolean includeReceipts) {
        return queryCache.read(tenantId, "operatingOverviewCoreReceiptsV2", List.of(filter, comparison, includeReceipts), 60,
                new tools.jackson.core.type.TypeReference<>() {},
                () -> loadOperatingOverview(tenantId, filter, comparison, includeReceipts));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductSalesItem> operatingOverviewRanking(
            String tenantId, SupplyDashboardFilter filter, OverviewRankingKind kind) {
        return queryCache.read(tenantId, "operatingOverviewRanking", List.of(filter, kind), 60,
                new tools.jackson.core.type.TypeReference<>() {},
                () -> {
                    var mapper = getBaseMapper();
                    var from = local(filter.from());
                    var to = local(filter.to());
                    var rows = kind == OverviewRankingKind.PRODUCT
                            ? mapper.productSalesRanking(tenantId, from, to, filter.regionCode(),
                                    filter.ownerStaffCode(), filter.customerTypeCode(),
                                    filter.productCategoryId(), filter.sourceSystemCode())
                            : mapper.categorySalesRanking(tenantId, from, to, filter.regionCode(),
                                    filter.ownerStaffCode(), filter.customerTypeCode(),
                                    filter.productCategoryId(), filter.sourceSystemCode());
                    return rows.stream().limit(6).map(MybatisPlusSupplyDashboardRepository::productSales).toList();
                });
    }

    private OperatingOverviewData loadOperatingOverview(
            String tenantId, SupplyDashboardFilter filter, boolean comparison, boolean includeReceipts) {
        var mapper = getBaseMapper();
        var from = local(filter.from());
        var to = local(filter.to());
        var region = filter.regionCode();
        var owner = filter.ownerStaffCode();
        var customer = filter.customerTypeCode();
        var category = filter.productCategoryId();
        var source = filter.sourceSystemCode();
        var firstMonth = YearMonth.from(filter.from().atZone(BiBusinessTime.ZONE));
        var lastMonth = YearMonth.from(filter.to().atZone(BiBusinessTime.ZONE));
        var goalValues = comparison || category != null
                ? List.<com.rigour.hr.api.v1.model.TargetSettingsModels.Target>of()
                : targets.values(tenantId, YearMonth.of(firstMonth.getYear(), 1).toString(),
                        YearMonth.of(lastMonth.getYear(), 12).toString());
        var departmentGoals = goalValues.stream()
                .filter(goal -> "CITY".equals(goal.dimensionType()))
                .filter(goal -> "RECEIPT_AMOUNT".equals(goal.metric()) || "YANGZHANGGUI_SALES_AMOUNT".equals(goal.metric()))
                .filter(goal -> {
                    var month = YearMonth.parse(goal.month());
                    return !month.isBefore(firstMonth) && !month.isAfter(lastMonth);
                })
                .toList();
        return new OperatingOverviewData(
                sales(mapper.salesSummary(tenantId, from, to, region, owner, customer, source)),
                mapper.salesTrend(tenantId, from, to, region, owner, customer, source).stream()
                        .map(MybatisPlusSupplyDashboardRepository::trend).toList(),
                mapper.citySalesRanking(tenantId, from, to, region, owner, customer, source).stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking).toList(),
                includeReceipts ? operatingReceiptDays(tenantId, filter) : List.of(),
                comparison || category != null ? null
                        : retention(mapper.customerRetention(tenantId, from, to, region, owner, customer, source)),
                goalValues.isEmpty() ? List.of() : targets.cityGoals(tenantId, goalValues, region),
                owner == null && customer == null && source == null && !departmentGoals.isEmpty()
                        ? targets.completions(tenantId, filter, "CITY", departmentGoals) : List.of(),
                mapper.operatingOverviewFreshness(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::freshness).toList());
    }

    @Override
    public List<CityReceiptDay> operatingReceiptDays(String tenantId, SupplyDashboardFilter filter) {
        return getBaseMapper().operatingReceiptDays(tenantId, local(filter.from()), local(filter.to()),
                        filter.regionCode(), filter.ownerStaffCode(), filter.customerTypeCode(), filter.sourceSystemCode())
                .stream().map(row -> new CityReceiptDay(text(row, "receiptDay"), text(row, "regionCode"),
                        text(row, "regionName"), decimal(row, "receiptAmount"), decimal(row, "confirmedAmount"))).toList();
    }

    @Override
    public BigDecimal settledPerformance(String tenantId, SupplyDashboardFilter filter) {
        // 复用受授权及客户地区限制的结清贡献。逐人只计一次，不依赖是否设置目标或在职名册。
        if (filter.productCategoryId() != null || filter.customerTypeCode() != null || filter.sourceSystemCode() != null)
            return null;
        var mapper = getBaseMapper();
        if (!mapper.salesSettlementReady(tenantId)) return null;
        BigDecimal total = BigDecimal.ZERO;
        for (var row : mapper.targetSalesSettlements(tenantId, local(filter.from()), local(filter.to()),
                filter.regionCode(), filter.ownerStaffCode())) {
            if (row.get("actualValue") == null) return null;
            total = total.add(decimal(row, "actualValue"));
        }
        return total;
    }

    @Override
    public BoardOverviewData boardOverview(String tenantId, SupplyDashboardFilter filter, boolean city, boolean comparison) {
        return queryCache.read(tenantId, "boardOverview", List.of(filter, city, comparison), 60,
                new tools.jackson.core.type.TypeReference<>() {}, () -> loadBoardOverview(tenantId, filter, city, comparison));
    }

    private BoardOverviewData loadBoardOverview(String tenantId, SupplyDashboardFilter filter, boolean city, boolean comparison) {
        var mapper = getBaseMapper();
        var from = local(filter.from());
        var to = local(filter.to());
        var region = filter.regionCode();
        var owner = filter.ownerStaffCode();
        var customer = filter.customerTypeCode();
        var source = filter.sourceSystemCode();
        boolean includeRetention = !city && !comparison;
        var rows = mapper.boardOrderMetrics(tenantId, from, to, region, owner, customer, source, includeRetention);
        var total = rows.stream().filter(row -> text(row, "period") == null).findFirst().orElse(Map.of());
        var trend = rows.stream().filter(row -> text(row, "period") != null)
                .map(row -> new TrendPoint("sales_amount", text(row, "period"),
                        decimal(row, "salesAmount"), decimal(row, "paidAmount")))
                .toList();
        var cities = city ? mapper.citySalesRanking(tenantId, from, to, region, owner, customer, source)
                .stream().map(MybatisPlusSupplyDashboardRepository::ranking).toList() : List.<RankingItem>of();
        var people = city ? mapper.salesRanking(tenantId, from, to, region, owner, customer, source)
                .stream().map(MybatisPlusSupplyDashboardRepository::ranking).toList() : List.<RankingItem>of();
        var goals = !comparison && (city || owner != null)
                && customer == null && source == null && filter.productCategoryId() == null
                ? targets.values(tenantId, YearMonth.from(from.plusHours(8)).toString(),
                        YearMonth.from(to.plusHours(8)).toString())
                : List.<com.rigour.hr.api.v1.model.TargetSettingsModels.Target>of();
        return new BoardOverviewData(
                sales(total), trend, cities, people,
                city && owner == null && !goals.isEmpty() ? targets.completions(tenantId, filter, "CITY", goals) : List.of(),
                goals.isEmpty() ? List.of() : targets.completions(tenantId, filter, "SALES_OWNER", goals),
                includeRetention ? retention(total) : null,
                mapper.operatingOverviewFreshness(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::freshness).toList());
    }

    private SupplyDashboardData loadOverview(String tenantId, SupplyDashboardFilter filter) {
        LocalDateTime from = local(filter.from());
        LocalDateTime to = local(filter.to());
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        boolean comparableTargets =
                filter.productCategoryId() == null
                        && filter.customerTypeCode() == null
                        && filter.sourceSystemCode() == null;
        var targetValues = comparableTargets ? targets.values(tenantId,java.time.YearMonth.from(from.plusHours(8)).toString(),java.time.YearMonth.from(to.plusHours(8)).toString()) : List.<com.rigour.hr.api.v1.model.TargetSettingsModels.Target>of();
        SalesSummary sales =
                sales(
                        mapper.salesSummary(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()));
        CustomerSummary customers =
                customers(
                        mapper.customerSummary(
                                tenantId,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode()));
        CollectionSummary collections =
                collections(
                        mapper.collectionSummary(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()));
        ProfitSummary profit =
                profit(
                        mapper.profitSummary(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode()));
        PaymentRiskSummary paymentRisk =
                paymentRisk(
                        mapper.paymentRiskSummary(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()));
        CityCostSummary cityCost =
                cityCostSummary(mapper.cityCostSummary(tenantId, from, to, filter.regionCode()));
        List<RankingItem> citySalesRanking =
                mapper
                        .citySalesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList();
        return new SupplyDashboardData(
                sales,
                customers,
                collections,
                profit,
                paymentRisk,
                cityCost,
                mapper
                        .salesTrend(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::trend)
                        .toList(),
                mapper
                        .collectionTrend(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::trend)
                        .toList(),
                mapper.cityCostTrend(tenantId, from, to, filter.regionCode()).stream()
                        .map(MybatisPlusSupplyDashboardRepository::trend)
                        .toList(),
                citySalesRanking,
                salesRankingWithCities(tenantId, from, to, filter),
                mapper
                        .salesMonthlyPerformance(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::salesMonthlyPerformance)
                        .toList(),
                mapper
                        .cityCollectionRateRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList(),
                mapper
                        .sourceSystemBreakdown(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList(),
                mapper
                        .productSalesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::productSales)
                        .toList(),
                mapper
                        .skuSalesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::productSales)
                        .toList(),
                mapper
                        .categorySalesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::productSales)
                        .toList(),
                mapper
                        .brandSalesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::productSales)
                        .toList(),
                mapper
                        .paymentRiskCityRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList(),
                mapper
                        .paymentRiskSalesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList(),
                mapper
                        .paymentAgingBuckets(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::paymentAgingBucket)
                        .toList(),
                comparableTargets && filter.ownerStaffCode()==null ? targets.completions(tenantId,filter,"CITY",targetValues) : List.of(),
                comparableTargets ? targets.completions(tenantId,filter,"SALES_OWNER",targetValues) : List.of(),
                mapper
                        .customerSegmentSummary(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::customerSegment)
                        .toList(),
                mapper
                        .customerActivityRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::customerActivity)
                        .toList(),
                mapper
                        .customerChurnRiskRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::customerActivity)
                        .toList(),
                mapper.inventoryItemSummary(tenantId, from, to, filter.productCategoryId()).stream()
                        .map(MybatisPlusSupplyDashboardRepository::inventoryItemSummary)
                        .toList(),
                mapper
                        .inventoryReplenishment(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::inventoryReplenishment)
                        .toList(),
                mapper
                        .cityCostRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::cityCost)
                        .toList(),
                mapper
                        .inventoryRisks(tenantId, filter.regionCode(), filter.productCategoryId())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::risk)
                        .toList(),
                mapper.dataFreshness(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::freshness)
                        .toList());
    }

    @Override
    @Transactional(readOnly = true)
    public OperatingAnalysisData operatingAnalysis(
            String tenantId, SupplyDashboardFilter filter, SupplyDashboardFilter previousFilter) {
        return operatingAnalysis(tenantId, filter, previousFilter, false);
    }

    @Override
    public OperatingAnalysisData operatingAnalysis(
            String tenantId, SupplyDashboardFilter filter, SupplyDashboardFilter previousFilter, boolean cityBoard) {
        return queryCache.read(tenantId, "operatingAnalysis", List.of(filter, previousFilter, cityBoard), 60,
                new tools.jackson.core.type.TypeReference<>() {}, () -> loadOperatingAnalysis(tenantId, filter, previousFilter, cityBoard));
    }

    private OperatingAnalysisData loadOperatingAnalysis(
            String tenantId, SupplyDashboardFilter filter, SupplyDashboardFilter previousFilter, boolean cityBoard) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime from = local(filter.from());
        LocalDateTime to = local(filter.to());
        return new OperatingAnalysisData(
                cityBoard ? List.of() : mapper
                        .salesRanking(
                                tenantId,
                                local(previousFilter.from()),
                                local(previousFilter.to()),
                                previousFilter.regionCode(),
                                previousFilter.ownerStaffCode(),
                                previousFilter.customerTypeCode(),
                                previousFilter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList(),
                cityBoard ? List.of() : mapper
                        .cityProducts(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(
                                row ->
                                        new CityProductItem(
                                                text(row, "regionCode"),
                                                text(row, "regionName"),
                                                text(row, "categoryCode"),
                                                text(row, "categoryName"),
                                                decimal(row, "salesAmount"),
                                                number(row, "orderCount"),
                                                number(row, "customerCount")))
                        .toList(),
                cityBoard ? List.of() : mapper
                        .cityCustomers(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(
                                row ->
                                        new CityCustomerItem(
                                                text(row, "regionCode"), text(row, "regionName"),
                                                number(row, "orderingCustomerCount"),
                                                        number(row, "repeatCustomerCount")))
                        .toList(),
                mapper
                        .salesReceipts(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(
                                row ->
                                        new SalesReceiptItem(
                                                text(row, "ownerStaffCode"),
                                                text(row, "ownerStaffName"),
                                                decimal(row, "paidAmount"),
                                                number(row, "paymentCount"),
                                                number(row, "customerCount")))
                        .toList(),
                mapper.cityReceipts(tenantId, from, to, filter.regionCode(), filter.ownerStaffCode(),
                        filter.customerTypeCode(), filter.sourceSystemCode()).stream()
                        .map(row -> new CityReceiptItem(text(row, "regionCode"), text(row, "regionName"),
                                decimal(row, "receiptAmount"), number(row, "paymentCount"), number(row, "customerCount")))
                        .toList(),
                retention(mapper.customerRetention(tenantId, from, to, filter.regionCode(),
                        filter.ownerStaffCode(), filter.customerTypeCode(), filter.sourceSystemCode())),
                targets.cityGoals(tenantId,from.plusHours(8).getYear(),filter.regionCode()),
                mapper.citySalesPeople(tenantId, from, to, filter.regionCode(), filter.ownerStaffCode()).stream()
                        .map(row -> new SalesPerson(text(row, "ownerStaffCode"), text(row, "ownerStaffName"),
                                text(row, "employmentStatus"))).toList());
    }

    private static CustomerRetention retention(Map<String, Object> row) {
        return new CustomerRetention(number(row, "orderingCustomerCount"), number(row, "returningCustomerCount"),
                number(row,"newCustomerCount"),number(row,"annualReturningCustomerCount"));
    }

    @Override
    public Optional<Instant> latestSalesOrderDate(String tenantId) {
        return Optional.ofNullable(getBaseMapper().latestSalesOrderDate(tenantId))
                .map(value -> value.toInstant(ZoneOffset.UTC));
    }

    @Override
    public TrustData trust(String tenantId) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        return new TrustData(
                runOrNull(mapper.latestRefreshRun(tenantId)),
                mapper.trustSources(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::trustSource)
                        .toList());
    }

    @Override
    public ReconciliationData reconciliation(String tenantId, SupplyDashboardFilter filter) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime from = local(filter.from());
        LocalDateTime to = local(filter.to());
        List<Map<String, Object>> rows =
                List.of(
                        mapper.salesOrderReconciliation(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()),
                        mapper.cityAttributionReconciliation(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()),
                        mapper.paymentReconciliation(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()),
                        mapper.customerReconciliation(
                                tenantId,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode()),
                        mapper.customerContactReconciliation(
                                tenantId,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode()),
                        mapper.productReconciliation(tenantId, filter.productCategoryId()),
                        mapper.saleableProductReconciliation(tenantId, filter.productCategoryId()),
                        mapper.orderLineReconciliation(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode()),
                        mapper.estimatedGrossProfitReconciliation(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.productCategoryId(),
                                filter.sourceSystemCode()),
                        mapper.paymentRiskReconciliation(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode()),
                        mapper.inventoryReconciliation(
                                tenantId, filter.regionCode(), filter.productCategoryId()),
                        mapper.inventoryOperationReconciliation(
                                tenantId, from, to, filter.productCategoryId()),
                        mapper.cityCostReconciliation(tenantId, from, to, filter.regionCode()));
        return new ReconciliationData(
                filter.from(),
                filter.to(),
                Instant.now(),
                rows.stream().map(MybatisPlusSupplyDashboardRepository::reconciliation).toList());
    }

    @Override
    public FilterOptions filterOptions(String tenantId) {
        return queryCache.read(tenantId, "filterOptions", "options", 60,
                new tools.jackson.core.type.TypeReference<>() {}, () -> loadFilterOptions(tenantId));
    }

    private FilterOptions loadFilterOptions(String tenantId) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        return new FilterOptions(
                mapper.regionOptions(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::option)
                        .toList(),
                mapper.salesOwnerOptions(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::option)
                        .toList(),
                mapper.customerTypeOptions(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::option)
                        .toList(),
                mapper.productCategoryOptions(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::option)
                        .toList(),
                mapper.sourceSystemOptions(tenantId).stream()
                        .map(MybatisPlusSupplyDashboardRepository::option)
                        .toList());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.analytics.infrastructure.persistence.scope.BiSourceSnapshotProjector sources;

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.analytics.infrastructure.persistence.scope.BiAuthorityProjector authority;

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.analytics.infrastructure.persistence.scope.BiPeopleProjector people;

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.analytics.infrastructure.persistence.scope.BiDashboardProductProjector dashboardProducts;

    @Override
    public long refreshDashboardProductFacts(String tenant, long runId, Instant syncedAt, boolean incremental) {
        return dashboardProducts.refresh(tenant, runId, syncedAt, incremental);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.analytics.application.port.out.EmployeeAnalyticsStore employeeAnalytics;

    @Override
    public void synchronizeSourceSnapshots(String tenant) {
        sources.refresh(java.util.UUID.fromString(tenant));
        // 经营同步已镜像 HR；销售榜的离职状态必须同步更新，不依赖拜访服务。
        employeeAnalytics.refresh(tenant, Instant.now());
        authority.refresh(java.util.UUID.fromString(tenant));
        dashboardProducts.retireMissingFacts(tenant);
    }

    @Override
    public void synchronizePeopleSnapshots(String tenant) {
        people.refresh(java.util.UUID.fromString(tenant));
    }

    @Override
    public List<String> refreshTenantIds() {
        return getBaseMapper().refreshTenantIds();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean acquireRefreshLock(
            String tenantId, String lockCode, Instant now, Instant lockedUntil) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localNow = local(now);
        mapper.ensureRefreshLock(tenantId, lockCode, "供应链 BI 刷新锁", localNow);
        return mapper.acquireRefreshLock(tenantId, lockCode, localNow, local(lockedUntil)) > 0;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void releaseRefreshLock(
            String tenantId,
            String lockCode,
            String statusCode,
            Instant now,
            String failureReason) {
        getBaseMapper()
                .releaseRefreshLock(tenantId, lockCode, statusCode, local(now), failureReason);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RefreshRun createRefreshRun(String tenantId, String jobCode, Instant startedAt) {
        LocalDateTime localStartedAt = local(startedAt);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        mapper.insertRefreshRun(tenantId, jobCode, localStartedAt);
        return run(mapper.refreshRunByStart(tenantId, jobCode, localStartedAt));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RefreshRun completeRefreshRun(
            Long runId,
            Instant completedAt,
            Instant watermarkTime,
            long pulledCount,
            long upsertedCount,
            long skippedCount) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        mapper.completeRefreshRun(
                runId,
                local(completedAt),
                localOrNull(watermarkTime),
                pulledCount,
                upsertedCount,
                skippedCount);
        return run(mapper.refreshRun(runId));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RefreshRun failRefreshRun(
            Long runId,
            Instant completedAt,
            long pulledCount,
            long upsertedCount,
            long skippedCount,
            String failureReason) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        mapper.failRefreshRun(
                runId, local(completedAt), pulledCount, upsertedCount, skippedCount, failureReason);
        return run(mapper.refreshRun(runId));
    }

    @Override
    public Optional<Instant> checkpointWatermark(String tenantId, String sourceCode) {
        return Optional.ofNullable(
                instant(
                        getBaseMapper().checkpointWatermark(tenantId, sourceCode),
                        "watermarkTime"));
    }

    @Override
    public boolean scheduledTargetMissing(String tenantId, String sourceCode, Instant from) {
        // 经营城市、冻结归属和撤单是转换后的结果。日间只补窗口外漏行，完整核对留给每日批次。
        return switch (sourceCode) {
            case "ORDER_SALES_ORDER" -> getBaseMapper().missingOrder(tenantId, local(from));
            case "ORDER_SALES_ORDER_LINE" -> getBaseMapper().missingOrderLine(tenantId, local(from));
            case "ORDER_PAYMENT_RECORD" -> getBaseMapper().missingPayment(tenantId, local(from));
            default -> refreshTargetNeedsBackfill(tenantId, sourceCode);
        };
    }

    @Override
    public boolean refreshTargetNeedsBackfill(String tenantId, String sourceCode) {
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        return switch (sourceCode) {
            case "CRM_CUSTOMER" ->
                    targetBehind(
                            mapper.crmCustomerSourceTotal(tenantId),
                            mapper.biCustomerDimTotal(tenantId));
            case "ORDER_SALES_ORDER" ->
                    targetBehind(
                            mapper.orderSourceBackfillHealth(tenantId),
                            mapper.biSalesOrderFactBackfillHealth(tenantId));
            case "ORDER_SALES_ORDER_LINE" ->
                    targetBehind(
                            mapper.orderLineSourceBackfillHealth(tenantId),
                            mapper.biSalesOrderLineFactBackfillHealth(tenantId));
            case "ERP_PRODUCT" ->
                    targetBehind(
                            mapper.productSourceTotal(tenantId),
                            mapper.biProductDimTotal(tenantId));
            case "ORDER_PAYMENT_RECORD" ->
                    targetBehind(
                            mapper.paymentSourceBackfillHealth(tenantId),
                            mapper.biSalesPaymentFactBackfillHealth(tenantId));
            default -> false;
        };
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateCheckpoint(
            String tenantId,
            String sourceCode,
            String sourceName,
            Instant watermarkTime,
            Instant successTime,
            Long runId) {
        queryCache.changed(tenantId);
        getBaseMapper()
                .updateCheckpoint(
                        tenantId,
                        sourceCode,
                        sourceName,
                        local(watermarkTime),
                        local(successTime),
                        runId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshCustomerDim(
            String tenantId, Instant from, Instant to, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localFrom = local(from);
        LocalDateTime localTo = local(to);
        LocalDateTime localSyncedAt = local(syncedAt);
        Map<String, Object> summary = mapper.customerSourceSummary(tenantId, localFrom, localTo);
        int affected =
                mapper.upsertCustomerDimFromSource(tenantId, localFrom, localTo, localSyncedAt);
        affected += mapper.backfillCustomerContactSnapshots(tenantId, localSyncedAt);
        // 仅移除上游消失的属性，保留历史补录及清空。
        mapper.removeMissingCustomerAttributes(tenantId);
        affected += mapper.refreshCustomerAttributes(tenantId, localSyncedAt);
        mapper.completeCustomerAttributes(tenantId, localSyncedAt);
        // 销售部城市目录每小时同步，包含零成交城市，独立于销售拜访。
        mapper.clearCityDimension(tenantId);
        affected += mapper.refreshCityDimension(tenantId);
        return sourceResult("CRM_CUSTOMER", "客户/门店", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshSalesOrderFact(
            String tenantId, Instant from, Instant to, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localFrom = local(from);
        LocalDateTime localTo = local(to);
        Map<String, Object> summary = mapper.orderSourceSummary(tenantId, localFrom, localTo);
        int affected =
                mapper.upsertSalesOrderFactFromSource(
                        tenantId, localFrom, localTo, local(syncedAt));
        // 在事实写入事务内按成交时的员工部门归属业绩。
        affected += mapper.alignOperatingOrderCities(tenantId);
        return sourceResult("ORDER_SALES_ORDER", "销售订单", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshSalesOrderLineFact(
            String tenantId, Instant from, Instant to, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localFrom = local(from);
        LocalDateTime localTo = local(to);
        Map<String, Object> summary = mapper.orderLineSourceSummary(tenantId, localFrom, localTo);
        int affected =
                mapper.upsertSalesOrderLineFactFromSource(
                        tenantId, localFrom, localTo, local(syncedAt));
        affected += mapper.alignOperatingOrderLineCities(tenantId);
        return sourceResult("ORDER_SALES_ORDER_LINE", "销售订单行", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshProductDim(
            String tenantId, Instant from, Instant to, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localFrom = local(from);
        LocalDateTime localTo = local(to);
        Map<String, Object> summary = mapper.productSourceSummary(tenantId, localFrom, localTo);
        int affected =
                mapper.upsertProductDimFromSource(tenantId, localFrom, localTo, local(syncedAt));
        mapper.retireCategorySnapshot(tenantId);
        affected += mapper.refreshCategorySnapshot(tenantId, local(syncedAt));
        var closure =
                com.rigour.analytics.application.model.ProductCategoryHierarchy.closure(
                        mapper.categoryHierarchy(tenantId));
        mapper.clearCategoryClosure(tenantId);
        for (int index = 0; index < closure.size(); index += 500)
            affected +=
                    mapper.insertCategoryClosure(
                            tenantId,
                            closure.subList(index, Math.min(index + 500, closure.size())));
        affected += mapper.alignOrderLineProductDimensions(tenantId);
        affected += mapper.alignInventoryProductDimensions(tenantId);
        affected += mapper.alignOperationProductDimensions(tenantId);
        return sourceResult("ERP_PRODUCT", "ERP商品", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshSalesPaymentFact(
            String tenantId, Instant from, Instant to, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localFrom = local(from);
        LocalDateTime localTo = local(to);
        Map<String, Object> summary = mapper.paymentSourceSummary(tenantId, localFrom, localTo);
        int affected =
                mapper.upsertSalesPaymentFactFromSource(
                        tenantId, localFrom, localTo, local(syncedAt));
        affected += mapper.alignOperatingPaymentCities(tenantId);
        return sourceResult("ORDER_PAYMENT_RECORD", "销售回款记录", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public long alignFrozenOrderAttribution(String tenantId, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localSyncedAt = local(syncedAt);
        long affected = 0;
        affected += mapper.alignOrderFactAttribution(tenantId, localSyncedAt);
        affected += mapper.alignOrderLineAttribution(tenantId, localSyncedAt);
        affected += mapper.alignPaymentOrderAttribution(tenantId, localSyncedAt);
        mapper.clearCityDimension(tenantId);
        affected += mapper.refreshCityDimension(tenantId);
        affected += mapper.alignOperatingOrderCities(tenantId);
        affected += mapper.alignOperatingOrderLineCities(tenantId);
        affected += mapper.alignOperatingPaymentCities(tenantId);
        return affected;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshInventoryBalanceCurrent(String tenantId, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        Map<String, Object> summary = mapper.inventorySourceSummary(tenantId);
        LocalDateTime localSyncedAt = local(syncedAt);
        mapper.markInventorySnapshotDeleted(tenantId, localSyncedAt);
        int affected = mapper.upsertInventoryBalanceCurrentFromSource(tenantId, localSyncedAt);
        return sourceResult("ERP_STOCK_BALANCE", "库存余额", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshInventoryOperationFact(String tenantId, Instant syncedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        Map<String, Object> summary = mapper.inventoryOperationSourceSummary(tenantId);
        LocalDateTime localSyncedAt = local(syncedAt);
        mapper.markInventoryOperationFactDeleted(tenantId, localSyncedAt);
        int affected = mapper.upsertProcurementOperationFactFromSource(tenantId, localSyncedAt);
        affected += mapper.upsertSalesShipmentOperationFactFromSource(tenantId, localSyncedAt);
        return sourceResult("ERP_INVENTORY_OPERATION", "采购/发货流转", summary, affected);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SourceRefreshResult refreshReconciliationCurrent(
            String tenantId, Instant from, Instant to, Instant observedAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        LocalDateTime localFrom = local(from);
        LocalDateTime localTo = local(to);
        LocalDateTime localObservedAt = local(observedAt);
        List<ReconciliationItem> items =
                List.of(
                        reconciliation(
                                mapper.salesOrderReconciliation(
                                        tenantId, localFrom, localTo, null, null, null, null)),
                        reconciliation(
                                mapper.cityAttributionReconciliation(
                                        tenantId, localFrom, localTo, null, null, null, null)),
                        reconciliation(
                                mapper.paymentReconciliation(
                                        tenantId, localFrom, localTo, null, null, null, null)),
                        reconciliation(mapper.customerReconciliation(tenantId, null, null, null)),
                        reconciliation(
                                mapper.customerContactReconciliation(tenantId, null, null, null)),
                        reconciliation(mapper.productReconciliation(tenantId, null)),
                        reconciliation(mapper.saleableProductReconciliation(tenantId, null)),
                        reconciliation(
                                mapper.orderLineReconciliation(
                                        tenantId, localFrom, localTo, null, null, null, null,
                                        null)),
                        reconciliation(
                                mapper.estimatedGrossProfitReconciliation(
                                        tenantId, localFrom, localTo, null, null, null, null,
                                        null)),
                        reconciliation(
                                mapper.paymentRiskReconciliation(
                                        tenantId, localFrom, localTo, null, null, null, null)),
                        reconciliation(mapper.inventoryReconciliation(tenantId, null, null)),
                        reconciliation(
                                mapper.inventoryOperationReconciliation(
                                        tenantId, localFrom, localTo, null)),
                        reconciliation(
                                mapper.cityCostReconciliation(tenantId, localFrom, localTo, null)));
        int affected = 0;
        for (ReconciliationItem item : items) {
            affected +=
                    mapper.upsertReconciliationCurrent(
                            tenantId,
                            item.subjectCode(),
                            item.subjectName(),
                            "TENANT_CURRENT_MONTH",
                            "本月全量",
                            localFrom,
                            localTo,
                            item.sourceRowCount(),
                            item.businessRowCount(),
                            item.biRowCount(),
                            item.sourceAmount(),
                            item.businessAmount(),
                            item.biAmount(),
                            localObservedAt);
        }
        return new SourceRefreshResult(
                "BI_RECONCILIATION_CURRENT",
                "对账快照",
                (long) items.size(),
                (long) affected,
                0L,
                observedAt);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CityCostImportResult importCityCostRecords(
            String tenantId, List<CityCostImportRow> rows, Instant importedAt) {
        queryCache.changed(tenantId);
        requireCityCostScope(tenantId, rows);
        int upserted = 0;
        LocalDateTime localImportedAt = local(importedAt);
        for (CityCostImportRow row : rows) {
            int affected =
                    getBaseMapper()
                            .upsertCityCostRecord(
                                    tenantId,
                                    row.sourceSystemCode(),
                                    row.sourceRecordId(),
                                    row.regionCode(),
                                    row.regionName(),
                                    row.costTypeCode(),
                                    row.costTypeName(),
                                    local(row.costDate()),
                                    row.costAmount(),
                                    row.budgetAmount(),
                                    row.remark(),
                                    localImportedAt);
            if (affected > 0) upserted++;
        }
        return new CityCostImportResult(rows.size(), upserted, importedAt);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public FeishuArchiveRow registerFeishuArchive(
            String tenantId, FeishuArchiveWrite command, Instant registeredAt) {
        queryCache.changed(tenantId);
        SupplyDashboardQueryMapper mapper = getBaseMapper();
        mapper.upsertFeishuArchive(
                tenantId,
                command.archiveCode(),
                command.tableId(),
                command.viewId(),
                command.tableName(),
                command.fileName(),
                command.fileFormat(),
                command.exportedBy(),
                local(command.exportedTime()),
                local(command.frozenTime()),
                command.recordCount(),
                command.checksumSha256(),
                command.storageUri(),
                command.fieldMappingUri(),
                command.reconciliationReportUri(),
                command.remark(),
                local(registeredAt));
        return feishuArchive(mapper.feishuArchiveByCode(tenantId, command.archiveCode()));
    }

    @Override
    public List<FeishuArchiveRow> feishuArchives(String tenantId) {
        return getBaseMapper().feishuArchives(tenantId).stream()
                .map(MybatisPlusSupplyDashboardRepository::feishuArchive)
                .toList();
    }

    private static SalesSummary sales(Map<String, Object> row) {
        return new SalesSummary(
                number(row, "orderCount"),
                number(row, "orderingCustomerCount"),
                number(row, "repeatCustomerCount"),
                decimal(row, "totalQuantity"),
                decimal(row, "salesAmount"),
                decimal(row, "paidAmount"),
                decimal(row, "unpaidAmount"),
                number(row, "unpaidOrderCount"),
                instant(row, "latestUpdatedTime"));
    }

    private static CustomerSummary customers(Map<String, Object> row) {
        return new CustomerSummary(
                number(row, "activeCustomerCount"),
                number(row, "contactedCustomerCount"),
                instant(row, "latestUpdatedTime"));
    }

    private static CollectionSummary collections(Map<String, Object> row) {
        return new CollectionSummary(
                number(row, "paymentCount"),
                decimal(row, "receiptAmount"),
                instant(row, "latestUpdatedTime"));
    }

    private static ProfitSummary profit(Map<String, Object> row) {
        return new ProfitSummary(
                decimal(row, "salesAmount"),
                decimal(row, "discountAmount"),
                decimal(row, "refundAmount"),
                decimal(row, "salesNetAmount"),
                decimal(row, "estimatedCostAmount"),
                decimal(row, "estimatedGrossProfit"),
                decimal(row, "estimatedGrossProfitRate"),
                decimal(row, "costCoverageRate"),
                instant(row, "latestUpdatedTime"));
    }

    private static PaymentRiskSummary paymentRisk(Map<String, Object> row) {
        return new PaymentRiskSummary(
                decimal(row, "riskAmount"),
                number(row, "riskCustomerCount"),
                number(row, "highRiskCustomerCount"),
                decimal(row, "averageOverdueDays"),
                decimal(row, "riskAmountRate"),
                instant(row, "latestUpdatedTime"));
    }

    private static CityCostSummary cityCostSummary(Map<String, Object> row) {
        return new CityCostSummary(
                number(row, "recordCount"),
                decimal(row, "costAmount"),
                decimal(row, "budgetAmount"),
                instant(row, "latestUpdatedTime"));
    }

    private static TrendPoint trend(Map<String, Object> row) {
        return new TrendPoint(
                text(row, "metricCode"),
                text(row, "period"),
                decimal(row, "value"),
                decimal(row, "secondaryValue"));
    }

    private static RankingItem ranking(Map<String, Object> row) {
        return new RankingItem(
                text(row, "rankType"),
                text(row, "dimensionCode"),
                text(row, "dimensionName"),
                text(row, "regionCode"),
                text(row, "regionName"),
                decimal(row, "salesAmount"),
                decimal(row, "paidAmount"),
                decimal(row, "unpaidAmount"),
                number(row, "orderCount"),
                number(row, "customerCount"),
                decimal(row, "rate"));
    }

    /** 人员当前归属只作展示；历史城市和业绩仍按订单事实的相同筛选范围读取。 */
    private List<RankingItem> salesRankingWithCities(
            String tenantId, LocalDateTime from, LocalDateTime to, SupplyDashboardFilter filter) {
        var mapper = getBaseMapper();
        var ranks =
                mapper
                        .salesRanking(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .map(MybatisPlusSupplyDashboardRepository::ranking)
                        .toList();
        if (ranks.isEmpty()) return ranks;
        var cities =
                mapper
                        .salesRankingCityAttributions(
                                tenantId,
                                from,
                                to,
                                filter.regionCode(),
                                filter.ownerStaffCode(),
                                filter.customerTypeCode(),
                                filter.sourceSystemCode())
                        .stream()
                        .collect(Collectors.groupingBy(row -> text(row, "dimensionCode")));
        return ranks.stream()
                .map(
                        rank -> {
                            var attribution = cities.getOrDefault(rank.dimensionCode(), List.of());
                            var currentCity =
                                    attribution.stream()
                                            .map(row -> text(row, "currentRegionName"))
                                            .filter(Objects::nonNull)
                                            .findFirst()
                                            .orElse(null);
                            var orderCities =
                                    attribution.stream()
                                            .map(row -> text(row, "orderRegionName"))
                                            .filter(Objects::nonNull)
                                            .distinct()
                                            .sorted()
                                            .toList();
                            return new RankingItem(
                                    rank.rankType(),
                                    rank.dimensionCode(),
                                    rank.dimensionName(),
                                    rank.regionCode(),
                                    rank.regionName(),
                                    rank.salesAmount(),
                                    rank.paidAmount(),
                                    rank.unpaidAmount(),
                                    rank.orderCount(),
                                    rank.customerCount(),
                                    rank.rate(),
                                    currentCity,
                                    orderCities);
                        })
                .toList();
    }

    private static SalesMonthlyPerformanceItem salesMonthlyPerformance(Map<String, Object> row) {
        return new SalesMonthlyPerformanceItem(
                text(row, "period"),
                text(row, "ownerStaffCode"),
                text(row, "ownerStaffName"),
                text(row, "regionCode"),
                text(row, "regionName"),
                decimal(row, "salesAmount"),
                decimal(row, "paidAmount"),
                decimal(row, "unpaidAmount"),
                number(row, "orderCount"),
                number(row, "customerCount"),
                decimal(row, "rate"));
    }

    private static ProductSalesItem productSales(Map<String, Object> row) {
        return new ProductSalesItem(
                text(row, "rankType"),
                text(row, "dimensionCode"),
                text(row, "dimensionName"),
                text(row, "categoryCode"),
                text(row, "categoryName"),
                decimal(row, "salesQuantity"),
                decimal(row, "salesAmount"),
                decimal(row, "discountAmount"),
                decimal(row, "refundAmount"),
                decimal(row, "salesNetAmount"),
                decimal(row, "estimatedCostAmount"),
                decimal(row, "estimatedGrossProfit"),
                decimal(row, "estimatedGrossProfitRate"),
                decimal(row, "costCoverageRate"),
                number(row, "orderCount"),
                number(row, "customerCount"));
    }

    private static PaymentAgingBucket paymentAgingBucket(Map<String, Object> row) {
        return new PaymentAgingBucket(
                text(row, "bucketCode"),
                text(row, "bucketName"),
                number(row, "orderCount"),
                number(row, "customerCount"),
                decimal(row, "unpaidAmount"));
    }

    private static CityCostItem cityCost(Map<String, Object> row) {
        String regionCode = text(row, "regionCode");
        BigDecimal costAmount = decimal(row, "costAmount");
        return new CityCostItem(
                regionCode,
                text(row, "regionName"),
                costAmount,
                decimal(row, "budgetAmount"),
                decimal(row, "varianceAmount"),
                decimal(row, "salesAmount"),
                decimal(row, "costRate"),
                number(row, "recordCount"),
                instant(row, "latestCostTime"));
    }


    private static CustomerSegmentItem customerSegment(Map<String, Object> row) {
        return new CustomerSegmentItem(
                text(row, "segmentCode"),
                text(row, "segmentName"),
                number(row, "customerCount"),
                decimal(row, "salesAmount"),
                decimal(row, "paidAmount"),
                decimal(row, "unpaidAmount"),
                decimal(row, "averageActivityScore"),
                number(row, "churnRiskCustomerCount"));
    }

    private static CustomerActivityItem customerActivity(Map<String, Object> row) {
        return new CustomerActivityItem(
                text(row, "customerCode"),
                text(row, "customerName"),
                text(row, "regionCode"),
                text(row, "regionName"),
                text(row, "ownerStaffCode"),
                text(row, "ownerStaffName"),
                text(row, "customerTypeCode"),
                text(row, "customerTypeName"),
                text(row, "segmentCode"),
                text(row, "segmentName"),
                decimal(row, "salesAmount"),
                decimal(row, "paidAmount"),
                decimal(row, "unpaidAmount"),
                number(row, "orderCount"),
                number(row, "paymentCount"),
                instant(row, "lastOrderTime"),
                instant(row, "lastPaymentTime"),
                number(row, "inactiveDays"),
                decimal(row, "activityScore"),
                text(row, "churnRiskLevel"));
    }

    private static InventoryItemSummary inventoryItemSummary(Map<String, Object> row) {
        return new InventoryItemSummary(
                text(row, "categoryCode"),
                text(row, "categoryName"),
                text(row, "unitCode"),
                decimal(row, "procurementQuantity"),
                decimal(row, "shippedQuantity"),
                decimal(row, "remainingQuantity"),
                decimal(row, "inactiveRemainingQuantity"));
    }

    private static InventoryReplenishmentItem inventoryReplenishment(Map<String, Object> row) {
        return new InventoryReplenishmentItem(
                text(row, "categoryCode"),
                text(row, "categoryName"),
                text(row, "productCode"),
                text(row, "productName"),
                text(row, "unitCode"),
                decimal(row, "salesQuantity"),
                decimal(row, "dailySalesQuantity"),
                decimal(row, "availableQuantity"),
                decimal(row, "inTransitQuantity"),
                decimal(row, "coverageDays"),
                decimal(row, "suggestedProcurementQuantity"),
                text(row, "riskLevel"),
                text(row, "inventoryStatus"));
    }

    private static RiskItem risk(Map<String, Object> row) {
        return new RiskItem(
                text(row, "riskType"),
                text(row, "riskLevel"),
                text(row, "dimensionCode"),
                text(row, "dimensionName"),
                text(row, "description"),
                decimal(row, "primaryValue"),
                decimal(row, "secondaryValue"),
                instant(row, "observedAt"));
    }

    private static DataFreshness freshness(Map<String, Object> row) {
        Instant latest = instant(row, "latestUpdatedTime");
        String status = latest == null ? "EMPTY" : "READY";
        String sourceName = text(row, "sourceName");
        String description = latest == null ? sourceName + "暂无数据" : sourceName + "已接入";
        return new DataFreshness(text(row, "sourceCode"), sourceName, latest, status, description);
    }

    private static RefreshRun run(Map<String, Object> row) {
        return new RefreshRun(
                number(row, "id"),
                text(row, "jobCode"),
                text(row, "tenantId"),
                text(row, "statusCode"),
                instant(row, "startedTime"),
                instant(row, "completedTime"),
                instant(row, "watermarkTime"),
                number(row, "pulledCount"),
                number(row, "upsertedCount"),
                number(row, "skippedCount"),
                text(row, "failureReason"));
    }

    private static RefreshRun runOrNull(Map<String, Object> row) {
        if (row == null || row.isEmpty()) return null;
        return run(row);
    }

    private static TrustSource trustSource(Map<String, Object> row) {
        return new TrustSource(
                text(row, "sourceCode"),
                text(row, "sourceName"),
                instant(row, "checkpointWatermarkTime"),
                instant(row, "lastSuccessTime"),
                text(row, "checkpointStatus"),
                number(row, "lastRunId"),
                text(row, "lastRunStatus"),
                instant(row, "lastRunStartedTime"),
                instant(row, "lastRunCompletedTime"),
                number(row, "pulledCount"),
                number(row, "upsertedCount"),
                number(row, "skippedCount"),
                text(row, "failureReason"));
    }

    private static ReconciliationItem reconciliation(Map<String, Object> row) {
        return new ReconciliationItem(
                text(row, "subjectCode"),
                text(row, "subjectName"),
                number(row, "sourceRowCount"),
                number(row, "businessRowCount"),
                number(row, "biRowCount"),
                decimal(row, "sourceAmount"),
                decimal(row, "businessAmount"),
                decimal(row, "biAmount"));
    }

    private static FilterOption option(Map<String, Object> row) {
        return new FilterOption(
                text(row, "optionType"),
                text(row, "optionValue"),
                text(row, "optionLabel"),
                number(row, "usageCount"),
                text(row, "parentOptionValue"),
                nullableNumber(row, "categoryLevel"),
                nullableNumber(row, "ordinal"));
    }

    private static FeishuArchiveRow feishuArchive(Map<String, Object> row) {
        return new FeishuArchiveRow(
                number(row, "id"),
                text(row, "archiveCode"),
                text(row, "tableId"),
                text(row, "viewId"),
                text(row, "tableName"),
                text(row, "fileName"),
                text(row, "fileFormat"),
                text(row, "exportedBy"),
                instant(row, "exportedTime"),
                instant(row, "frozenTime"),
                number(row, "recordCount"),
                text(row, "checksumSha256"),
                text(row, "storageUri"),
                text(row, "fieldMappingUri"),
                text(row, "reconciliationReportUri"),
                text(row, "archiveStatusCode"),
                text(row, "remark"),
                instant(row, "createdTime"),
                instant(row, "updatedTime"));
    }

    private static SourceRefreshResult sourceResult(
            String sourceCode, String sourceName, Map<String, Object> summary, long affected) {
        return new SourceRefreshResult(
                sourceCode,
                sourceName,
                number(summary, "rowCount"),
                affected,
                0L,
                instant(summary, "watermarkTime"));
    }

    private static boolean targetBehind(long sourceRows, long targetRows) {
        return sourceRows > 0 && targetRows < sourceRows;
    }

    private static boolean targetBehind(Map<String, Object> source, Map<String, Object> target) {
        long sourceRows = number(source, "rowCount");
        if (sourceRows <= 0) return false;
        if (number(target, "rowCount") < sourceRows) return true;
        if (amountDiffers(source, target, "amount")) return true;
        if (amountDiffers(source, target, "rowSignature")) return true;
        // 业绩城市按任职和部门快照单独校准，不能用来源客户地区判断是否漏单。
        return number(target, "ownerCount") < number(source, "ownerCount");
    }

    private static boolean amountDiffers(
            Map<String, Object> source, Map<String, Object> target, String key) {
        BigDecimal sourceAmount = decimal(source, key);
        if (sourceAmount.abs().compareTo(BACKFILL_AMOUNT_TOLERANCE) <= 0) return false;
        BigDecimal targetAmount = decimal(target, key);
        return sourceAmount.subtract(targetAmount).abs().compareTo(BACKFILL_AMOUNT_TOLERANCE) > 0;
    }

    private static LocalDateTime local(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static LocalDateTime localOrNull(Instant instant) {
        return instant == null ? null : local(instant);
    }

    private static String text(Map<String, Object> row, String key) {
        Object value = value(row, key);
        return value == null ? null : value.toString();
    }

    private static Long number(Map<String, Object> row, String key) {
        Object value = value(row, key);
        if (value instanceof Number number) return number.longValue();
        if (value == null || value.toString().isBlank()) return 0L;
        return Long.parseLong(value.toString());
    }

    private static Long nullableNumber(Map<String, Object> row, String key) {
        Object value = value(row, key);
        if (value instanceof Number number) return number.longValue();
        if (value == null || value.toString().isBlank()) return null;
        return Long.parseLong(value.toString());
    }

    private static BigDecimal decimal(Map<String, Object> row, String key) {
        Object value = value(row, key);
        if (value instanceof BigDecimal decimal) return decimal;
        if (value instanceof Number number) return BigDecimal.valueOf(number.doubleValue());
        if (value == null || value.toString().isBlank()) return BigDecimal.ZERO;
        return new BigDecimal(value.toString());
    }

    private static Instant instant(Map<String, Object> row, String key) {
        Object value = value(row, key);
        if (value instanceof Instant instant) return instant;
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof LocalDateTime dateTime) return dateTime.toInstant(ZoneOffset.UTC);
        if (value == null || value.toString().isBlank()) return null;
        return Instant.parse(value.toString());
    }

    private static Instant minInstant(List<Map<String, Object>> rows, String key) {
        return rows.stream()
                .map(row -> instant(row, key))
                .filter(value -> value != null)
                .min(Instant::compareTo)
                .orElse(null);
    }

    private static Instant maxInstant(List<Map<String, Object>> rows, String key) {
        return rows.stream()
                .map(row -> instant(row, key))
                .filter(value -> value != null)
                .max(Instant::compareTo)
                .orElse(null);
    }

    private static Object value(Map<String, Object> row, String key) {
        if (row == null || row.isEmpty()) return null;
        if (row.containsKey(key)) return row.get(key);
        String lower = key.toLowerCase();
        if (row.containsKey(lower)) return row.get(lower);
        String snake = snake(key);
        if (row.containsKey(snake)) return row.get(snake);
        return null;
    }

    private static String snake(String key) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char current = key.charAt(i);
            if (Character.isUpperCase(current)) {
                result.append('_').append(Character.toLowerCase(current));
            } else {
                result.append(current);
            }
        }
        return result.toString();
    }
}
