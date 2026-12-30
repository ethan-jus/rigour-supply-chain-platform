package com.rigour.analytics.application.service;

import com.rigour.analytics.api.v1.AnalyticsSupplyDashboardApi.OverviewProjection;
import com.rigour.analytics.api.v1.AnalyticsSupplyDashboardApi.OverviewRankingKind;
import com.rigour.analytics.api.v1.model.SupplyDashboardReceiptDetailsView;
import com.rigour.analytics.api.v1.model.SupplyDashboardCityCostItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardCityCustomerItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardCityProductItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardCustomerActivityItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardCustomerSegmentItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardDataFreshnessView;
import com.rigour.analytics.api.v1.model.SupplyDashboardInventoryItemSummaryView;
import com.rigour.analytics.api.v1.model.SupplyDashboardInventoryReplenishmentItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardMetricCardView;
import com.rigour.analytics.api.v1.model.SupplyDashboardMetricDefinitionView;
import com.rigour.analytics.api.v1.model.SupplyDashboardOperatingAnalysisView;
import com.rigour.analytics.api.v1.model.SupplyDashboardOverviewView;
import com.rigour.analytics.api.v1.model.SupplyDashboardPaymentAgingBucketView;
import com.rigour.analytics.api.v1.model.SupplyDashboardProductSalesItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardRankingItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardRiskItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardRolePerspectiveView;
import com.rigour.analytics.api.v1.model.SupplyDashboardSalesMonthlyPerformanceView;
import com.rigour.analytics.api.v1.model.SupplyDashboardSalesReceiptItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardTargetCompletionItemView;
import com.rigour.analytics.api.v1.model.SupplyDashboardTrendPointView;
import com.rigour.analytics.application.model.BiBusinessTime;
import com.rigour.analytics.application.model.SupplyDashboardFilter;
import com.rigour.analytics.application.port.out.SupplyDashboardStore;
import com.rigour.analytics.application.port.out.SupplyDashboardStore.SupplyDashboardData;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 供应链 BI 看板查询用例。 */
@Service
public final class SupplyDashboardQueryService {
    static final String READ_PERMISSION = "analytics:dashboard:read";
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");

    private final SupplyDashboardStore store;
    private final Clock clock;
    private final BiDataScopeService scopes;

    private ReceivablesService funds;
    @org.springframework.beans.factory.annotation.Autowired
    void setReceivables(ReceivablesService funds) { this.funds=funds; }

    public SupplyDashboardQueryService(
            SupplyDashboardStore store, Clock analyticsClock, BiDataScopeService scopes) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(analyticsClock, "analyticsClock");
        this.scopes = Objects.requireNonNull(scopes, "scopes");
    }

    public SupplyDashboardReceiptDetailsView receiptDetails(
            String kind, Instant from, Instant to, String regionCode, String ownerStaffCode,
            String customerTypeCode, String sourceSystemCode, Long productCategoryId, int begin, int step) {
        String tenant = actor().tenantId().toString();
        var scope = scopes.resolve(regionCode, ownerStaffCode);
        if (!List.of("receipts", "unpaid").contains(kind)) throw badRequest("明细类型无效");
        if (from == null || to == null) throw badRequest("明细必须指定看板日期范围");
        if (begin < 0 || step < 1 || step > 100) throw badRequest("分页范围无效");
        if (productCategoryId != null) throw badRequest("回款分析明细不支持商品分类过滤");
        var selection = filter(tenant, Instant.now(clock), from, to, scope.regionCode(),
                scope.ownerStaffCode(), customerTypeCode, null, sourceSystemCode);
        return store.receiptDetails(tenant, selection, kind, begin, step);
    }

    public SupplyDashboardOverviewView overview(
            Instant from,
            Instant to,
            String regionCode,
            String ownerStaffCode,
            String customerTypeCode,
            Long productCategoryId,
            String sourceSystemCode) {
        return overview(from, to, regionCode, ownerStaffCode, customerTypeCode, productCategoryId,
                sourceSystemCode, OverviewProjection.FULL);
    }

    public SupplyDashboardOverviewView overview(
            Instant from, Instant to, String regionCode, String ownerStaffCode, String customerTypeCode,
            Long productCategoryId, String sourceSystemCode, OverviewProjection projection) {
        CallerIdentity actor = actor();
        var scope = scopes.resolve(regionCode, ownerStaffCode);
        String tenantId = actor.tenantId().toString();
        Instant now = Instant.now(clock);
        SupplyDashboardFilter filter =
                filter(
                        tenantId,
                        now,
                        from,
                        to == null && !scope.fullTenant() ? now : to,
                        scope.regionCode(),
                        scope.ownerStaffCode(),
                        customerTypeCode,
                        productCategoryId,
                        sourceSystemCode);
        if (projection == OverviewProjection.SALES || projection == OverviewProjection.SALES_COMPARISON
                || projection == OverviewProjection.CITY || projection == OverviewProjection.CITY_COMPARISON)
            return boardOverview(filter, now, scope, projection);
        if (projection != OverviewProjection.FULL)
            return operatingOverview(tenantId, filter, now, scope.fullTenant(),
                    projection == OverviewProjection.OPERATING_COMPARISON);
        SupplyDashboardData data = store.overview(tenantId, filter);
        var cash=funds==null?null:funds.overview(filter,scope);
        var cards=cash==null?metrics(data):metrics(data).stream().map(m -> switch(m.metricCode()) {
            case "receipt_amount" -> metric(m.metricCode(),"期间实际到账",cash.received(),"CNY","按资金凭据归集，受限范围仅显示已归单的分配份额");
            case "unpaid_amount" -> metric(m.metricCode(),"期末应收未收",cash.outstanding(),"CNY","所选截止日的剩余应收，含以前期间未结清订单");
            case "payment_risk_amount" -> metric(m.metricCode(),"已逾期未收",cash.overdue(),"CNY","按合同到期日和剩余应收统计");
            default -> m;
        }).toList();
        var cashTrend=cash==null?data.collectionTrend().stream().map(SupplyDashboardQueryService::trend).toList():cash.days();
        if (!scope.fullTenant())
            return restrictedOverview(
                    filter,
                    now,
                    data,
                    !scopes.effective().unavailableSubjects().contains("INVENTORY"), cards,cashTrend);
        Instant cutoff = cutoff(data);
        return new SupplyDashboardOverviewView(
                filter.from(),
                filter.to(),
                now,
                cards,
                data.salesTrend().stream().map(SupplyDashboardQueryService::trend).toList(),
                cashTrend,
                data.cityCostTrend().stream().map(SupplyDashboardQueryService::trend).toList(),
                data.citySalesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(),
                data.salesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(),
                data.salesMonthlyPerformance().stream()
                        .map(SupplyDashboardQueryService::salesMonthlyPerformance)
                        .toList(),
                data.cityCollectionRateRanking().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.sourceSystemBreakdown().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.productSalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.skuSalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.categorySalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.brandSalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.paymentRiskCityRanking().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.paymentRiskSalesRanking().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.paymentAgingBuckets().stream()
                        .map(SupplyDashboardQueryService::paymentAgingBucket)
                        .toList(),
                data.cityTargetCompletions().stream()
                        .map(SupplyDashboardQueryService::targetCompletion)
                        .toList(),
                data.salesTargetCompletions().stream()
                        .map(SupplyDashboardQueryService::targetCompletion)
                        .toList(),
                data.customerSegments().stream()
                        .map(SupplyDashboardQueryService::customerSegment)
                        .toList(),
                data.customerActivityRanking().stream()
                        .map(SupplyDashboardQueryService::customerActivity)
                        .toList(),
                data.customerChurnRiskRanking().stream()
                        .map(SupplyDashboardQueryService::customerActivity)
                        .toList(),
                data.inventoryItemSummary().stream()
                        .map(SupplyDashboardQueryService::inventoryItemSummary)
                        .toList(),
                data.inventoryReplenishment().stream()
                        .map(SupplyDashboardQueryService::inventoryReplenishment)
                        .toList(),
                data.cityCostRanking().stream().map(SupplyDashboardQueryService::cityCost).toList(),
                data.risks().stream().map(SupplyDashboardQueryService::risk).toList(),
                data.freshness().stream().map(SupplyDashboardQueryService::freshness).toList(),
                rolePerspectives(),
                definitions(now, cutoff),
                null);
    }

    public List<SupplyDashboardProductSalesItemView> operatingOverviewRanking(
            OverviewRankingKind kind, Instant from, Instant to, String regionCode, String ownerStaffCode,
            String customerTypeCode, Long productCategoryId, String sourceSystemCode) {
        String tenantId = actor().tenantId().toString();
        var scope = scopes.resolve(regionCode, ownerStaffCode);
        var selection = filter(tenantId, Instant.now(clock), from, to, scope.regionCode(),
                scope.ownerStaffCode(), customerTypeCode, productCategoryId, sourceSystemCode);
        return store.operatingOverviewRanking(tenantId, selection, kind).stream()
                .map(SupplyDashboardQueryService::productSales)
                .toList();
    }

    private List<SupplyDashboardMetricCardView> operatingCards(String tenantId, SupplyDashboardFilter filter,
            List<SupplyDashboardStore.CityReceiptDay> days, boolean enabled, boolean comparison,
            List<SupplyDashboardMetricCardView> base) {
        var cards = new java.util.ArrayList<>(base);
        BigDecimal received = BigDecimal.ZERO, confirmed = BigDecimal.ZERO;
        for (var day : days) {
            received = received.add(money(day.receiptAmount()));
            confirmed = confirmed.add(money(day.confirmedAmount()));
        }
        cards.add(metric("receipt_amount", "本期到账", enabled ? received : null, "CNY", "按实际到账日汇总有效订单，含待确认"));
        cards.add(metric("receipt_confirmed_amount", "已确认到账", enabled ? confirmed : null, "CNY", "本期到账中已确认的部分"));
        cards.add(metric("receipt_pending_amount", "待确认到账", enabled ? received.subtract(confirmed) : null, "CNY", "本期到账中待确认的部分"));
        if (enabled && !comparison) {
            cards.add(metric("settled_performance_amount", "绩效回款", store.settledPerformance(tenantId, filter),
                    "CNY", "按结清日期汇总授权范围内各回款人的贡献"));
        }
        return List.copyOf(cards);
    }

    private SupplyDashboardOverviewView boardOverview(SupplyDashboardFilter filter, Instant now,
            BiDataScopeService.ScopedSelection scope, OverviewProjection projection) {
        boolean city = projection == OverviewProjection.CITY || projection == OverviewProjection.CITY_COMPARISON;
        boolean comparison = projection == OverviewProjection.CITY_COMPARISON || projection == OverviewProjection.SALES_COMPARISON;
        var data = store.boardOverview(scope.tenantId(), filter, city, comparison);
        var sales = data.sales();
        var cash = city && funds != null ? funds.overview(filter, scope) : null;
        boolean cityReceipts = city && filter.productCategoryId() == null
                && (scope.fullTenant() || filter.ownerStaffCode() == null);
        var receiptDays = cityReceipts ? store.operatingReceiptDays(scope.tenantId(), filter)
                : List.<SupplyDashboardStore.CityReceiptDay>of();
        var cards = operatingCards(scope.tenantId(), filter, receiptDays, cityReceipts, comparison, List.of(
                metric("sales_amount", "本期交易额", money(sales.salesAmount()), "CNY", "按本期有效订单汇总"),
                metric("paid_amount", "本期订单累计回款", money(sales.paidAmount()), "CNY", "包含后续月份到账"),
                metric("unpaid_amount", "待回款", cash == null ? money(sales.unpaidAmount()) : cash.outstanding(),
                        "CNY", "按所选期末有效应收余额汇总"),
                metric("order_count", "订单数", decimal(sales.orderCount()), "COUNT", "本期有效订单数量"),
                metric("cooperated_customer_count", "成交客户", decimal(sales.orderingCustomerCount()), "COUNT", "本期下单去重客户")));
        var freshness = city && !scope.fullTenant() ? List.<SupplyDashboardDataFreshnessView>of()
                : data.freshness().stream().map(SupplyDashboardQueryService::freshness).toList();
        var cutoff = scope.fullTenant()
                ? data.freshness().stream().map(SupplyDashboardStore.DataFreshness::latestUpdatedTime)
                        .filter(Objects::nonNull).max(Instant::compareTo).orElse(null)
                : sales.latestUpdatedTime();
        var details = city || comparison ? null : new SupplyDashboardOverviewView.OperatingDetails(
                List.of(), customerRetention(data.customerRetention()), List.of());
        return new SupplyDashboardOverviewView(
                filter.from(), filter.to(), now, cards,
                data.salesTrend().stream().map(SupplyDashboardQueryService::trend).toList(),
                receiptTrend(receiptDays), List.of(),
                data.citySalesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(),
                data.salesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                data.cityTargets().stream().map(SupplyDashboardQueryService::targetCompletion).toList(),
                data.salesTargets().stream().map(SupplyDashboardQueryService::targetCompletion).toList(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), freshness,
                List.of(), definitions(now, cutoff), details);
    }

    private static List<SupplyDashboardTrendPointView> receiptTrend(List<SupplyDashboardStore.CityReceiptDay> rows) {
        var daily = new TreeMap<String, BigDecimal>();
        rows.forEach(row -> daily.merge(row.day(), row.receiptAmount(), BigDecimal::add));
        return daily.entrySet().stream()
                .map(day -> new SupplyDashboardTrendPointView("receipt_amount", day.getKey(), day.getValue(), null))
                .toList();
    }

    private SupplyDashboardOverviewView operatingOverview(
            String tenantId, SupplyDashboardFilter filter, Instant now, boolean fullTenant, boolean comparison) {
        boolean includeReceipts = filter.productCategoryId() == null
                && (fullTenant || filter.ownerStaffCode() == null);
        var data = store.operatingOverview(tenantId, filter, comparison, includeReceipts);
        var sales = data.sales();
        var cities = new LinkedHashMap<String, SupplyDashboardOverviewView.CityReceipt>();
        for (var row : data.receiptDays()) {
            var amount = row.receiptAmount();
            cities.merge(row.regionCode(),
                    new SupplyDashboardOverviewView.CityReceipt(row.regionCode(), row.regionName(), amount),
                    (city, next) -> new SupplyDashboardOverviewView.CityReceipt(
                            city.regionCode(), city.regionName(), city.receiptAmount().add(next.receiptAmount())));
        }
        var cards = operatingCards(tenantId, filter, data.receiptDays(), includeReceipts, comparison, List.of(
                metric("sales_amount", "本期交易额", money(sales.salesAmount()), "CNY", "按本期有效订单汇总"),
                metric("paid_amount", "本期订单累计回款", money(sales.paidAmount()), "CNY", "包含后续月份到账"),
                metric("unpaid_amount", "本期订单未回款", money(sales.unpaidAmount()), "CNY", "按本期订单的当前应收余额汇总"),
                metric("order_count", "订单数", decimal(sales.orderCount()), "COUNT", "本期有效订单数量"),
                metric("cooperated_customer_count", "成交客户", decimal(sales.orderingCustomerCount()), "COUNT", "本期下单去重客户")));
        var cashTrend = receiptTrend(data.receiptDays());
        var details = new SupplyDashboardOverviewView.OperatingDetails(
                List.copyOf(cities.values()),
                customerRetention(data.customerRetention()),
                data.cityMonthlyGoals().stream().map(SupplyDashboardQueryService::cityMonthlyGoal).toList());
        return new SupplyDashboardOverviewView(
                filter.from(), filter.to(), now, cards,
                data.salesTrend().stream().map(SupplyDashboardQueryService::trend).toList(),
                cashTrend, List.of(),
                data.citySalesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(),
                List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                data.cityTargetCompletions().stream().map(SupplyDashboardQueryService::targetCompletion).toList(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                data.freshness().stream().map(SupplyDashboardQueryService::freshness).toList(),
                List.of(), List.of(), details);
    }

    public SupplyDashboardOperatingAnalysisView operatingAnalysis(
            Instant from,
            Instant to,
            String regionCode,
            String ownerStaffCode,
            String customerTypeCode,
            Long productCategoryId,
            String sourceSystemCode) {
        return operatingAnalysis(from, to, regionCode, ownerStaffCode, customerTypeCode, productCategoryId, sourceSystemCode, false);
    }

    public SupplyDashboardOperatingAnalysisView operatingAnalysis(
            Instant from, Instant to, String regionCode, String ownerStaffCode, String customerTypeCode,
            Long productCategoryId, String sourceSystemCode, boolean cityBoard) {
        String tenantId = actor().tenantId().toString();
        var scope = scopes.resolve(regionCode, ownerStaffCode);
        if (productCategoryId != null) {
            throw badRequest("operating-analysis不支持productCategoryId全局筛选");
        }
        Instant now = Instant.now(clock);
        SupplyDashboardFilter requested =
                filter(
                        tenantId,
                        now,
                        from,
                        to == null && !scope.fullTenant() ? now : to,
                        scope.regionCode(),
                        scope.ownerStaffCode(),
                        customerTypeCode,
                        null,
                        sourceSystemCode);
        // DATETIME(6) 上的闭区间：下界向上、上界向下取微秒，前期恰好紧邻且不重叠。
        Instant currentFrom = requested.from().truncatedTo(ChronoUnit.MICROS);
        if (currentFrom.isBefore(requested.from()))
            currentFrom = currentFrom.plus(1, ChronoUnit.MICROS);
        Instant currentTo = requested.to().truncatedTo(ChronoUnit.MICROS);
        if (currentFrom.isAfter(currentTo)) throw badRequest("时间窗口内没有有效微秒");
        SupplyDashboardFilter current = withWindow(requested, currentFrom, currentTo);
        Instant previousTo;
        Instant previousFrom;
        try {
            previousTo = currentFrom.minus(1, ChronoUnit.MICROS);
            previousFrom = previousTo.minus(Duration.between(currentFrom, currentTo));
        } catch (DateTimeException | ArithmeticException exception) {
            throw badRequest("前期时间窗口超出支持范围");
        }
        var previous = withWindow(current, previousFrom, previousTo);
        SupplyDashboardStore.OperatingAnalysisData data = cityBoard
                ? store.operatingAnalysis(tenantId, current, previous, true)
                : store.operatingAnalysis(tenantId, current, previous);
        return new SupplyDashboardOperatingAnalysisView(
                currentFrom,
                currentTo,
                now,
                previousFrom,
                previousTo,
                data.previousSalesRanking().stream()
                        .filter(item -> realDimension(item.dimensionCode()))
                        .map(SupplyDashboardQueryService::operatingRanking)
                        .toList(),
                data.cityProducts().stream()
                        .map(
                                item ->
                                        new SupplyDashboardCityProductItemView(
                                                item.regionCode(),
                                                item.regionName(),
                                                item.categoryCode(),
                                                item.categoryName(),
                                                money(item.salesAmount()),
                                                number(item.orderCount()),
                                                number(item.customerCount())))
                        .toList(),
                data.cityCustomers().stream()
                        .map(
                                item ->
                                        new SupplyDashboardCityCustomerItemView(
                                                item.regionCode(), item.regionName(),
                                                number(item.orderingCustomerCount()),
                                                        number(item.repeatCustomerCount())))
                        .toList(),
                data.salesReceipts().stream()
                        .filter(
                                item ->
                                        scope.fullTenant()
                                                || scope.ownerStaffCode() == null
                                                || scope.ownerStaffCode()
                                                        .equals(item.ownerStaffCode()))
                        .map(
                                item ->
                                        new SupplyDashboardSalesReceiptItemView(
                                                item.ownerStaffCode(),
                                                item.ownerStaffName(),
                                                money(item.paidAmount()),
                                                number(item.paymentCount()),
                                                number(item.customerCount())))
                        .toList(),
                data.cityReceipts().stream()
                        .map(item -> new SupplyDashboardOperatingAnalysisView.CityReceipt(
                                item.regionCode(), item.regionName(), money(item.receiptAmount()),
                                number(item.paymentCount()), number(item.customerCount())))
                        .toList(),
                customerRetention(data.customerRetention()),
                data.cityMonthlyGoals().stream().map(SupplyDashboardQueryService::cityMonthlyGoal).toList(),
                data.salesPeople().stream().map(p -> new SupplyDashboardOperatingAnalysisView.SalesPerson(
                        p.ownerStaffCode(), p.ownerStaffName(), p.employmentStatus())).toList());
    }

    private static SupplyDashboardOperatingAnalysisView.CustomerRetention customerRetention(
            SupplyDashboardStore.CustomerRetention row) {
        return row == null ? null : new SupplyDashboardOperatingAnalysisView.CustomerRetention(
                number(row.orderingCustomerCount()), number(row.returningCustomerCount()),
                row.newCustomerCount(), row.annualReturningCustomerCount());
    }

    private static SupplyDashboardOperatingAnalysisView.CityMonthlyGoal cityMonthlyGoal(
            SupplyDashboardStore.CityMonthlyGoal goal) {
        return new SupplyDashboardOperatingAnalysisView.CityMonthlyGoal(
                goal.regionCode(), goal.regionName(), goal.month(), goal.salesTarget(), goal.receiptTarget(),
                goal.contactedStoreTarget(), goal.orderedStoreTarget(), goal.yangzhangguiSalesTarget(), goal.configuredCount());
    }

    /** 旧仓储包含未分区的附属聚合，受限响应使用白名单，避免新增字段意外穿透。 */
    private static SupplyDashboardOverviewView restrictedOverview(
            SupplyDashboardFilter filter,
            Instant now,
            SupplyDashboardData data,
            boolean inventory,List<SupplyDashboardMetricCardView> effectiveCards,List<SupplyDashboardTrendPointView> cashTrend) {
        // 只有城市总范围且没有更细的业务筛选时，城市全量成本/目标与销售分母才同口径。
        boolean wholeCity =
                filter.ownerStaffCode() == null
                        && filter.customerTypeCode() == null
                        && filter.productCategoryId() == null
                        && filter.sourceSystemCode() == null;
        boolean cityReceipts =
                filter.ownerStaffCode() == null && filter.productCategoryId() == null;
        boolean comparableTargets =
                filter.customerTypeCode() == null
                        && filter.productCategoryId() == null
                        && filter.sourceSystemCode() == null;
        boolean customerAnalysis = filter.productCategoryId() == null;
        var permitted =
                java.util.Set.of(
                        "sales_amount",
                        "paid_amount",
                        "unpaid_amount",
                        "refund_amount",
                        "order_count",
                        "contacted_customer_count",
                        "cooperated_customer_count",
                        "repeat_customer_count",
                        "ordering_customer_count",
                        "active_customer_count",
                        "sales_net_amount",
                        "estimated_cost_amount",
                        "estimated_gross_profit",
                        "estimated_gross_profit_rate",
                        "cost_coverage_rate",
                        "payment_risk_amount",
                        "payment_risk_customer_count",
                        "payment_high_risk_customer_count",
                        "payment_avg_overdue_days",
                        "payment_risk_amount_rate",
                        "payment_aging_bucket_count");
        var cards =
                effectiveCards.stream()
                        .filter(
                                item ->
                                        permitted.contains(item.metricCode())
                                                || (inventory
                                                        && "inventory_risk_count"
                                                                .equals(item.metricCode()))
                                                || (wholeCity
                                                        && java.util.Set.of(
                                                                        "city_cost_amount",
                                                                        "city_cost_rate",
                                                                        "target_achievement_rate")
                                                                .contains(item.metricCode()))
                                                || (comparableTargets
                                                        && !data.salesTargetCompletions().isEmpty()
                                                        && "target_achievement_rate"
                                                                .equals(item.metricCode()))
                                                || (customerAnalysis
                                                        && java.util.Set.of(
                                                                        "customer_activity_score",
                                                                        "customer_churn_risk_count")
                                                                .contains(item.metricCode()))
                                                || (cityReceipts
                                                        && "receipt_amount"
                                                                .equals(item.metricCode())))
                        .map(
                                item ->
                                        !wholeCity
                                                        && "target_achievement_rate"
                                                                .equals(item.metricCode())
                                                ? metric(
                                                        "target_achievement_rate",
                                                        "目标达成率",
                                                        averageTargetAchievement(
                                                                data.salesTargetCompletions()),
                                                        "PERCENT",
                                                        "完整归属于当前城市和销售范围的月度目标平均完成率")
                                                : item)
                        .toList();
        return new SupplyDashboardOverviewView(
                filter.from(),
                filter.to(),
                now,
                cards,
                data.salesTrend().stream().map(SupplyDashboardQueryService::trend).toList(),
                cityReceipts
                        ? cashTrend
                        : List.of(),
                wholeCity
                        ? data.cityCostTrend().stream()
                                .map(SupplyDashboardQueryService::trend)
                                .toList()
                        : List.of(),
                data.citySalesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(),
                data.salesRanking().stream().map(SupplyDashboardQueryService::ranking).toList(),
                data.salesMonthlyPerformance().stream()
                        .map(SupplyDashboardQueryService::salesMonthlyPerformance)
                        .toList(),
                data.cityCollectionRateRanking().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.sourceSystemBreakdown().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.productSalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.skuSalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.categorySalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.brandSalesRanking().stream()
                        .map(SupplyDashboardQueryService::productSales)
                        .toList(),
                data.paymentRiskCityRanking().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.paymentRiskSalesRanking().stream()
                        .map(SupplyDashboardQueryService::ranking)
                        .toList(),
                data.paymentAgingBuckets().stream()
                        .map(SupplyDashboardQueryService::paymentAgingBucket)
                        .toList(),
                wholeCity
                        ? data.cityTargetCompletions().stream()
                                .map(SupplyDashboardQueryService::targetCompletion)
                                .toList()
                        : List.of(),
                comparableTargets
                        ? data.salesTargetCompletions().stream()
                                .map(SupplyDashboardQueryService::targetCompletion)
                                .toList()
                        : List.of(),
                customerAnalysis
                        ? data.customerSegments().stream()
                                .map(SupplyDashboardQueryService::customerSegment)
                                .toList()
                        : List.of(),
                customerAnalysis
                        ? data.customerActivityRanking().stream()
                                .map(SupplyDashboardQueryService::customerActivity)
                                .toList()
                        : List.of(),
                customerAnalysis
                        ? data.customerChurnRiskRanking().stream()
                                .map(SupplyDashboardQueryService::customerActivity)
                                .toList()
                        : List.of(),
                inventory
                        ? data.inventoryItemSummary().stream()
                                .map(SupplyDashboardQueryService::inventoryItemSummary)
                                .toList()
                        : List.of(),
                inventory
                        ? data.inventoryReplenishment().stream()
                                .map(SupplyDashboardQueryService::inventoryReplenishment)
                                .toList()
                        : List.of(),
                wholeCity
                        ? data.cityCostRanking().stream()
                                .map(SupplyDashboardQueryService::cityCost)
                                .toList()
                        : List.of(),
                inventory
                        ? data.risks().stream().map(SupplyDashboardQueryService::risk).toList()
                        : List.of(),
                List.of(),
                List.of(),
                definitions(now, data.sales().latestUpdatedTime()),
                null);
    }

    private SupplyDashboardFilter filter(
            String tenantId,
            Instant now,
            Instant from,
            Instant to,
            String regionCode,
            String ownerStaffCode,
            String customerTypeCode,
            Long productCategoryId,
            String sourceSystemCode) {
        Instant normalizedTo = to == null ? defaultDashboardTo(tenantId, now) : to;
        Instant normalizedFrom = from == null ? monthStart(normalizedTo) : from;
        if (normalizedFrom.isAfter(normalizedTo)) throw badRequest("from不能晚于to");
        return new SupplyDashboardFilter(
                normalizedFrom,
                normalizedTo,
                text(regionCode, 64, "regionCode"),
                text(ownerStaffCode, 50, "ownerStaffCode"),
                code(customerTypeCode, "customerTypeCode"),
                positiveId(productCategoryId, "productCategoryId"),
                sourceSystemCode(sourceSystemCode));
    }

    private static SupplyDashboardFilter withWindow(
            SupplyDashboardFilter filter, Instant from, Instant to) {
        return new SupplyDashboardFilter(
                from,
                to,
                filter.regionCode(),
                filter.ownerStaffCode(),
                filter.customerTypeCode(),
                filter.productCategoryId(),
                filter.sourceSystemCode());
    }

    private static boolean realDimension(String code) {
        return code != null
                && !code.isBlank()
                && !"UNKNOWN".equalsIgnoreCase(code.strip())
                && !"MULTI".equalsIgnoreCase(code.strip());
    }

    private static SupplyDashboardRankingItemView operatingRanking(
            SupplyDashboardStore.RankingItem item) {
        SupplyDashboardRankingItemView ranked = ranking(item);
        if (realDimension(ranked.regionCode())) return ranked;
        return new SupplyDashboardRankingItemView(
                ranked.rankType(),
                ranked.dimensionCode(),
                ranked.dimensionName(),
                null,
                null,
                ranked.salesAmount(),
                ranked.paidAmount(),
                ranked.unpaidAmount(),
                ranked.orderCount(),
                ranked.customerCount(),
                ranked.rate());
    }

    private static CallerIdentity actor() {
        CallerIdentity caller = AuthorizationContext.requireCurrent();
        if (caller.tenantId() == null) throw new AuthorizationDeniedException("tenant-caller");
        AuthorizationContext.requirePermission(READ_PERMISSION);
        return caller;
    }

    private static List<SupplyDashboardMetricCardView> metrics(SupplyDashboardData data) {
        BigDecimal cityCostRate = ratio(data.cityCost().costAmount(), data.sales().salesAmount());
        BigDecimal targetAchievementRate = averageTargetAchievement(data.cityTargetCompletions());
        BigDecimal customerActivityScore = averageCustomerActivityScore(data.customerSegments());
        long customerChurnRiskCount =
                data.customerSegments().stream()
                        .map(SupplyDashboardStore.CustomerSegmentItem::churnRiskCustomerCount)
                        .mapToLong(SupplyDashboardQueryService::number)
                        .sum();
        return List.of(
                metric(
                        "sales_amount",
                        "总交易额",
                        money(data.sales().salesAmount()),
                        "CNY",
                        "销售订单应收金额，不含已取消订单"),
                metric(
                        "paid_amount",
                        "总回款额",
                        money(data.sales().paidAmount()),
                        "CNY",
                        "当前筛选范围内销售订单累计已收金额"),
                metric(
                        "unpaid_amount",
                        "待回款",
                        money(data.sales().unpaidAmount()),
                        "CNY",
                        "销售订单未收金额，供销售和运营跟进"),
                metric(
                        "receipt_amount",
                        "期间实际回款",
                        money(data.collections().receiptAmount()),
                        "CNY",
                        "按回款记录 payment_time 统计的期间实际回款金额"),
                metric(
                        "refund_amount",
                        "退款额",
                        money(data.profit().refundAmount()),
                        "CNY",
                        "订单级退款按订单行金额比例分摊后的退款金额"),
                metric(
                        "order_count",
                        "订单数",
                        decimal(data.sales().orderCount()),
                        "COUNT",
                        "查询周期内销售订单数量"),
                metric(
                        "contacted_customer_count",
                        "建联客户数",
                        decimal(data.customers().contactedCustomerCount()),
                        "COUNT",
                        "CRM 有联系人或联系电话的有效客户数"),
                metric(
                        "cooperated_customer_count",
                        "合作客户数",
                        decimal(data.sales().orderingCustomerCount()),
                        "COUNT",
                        "查询周期内产生非取消订单的客户数"),
                metric(
                        "repeat_customer_count",
                        "复购客户数",
                        decimal(data.sales().repeatCustomerCount()),
                        "COUNT",
                        "查询周期内有2笔及以上非取消订单的客户数"),
                metric(
                        "customer_activity_score",
                        "客户活跃度",
                        customerActivityScore,
                        "SCORE",
                        "按客户最近下单、订单数、回款数和销售额计算的0-100活跃评分"),
                metric(
                        "customer_churn_risk_count",
                        "流失预警客户数",
                        decimal(customerChurnRiskCount),
                        "COUNT",
                        "近30天以上未下单或无历史下单的客户数"),
                metric(
                        "ordering_customer_count",
                        "下单客户数",
                        decimal(data.sales().orderingCustomerCount()),
                        "COUNT",
                        "兼容旧口径：查询周期内有订单的客户数"),
                metric(
                        "active_customer_count",
                        "可用客户数",
                        decimal(data.customers().activeCustomerCount()),
                        "COUNT",
                        "CRM 有效客户数"),
                metric(
                        "sales_net_amount",
                        "销售净收入",
                        money(data.profit().salesNetAmount()),
                        "CNY",
                        "订单行金额扣减订单级退款分摊后的金额"),
                metric(
                        "estimated_cost_amount",
                        "估算销售成本",
                        money(data.profit().estimatedCostAmount()),
                        "CNY",
                        "订单行数量 × ERP 商品规格采购参考价"),
                metric(
                        "estimated_gross_profit",
                        "估算毛利",
                        money(data.profit().estimatedGrossProfit()),
                        "CNY",
                        "销售净收入 - ERP 采购参考价估算销售成本"),
                metric(
                        "estimated_gross_profit_rate",
                        "估算毛利率",
                        ratioValue(data.profit().estimatedGrossProfitRate()),
                        "PERCENT",
                        "估算毛利 / 销售净收入；成本缺失会影响准确性"),
                metric(
                        "cost_coverage_rate",
                        "成本覆盖率",
                        ratioValue(data.profit().costCoverageRate()),
                        "PERCENT",
                        "有 ERP 采购参考价的订单行金额占比"),
                metric(
                        "payment_risk_amount",
                        "回款风险金额",
                        money(data.paymentRisk().riskAmount()),
                        "CNY",
                        "超过客户账期且仍未回款订单金额"),
                metric(
                        "payment_risk_customer_count",
                        "回款风险门店数",
                        decimal(data.paymentRisk().riskCustomerCount()),
                        "COUNT",
                        "当前存在待回款订单的客户/门店数"),
                metric(
                        "payment_high_risk_customer_count",
                        "高风险门店数",
                        decimal(data.paymentRisk().highRiskCustomerCount()),
                        "COUNT",
                        "超过客户账期且回款率不高于20%的客户/门店数"),
                metric(
                        "payment_avg_overdue_days",
                        "平均逾期天数",
                        money(data.paymentRisk().averageOverdueDays()),
                        "DAYS",
                        "待回款订单超过客户账期后的平均逾期天数，缺失账期按30天"),
                metric(
                        "payment_risk_amount_rate",
                        "风险金额占比",
                        ratioValue(data.paymentRisk().riskAmountRate()),
                        "PERCENT",
                        "超过账期风险金额 / 销售额"),
                metric(
                        "payment_aging_bucket_count",
                        "回款账龄桶数",
                        decimal((long) data.paymentAgingBuckets().size()),
                        "COUNT",
                        "当前待回款订单按应回款到期日分桶的桶数量"),
                metric(
                        "target_achievement_rate",
                        "目标达成率",
                        targetAchievementRate,
                        "PERCENT",
                        "BI 目标配置表按城市/月份累计后的平均完成率"),
                metric(
                        "city_cost_amount",
                        "城市端成本",
                        money(data.cityCost().costAmount()),
                        "CNY",
                        "城市端成本 BI 快照表中的成本金额"),
                metric("city_cost_rate", "城市成本率", cityCostRate, "PERCENT", "城市端成本 / 销售额"),
                metric(
                        "inventory_risk_count",
                        "重点库存风险",
                        decimal((long) data.risks().size()),
                        "COUNT",
                        "当前筛选范围内优先关注的库存风险项"));
    }

    private static SupplyDashboardMetricCardView metric(
            String code, String name, BigDecimal value, String unit, String description) {
        return new SupplyDashboardMetricCardView(code, name, value, unit, null, null, description);
    }

    private static SupplyDashboardTrendPointView trend(SupplyDashboardStore.TrendPoint item) {
        return new SupplyDashboardTrendPointView(
                item.metricCode(),
                item.period(),
                money(item.value()),
                money(item.secondaryValue()));
    }

    private static SupplyDashboardRankingItemView ranking(SupplyDashboardStore.RankingItem item) {
        return new SupplyDashboardRankingItemView(
                item.rankType(),
                item.dimensionCode(),
                item.dimensionName(),
                item.regionCode(),
                item.regionName(),
                money(item.salesAmount()),
                money(item.paidAmount()),
                money(item.unpaidAmount()),
                number(item.orderCount()),
                number(item.customerCount()),
                ratioValue(item.rate()),
                item.currentRegionName(),
                item.orderRegionNames());
    }

    private static SupplyDashboardSalesMonthlyPerformanceView salesMonthlyPerformance(
            SupplyDashboardStore.SalesMonthlyPerformanceItem item) {
        return new SupplyDashboardSalesMonthlyPerformanceView(
                item.period(),
                item.ownerStaffCode(),
                item.ownerStaffName(),
                item.regionCode(),
                item.regionName(),
                money(item.salesAmount()),
                money(item.paidAmount()),
                money(item.unpaidAmount()),
                number(item.orderCount()),
                number(item.customerCount()),
                ratioValue(item.rate()));
    }

    private static SupplyDashboardProductSalesItemView productSales(
            SupplyDashboardStore.ProductSalesItem item) {
        return new SupplyDashboardProductSalesItemView(
                item.rankType(),
                item.dimensionCode(),
                item.dimensionName(),
                item.categoryCode(),
                item.categoryName(),
                money(item.salesQuantity()),
                money(item.salesAmount()),
                money(item.discountAmount()),
                money(item.refundAmount()),
                money(item.salesNetAmount()),
                money(item.estimatedCostAmount()),
                money(item.estimatedGrossProfit()),
                ratioValue(item.estimatedGrossProfitRate()),
                ratioValue(item.costCoverageRate()),
                number(item.orderCount()),
                number(item.customerCount()));
    }

    private static SupplyDashboardPaymentAgingBucketView paymentAgingBucket(
            SupplyDashboardStore.PaymentAgingBucket item) {
        return new SupplyDashboardPaymentAgingBucketView(
                item.bucketCode(),
                item.bucketName(),
                number(item.orderCount()),
                number(item.customerCount()),
                money(item.unpaidAmount()));
    }

    private static SupplyDashboardCityCostItemView cityCost(
            SupplyDashboardStore.CityCostItem item) {
        return new SupplyDashboardCityCostItemView(
                item.regionCode(),
                item.regionName(),
                money(item.costAmount()),
                money(item.budgetAmount()),
                money(item.varianceAmount()),
                money(item.salesAmount()),
                ratioValue(item.costRate()),
                number(item.recordCount()),
                item.latestCostTime());
    }

    private static SupplyDashboardTargetCompletionItemView targetCompletion(
            SupplyDashboardStore.TargetCompletionItem item) {
        return new SupplyDashboardTargetCompletionItemView(
                item.dimensionType(),
                item.dimensionCode(),
                item.dimensionName(),
                item.metricCode(),
                item.metricName(),
                money(item.targetValue()),
                item.actualValue() == null ? null : money(item.actualValue()),
                item.achievementRate(),
                item.configuredMonthCount(),
                item.periodMonthCount());
    }

    private static SupplyDashboardInventoryItemSummaryView inventoryItemSummary(
            SupplyDashboardStore.InventoryItemSummary item) {
        return new SupplyDashboardInventoryItemSummaryView(
                item.categoryCode(),
                item.categoryName(),
                item.unitCode(),
                money(item.procurementQuantity()),
                money(item.shippedQuantity()),
                money(item.remainingQuantity()),
                money(item.inactiveRemainingQuantity()));
    }

    private static SupplyDashboardCustomerSegmentItemView customerSegment(
            SupplyDashboardStore.CustomerSegmentItem item) {
        return new SupplyDashboardCustomerSegmentItemView(
                item.segmentCode(),
                item.segmentName(),
                number(item.customerCount()),
                money(item.salesAmount()),
                money(item.paidAmount()),
                money(item.unpaidAmount()),
                ratioValue(item.averageActivityScore()),
                number(item.churnRiskCustomerCount()));
    }

    private static SupplyDashboardCustomerActivityItemView customerActivity(
            SupplyDashboardStore.CustomerActivityItem item) {
        return new SupplyDashboardCustomerActivityItemView(
                item.customerCode(),
                item.customerName(),
                item.regionCode(),
                item.regionName(),
                item.ownerStaffCode(),
                item.ownerStaffName(),
                item.customerTypeCode(),
                item.customerTypeName(),
                item.segmentCode(),
                item.segmentName(),
                money(item.salesAmount()),
                money(item.paidAmount()),
                money(item.unpaidAmount()),
                number(item.orderCount()),
                number(item.paymentCount()),
                item.lastOrderTime(),
                item.lastPaymentTime(),
                number(item.inactiveDays()),
                ratioValue(item.activityScore()),
                item.churnRiskLevel());
    }

    private static SupplyDashboardInventoryReplenishmentItemView inventoryReplenishment(
            SupplyDashboardStore.InventoryReplenishmentItem item) {
        return new SupplyDashboardInventoryReplenishmentItemView(
                item.categoryCode(),
                item.categoryName(),
                item.productCode(),
                item.productName(),
                item.unitCode(),
                money(item.salesQuantity()),
                money(item.dailySalesQuantity()),
                money(item.availableQuantity()),
                money(item.inTransitQuantity()),
                money(item.coverageDays()),
                money(item.suggestedProcurementQuantity()),
                item.riskLevel(),
                item.inventoryStatus());
    }

    private static SupplyDashboardRiskItemView risk(SupplyDashboardStore.RiskItem item) {
        return new SupplyDashboardRiskItemView(
                item.riskType(),
                item.riskLevel(),
                item.dimensionCode(),
                item.dimensionName(),
                item.description(),
                item.primaryValue(),
                item.secondaryValue(),
                item.observedAt());
    }

    private static SupplyDashboardDataFreshnessView freshness(
            SupplyDashboardStore.DataFreshness item) {
        return new SupplyDashboardDataFreshnessView(
                item.sourceCode(),
                item.sourceName(),
                item.latestUpdatedTime(),
                item.status(),
                item.description());
    }

    private static List<SupplyDashboardRolePerspectiveView> rolePerspectives() {
        return List.of(
                new SupplyDashboardRolePerspectiveView(
                        "CEO",
                        "CEO",
                        List.of(
                                "sales_amount",
                                "paid_amount",
                                "target_achievement_rate",
                                "payment_risk_amount"),
                        List.of("overview", "cityTarget", "sourceSystemBreakdown", "paymentRisk"),
                        "默认关注经营规模、回款健康、城市目标和业务占比"),
                new SupplyDashboardRolePerspectiveView(
                        "OPERATION",
                        "运营",
                        List.of(
                                "city_cost_amount",
                                "city_cost_rate",
                                "inventory_risk_count",
                                "customer_churn_risk_count"),
                        List.of("cityCost", "skuSalesRanking", "inventoryRisk", "customerRisk"),
                        "默认关注城市预算执行、SKU动销、库存风险和客户流失预警"),
                new SupplyDashboardRolePerspectiveView(
                        "SALES",
                        "销售",
                        List.of(
                                "sales_amount",
                                "paid_amount",
                                "payment_risk_amount",
                                "ordering_customer_count"),
                        List.of("salesRanking", "collectionTrend", "paymentRiskCityRanking"),
                        "默认关注本人业绩、已收回款、回款风险和下单客户"),
                new SupplyDashboardRolePerspectiveView(
                        "CUSTOMER",
                        "客户运营",
                        List.of(
                                "active_customer_count",
                                "customer_activity_score",
                                "customer_churn_risk_count",
                                "repeat_customer_count"),
                        List.of(
                                "customerSegment",
                                "customerActivityRanking",
                                "customerChurnRiskRanking"),
                        "默认关注客户分层、活跃度和流失预警"));
    }

    private static List<SupplyDashboardMetricDefinitionView> definitions(
            Instant updatedAt, Instant cutoff) {
        return List.of(
                definition(
                        "sales_amount",
                        "销售额",
                        "SUM(bi_sales_order_fact.payable_amount)，排除逻辑删除和已取消订单",
                        "Analytics BI / bi_sales_order_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "paid_amount",
                        "总回款额",
                        "SUM(bi_sales_order_fact.paid_amount)，按订单事实累计已收金额统计",
                        "Analytics BI / bi_sales_order_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "unpaid_amount",
                        "待回款",
                        "截至所选期末的有效应收减去有效核销，按合同分期及有凭据的期初调整归集",
                        "Analytics BI / bi_sales_order_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "receipt_amount",
                        "期间实际回款",
                        "SUM(bi_sales_payment_fact.paid_amount)，按 payment_time 统计期间实际回款记录",
                        "Analytics BI / bi_sales_payment_fact",
                        "排除 deleted=1；不把订货宝付款流水默认识别为退款",
                        updatedAt,
                        cutoff),
                definition(
                        "product_sales_amount",
                        "商品销售额",
                        "SUM(bi_sales_order_line_fact.line_amount)，按商品或分类汇总",
                        "Analytics BI / bi_sales_order_line_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "product_sales_quantity",
                        "商品订货数量",
                        "SUM(bi_sales_order_line_fact.quantity)，按商品或分类汇总",
                        "Analytics BI / bi_sales_order_line_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "sku_sales_amount",
                        "SKU销售额",
                        "SUM(bi_sales_order_line_fact.line_amount)，按商品规格或SKU编码汇总",
                        "Analytics BI / bi_sales_order_line_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED；没有SKU编码时回落到商品编码",
                        updatedAt,
                        cutoff),
                definition(
                        "refund_amount",
                        "退款额",
                        "SUM(bi_sales_order_line_fact.refund_amount)，订单级退款按订单行金额比例分摊",
                        "Analytics BI / bi_sales_order_line_fact",
                        "退款按订单行金额比例分摊到行；不把订货宝付款流水默认识别为退款",
                        updatedAt,
                        cutoff),
                definition(
                        "sales_net_amount",
                        "销售净收入",
                        "SUM(bi_sales_order_line_fact.sales_net_amount)，订单行金额扣减订单级退款分摊",
                        "Analytics BI / bi_sales_order_line_fact",
                        "退款按订单行金额比例分摊到行",
                        updatedAt,
                        cutoff),
                definition(
                        "estimated_cost_amount",
                        "估算销售成本",
                        "SUM(bi_sales_order_line_fact.estimated_cost_amount)，订单行数量乘 ERP 商品规格采购参考价",
                        "Analytics BI / bi_sales_order_line_fact + ERP 商品规格采购参考价",
                        "采购参考价缺失时按0计入，并通过成本覆盖率提示",
                        updatedAt,
                        cutoff),
                definition(
                        "estimated_gross_profit",
                        "估算毛利",
                        "SUM(sales_net_amount - estimated_cost_amount)，销售净收入扣减订单级退款分摊和 ERP"
                            + " 采购参考价估算成本",
                        "Analytics BI / bi_sales_order_line_fact + ERP 商品规格采购参考价",
                        "退款按订单行金额比例分摊；不是真实出库成本",
                        updatedAt,
                        cutoff),
                definition(
                        "estimated_gross_profit_rate",
                        "估算毛利率",
                        "估算毛利 / 销售净收入；销售净收入为0时返回0",
                        "Analytics BI / bi_sales_order_line_fact",
                        "成本缺失会降低成本覆盖率，不宣称为真实毛利",
                        updatedAt,
                        cutoff),
                definition(
                        "payment_risk_amount",
                        "回款风险金额",
                        "SUM(bi_sales_order_fact.unpaid_amount)，仅统计超过客户账期且仍有待回款订单",
                        "Analytics BI / bi_sales_order_fact",
                        "客户账期缺失时按30天计算",
                        updatedAt,
                        cutoff),
                definition(
                        "payment_aging_bucket",
                        "回款账龄分布",
                        "待回款订单按 payment_due_date 与查询截止时间差分桶：未逾期、1-30天、31-60天、60天以上",
                        "Analytics BI / bi_sales_order_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED；仅统计 unpaid_amount>0",
                        updatedAt,
                        cutoff),
                definition(
                        "contacted_customer_count",
                        "建联客户数",
                        "COUNT(bi_customer_dim.customer_id)，仅统计有联系人或联系电话的有效客户",
                        "Analytics BI / bi_customer_dim",
                        "排除 deleted=1 和非 ACTIVE 客户",
                        updatedAt,
                        cutoff),
                definition(
                        "cooperated_customer_count",
                        "合作客户数",
                        "COUNT(DISTINCT bi_sales_order_fact.customer_id)，仅统计有非取消销售订单客户",
                        "Analytics BI / bi_sales_order_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "repeat_customer_count",
                        "复购客户数",
                        "COUNT(DISTINCT customer_id)，查询周期内非取消销售订单数>=2",
                        "Analytics BI / bi_sales_order_fact",
                        "排除 deleted=1 和 order_status_code 为 CANCELLED/DELETED",
                        updatedAt,
                        cutoff),
                definition(
                        "customer_abc_segment",
                        "客户ABC分层",
                        "按客户期间销售额降序累计贡献分层：A约前80%，B约80%-95%，其余为C",
                        "Analytics BI / bi_customer_dim + bi_sales_order_fact",
                        "客户销售额为0时归入C层",
                        updatedAt,
                        cutoff),
                definition(
                        "customer_activity_score",
                        "客户活跃度",
                        "订单数、回款记录数、近一次下单间隔和销售额共同计算为0-100分",
                        "Analytics BI / bi_customer_dim + bi_sales_order_fact +"
                            + " bi_sales_payment_fact",
                        "无历史下单按高流失风险处理",
                        updatedAt,
                        cutoff),
                definition(
                        "customer_churn_risk",
                        "客户流失预警",
                        "最后下单距查询截止日30天以上为预警，60天以上或无历史下单为高危",
                        "Analytics BI / bi_customer_dim + bi_sales_order_fact",
                        "仅用于业务跟进优先级，不等同客户真实流失判定",
                        updatedAt,
                        cutoff),
                definition(
                        "target_achievement_rate",
                        "目标达成率",
                        "实际值 / HR 接口返回的月度目标累计值；实际值按查询期间统计",
                        "HR 指标接口 + BI 事实表",
                        "目标值为0时不考核；人事指标读取失败时不补造目标",
                        updatedAt,
                        cutoff),
                definition(
                        "inventory_item_summary",
                        "库存/采购品项汇总",
                        "采购量、销售出库量按 ERP 单据汇总；留存量取当前库存快照",
                        "Analytics BI / ERP 采购单、销售出库单、库存余额",
                        "按商品分类+单位聚合，不跨单位相加",
                        updatedAt,
                        cutoff),
                definition(
                        "city_cost_amount",
                        "城市端成本",
                        "SUM(bi_city_cost_record.cost_amount)，按城市和成本类型汇总",
                        "Analytics BI / bi_city_cost_record",
                        "排除 deleted=1；Feishu 历史仅允许作为归档来源标记",
                        updatedAt,
                        cutoff),
                definition(
                        "city_cost_rate",
                        "城市成本率",
                        "城市端成本 / 销售额；销售额为0时返回0",
                        "Analytics BI / bi_city_cost_record + bi_sales_order_fact",
                        "销售额为0时返回0，不做跨源实时兜底",
                        updatedAt,
                        cutoff),
                definition(
                        "inventory_risk_count",
                        "重点库存风险",
                        "available_quantity <= 0 或 available_quantity < locked_quantity 的库存余额项",
                        "Analytics BI / bi_inventory_balance_current",
                        "看板只返回前20条重点风险项",
                        updatedAt,
                        cutoff));
    }

    private static SupplyDashboardMetricDefinitionView definition(
            String code,
            String name,
            String formula,
            String source,
            String exclusionRule,
            Instant updatedAt,
            Instant cutoff) {
        return new SupplyDashboardMetricDefinitionView(
                code,
                name,
                formula,
                source,
                "analytics-bi-service",
                "v1",
                exclusionRule,
                updatedAt,
                cutoff);
    }

    private static Instant cutoff(SupplyDashboardData data) {
        return data.freshness().stream()
                .map(SupplyDashboardStore.DataFreshness::latestUpdatedTime)
                .filter(Objects::nonNull)
                .max(Instant::compareTo)
                .orElse(null);
    }

    private Instant defaultDashboardTo(String tenantId, Instant now) {
        return store.latestSalesOrderDate(tenantId).orElse(now);
    }

    private static Instant monthStart(Instant instant) {
        return BiBusinessTime.monthStart(instant);
    }

    private static String code(String value, String name) {
        String normalized = upper(value);
        if (normalized == null) return null;
        if (!CODE.matcher(normalized).matches()) throw badRequest(name + "格式无效");
        return normalized;
    }

    private static String sourceSystemCode(String value) {
        String normalized = code(value, "sourceSystemCode");
        if ("DHB".equals(normalized)) return "DINGHUOBAO";
        return normalized;
    }

    private static String upper(String value) {
        String normalized = text(value, 64, "code");
        return normalized == null ? null : normalized.toUpperCase(Locale.ROOT);
    }

    private static String text(String value, int max, String name) {
        if (value == null) return null;
        String normalized = value.strip();
        if (normalized.isEmpty()) return null;
        if (normalized.length() > max) throw badRequest(name + "长度不能超过" + max);
        return normalized;
    }

    private static Long positiveId(Long value, String name) {
        if (value == null) return null;
        if (value < 1) throw badRequest(name + "必须大于0");
        return value;
    }

    private static BigDecimal money(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal decimal(Long value) {
        return BigDecimal.valueOf(number(value));
    }

    private static long number(Long value) {
        return value == null ? 0L : value;
    }

    private static BigDecimal ratio(BigDecimal numerator, BigDecimal denominator) {
        if (numerator == null
                || denominator == null
                || denominator.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }
        return numerator.multiply(ONE_HUNDRED).divide(denominator, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal averageTargetAchievement(
            List<SupplyDashboardStore.TargetCompletionItem> items) {
        List<BigDecimal> rates =
                items.stream()
                        .filter(
                                item ->
                                        item.targetValue() != null
                                                && item.targetValue().signum() > 0)
                        .filter(
                                item ->
                                        item.configuredMonthCount() == null
                                                || item.periodMonthCount() == null
                                                || item.configuredMonthCount()
                                                        .equals(item.periodMonthCount()))
                        .map(SupplyDashboardStore.TargetCompletionItem::achievementRate)
                        .filter(Objects::nonNull)
                        .toList();
        if (rates.isEmpty()) return BigDecimal.ZERO;
        BigDecimal total = rates.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return total.divide(BigDecimal.valueOf(rates.size()), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal averageCustomerActivityScore(
            List<SupplyDashboardStore.CustomerSegmentItem> items) {
        BigDecimal weightedScore = BigDecimal.ZERO;
        long customerCount = 0L;
        for (SupplyDashboardStore.CustomerSegmentItem item : items) {
            long count = number(item.customerCount());
            if (count <= 0) continue;
            weightedScore =
                    weightedScore.add(
                            ratioValue(item.averageActivityScore())
                                    .multiply(BigDecimal.valueOf(count)));
            customerCount += count;
        }
        if (customerCount == 0L) return BigDecimal.ZERO;
        return weightedScore.divide(BigDecimal.valueOf(customerCount), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal ratioValue(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message, List.of());
    }
}
