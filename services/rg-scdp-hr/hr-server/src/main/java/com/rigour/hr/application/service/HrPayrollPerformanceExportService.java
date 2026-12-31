package com.rigour.hr.application.service;

import com.rigour.erp.api.v1.model.ErpPayrollCategoryView;
import com.rigour.erp.api.v1.model.ErpPayrollProductView;
import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrPayrollSource;
import com.rigour.hr.application.port.out.TargetSettingsStore;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.math.BigDecimal.ZERO;
import static com.rigour.hr.application.port.out.HrPayrollSource.EXPORT_BATCH_SIZE;

/** 业绩报表读取领域 API，不用提成明细替代销售或整单付清业绩，不保存、重算工资。 */
@Service
public final class HrPayrollPerformanceExportService {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(HrPayrollPerformanceExportService.class);
    private final HrPayrollWorkflowService workflow;
    private final HrPayrollSource source;
    private final TargetSettingsStore targets;
    private final com.rigour.hr.application.port.out.HrPayrollStore payroll;
    private final com.rigour.hr.application.port.out.HrAttendanceStore attendance;
    private final PayrollSettlementAttribution settlementAttribution;
    public HrPayrollPerformanceExportService(HrPayrollWorkflowService workflow, HrPayrollSource source, TargetSettingsStore targets,
            com.rigour.hr.application.port.out.HrPayrollStore payroll,
            com.rigour.hr.application.port.out.HrAttendanceStore attendance,
            PayrollSettlementAttribution settlementAttribution) {
        this.workflow = workflow;
        this.source = source;
        this.targets = targets;
        this.payroll = payroll;
        this.attendance = attendance;
        this.settlementAttribution = settlementAttribution;
    }

    public List<PayrollPerformanceExportView> export(PayrollQuery query) {
        var tenant = HrPayrollService.actor("hr:payroll:read").tenantId().toString();
        return facts(tenant, query, workflow.exportSources(query));
    }

    public PayrollReportExportView exportReport(PayrollQuery query) {
        var tenant = HrPayrollService.actor("hr:payroll:read").tenantId().toString();
        // 复用同一批已鉴权工资快照，避免分次查询时工资版本或筛选范围发生变化。
        var records = workflow.export(query);
        return new PayrollReportExportView(records, facts(tenant, query, records));
    }

    private List<PayrollPerformanceExportView> facts(String tenant, PayrollQuery query, List<PayrollDetailView> rows) {
        if (rows.isEmpty()) return List.of();
        var month = YearMonth.parse(query.month());
        var allCodes = rows.stream().map(PayrollDetailView::employeeCode).distinct().toList();
        var employees = payroll.employeesInScope(tenant, allCodes, "hr:payroll:read");
        var confirmations = attendance.confirmationsInScope(tenant, month, allCodes, "hr:payroll:read").confirmations();
        var cityNames = orderCityNames(tenant);
        var categories = source.productCategories(tenant).stream()
                .collect(Collectors.toMap(ErpPayrollCategoryView::id, Function.identity()));
        var products = new HashMap<Long, ErpPayrollProductView>();
        var queriedVariants = new HashSet<Long>();
        var allTargets = targets.targets(tenant, query.month(), query.month());
        var subjects = targets.subjects(tenant).stream().filter(s -> "SALES_OWNER".equals(s.dimensionType()))
                .collect(Collectors.groupingBy(TargetSettingsModels.Subject::code));
        var targetsByEmployee = allTargets.stream().filter(t -> "SALES_OWNER".equals(t.dimensionType()))
                .collect(Collectors.groupingBy(TargetSettingsModels.Target::code));
        var monthlyTargets = allTargets.stream()
                .filter(t -> "SALES_OWNER".equals(t.dimensionType()))
                .collect(Collectors.toMap(t -> t.code() + ":" + t.metric(), TargetSettingsModels.Target::value));
        var result = new ArrayList<PayrollPerformanceExportView>(rows.size());
        for (int offset = 0; offset < rows.size(); offset += EXPORT_BATCH_SIZE) {
            var batch = rows.subList(offset, Math.min(offset + EXPORT_BATCH_SIZE, rows.size()));
            var codes = batch.stream().map(PayrollDetailView::employeeCode).distinct().toList();
            var historicalIds = historicalOrderIds(month, batch);
            var lines = readOrderBatch(month, codes.size(), "销售订单明细",
                    () -> source.payrollLinesBatch(tenant, codes, month.atDay(1), month.atEndOfMonth(), historicalIds));
            var receipts = receiptFactsBatch(tenant, month, batch, employees, lines);
            var lineVariants = lines.values().stream().flatMap(List::stream).map(OrderPayrollLineView::productVariantId);
            var receiptVariants = receipts.values().stream().flatMap(facts -> facts.orders().stream())
                    .flatMap(order -> Stream.ofNullable(order.productLines()).flatMap(List::stream))
                    .map(PayrollCollectionEvidenceView.ProductLine::productVariantId);
            var missing = Stream.concat(lineVariants, receiptVariants)
                    .filter(Objects::nonNull).filter(queriedVariants::add).toList();
            for (int begin = 0; begin < missing.size(); begin += 100)
                source.productsByVariants(tenant, missing.subList(begin, Math.min(begin + 100, missing.size())))
                        .forEach(p -> products.put(p.productVariantId(), p));
            for (var row : batch) {
                String code = row.employeeCode();
                var performance = row.calculation().performanceDetail();
                var report = summarize(row, lines.get(code), receipts.get(code), products, categories,
                        performance != null && performance.collectionTarget() != null ? performance.collectionTarget()
                                : monthlyTargets.get(code + ":FULLY_PAID_RECEIPT_BASIS"),
                        monthlyTargets.get(code + ":SALES_AMOUNT"), cityNames);
                result.add(PayrollPerformanceReportFacts.enrich(row, report, employees.get(code),
                        confirmations.get(code), targetsByEmployee.getOrDefault(code, List.of()),
                        subjects.getOrDefault(code, List.of())));
            }
        }
        return List.copyOf(result);
    }

    private Map<String, String> orderCityNames(String tenant) {
        try {
            return source.orderCityNames(tenant);
        } catch (RuntimeException unavailable) {
            log.warn("Exporting order performance using city codes because CRM city labels are unavailable", unavailable);
            return Map.of();
        }
    }

    private Map<String, ReceiptFacts> receiptFactsBatch(String tenant, YearMonth month, List<PayrollDetailView> rows,
            Map<String, PayrollEmployeeView> employees, Map<String, List<OrderPayrollLineView>> lines) {
        var results = new HashMap<String, ReceiptFacts>();
        var needCities = new ArrayList<String>();
        var needLive = new ArrayList<String>();
        boolean applies = settlementAttribution.applies(month);
        for (var row : rows) {
            var code = row.employeeCode();
            var employee = employees.get(code);
            var role = SalesPayrollBoardService.payrollRole(row, employee == null ? null : employee.payrollCategory());
            boolean sales = "SALES".equals(role);
            boolean archivedPayroll = locked(row);
            boolean unknownRole = role == null;
            if (unknownRole && applies && !archivedPayroll) {
                results.put(code, new ReceiptFacts(null, List.of(), List.of("工资快照缺少薪酬身份，回款归属待核定")));
                continue;
            }
            // 调岗人员可能仍有个人回款。启用末笔归属后，不能把其原销售额回填为回款额。
            if (!applies && !sales && !(unknownRole && archivedPayroll)) continue;
            if (archivedPayroll) {
                var archived = archivedReceipts(month, row, lines.get(code));
                if (!sales && !unknownRole && archived.orders().stream().anyMatch(order -> !code.equals(order.paymentOwnerCode()))) {
                    var issues = new ArrayList<>(archived.issues());
                    issues.add("已确认或发放的工资沿用原快照，部分历史回款缺少结清回款人依据");
                    archived = new ReceiptFacts(archived.amount(), archived.orders(), List.copyOf(issues));
                }
                results.put(code, archived);
                var lineOrderIds = lines.get(code).stream().map(OrderPayrollLineView::orderId).collect(Collectors.toSet());
                if (applies && archived.orders().stream().anyMatch(order -> !lineOrderIds.contains(orderId(order))))
                    needCities.add(code);
            } else if (applies) {
                needLive.add(code);
            }
        }
        var queryCodes = Stream.concat(needCities.stream(), needLive.stream()).distinct().toList();
        if (queryCodes.isEmpty()) return results;
        var settlements = readOrderBatch(month, queryCodes.size(), "整单付清回款",
                () -> source.payrollSettlementsBatch(tenant, queryCodes, month.atDay(1), month.atEndOfMonth()));
        needCities.forEach(code -> {
            var archived = results.get(code);
            results.put(code, new ReceiptFacts(archived.amount(), archived.orders(), archived.issues(), settlements.get(code)));
        });
        if (!needLive.isEmpty()) {
            var live = needLive.stream().collect(Collectors.toMap(Function.identity(), settlements::get));
            var calculated = settlementAttribution.calculateBatch(tenant, month, live);
            for (var row : rows) {
                var code = row.employeeCode();
                if (!live.containsKey(code)) continue;
                var result = calculated.get(code);
                if (result == null) throw HrPayrollService.bad(code + "：末笔回款来源不完整，请重新导出");
                if (PayrollPerformanceReportFacts.settlementChanged(row.calculation(), result.evidence()))
                    throw HrPayrollService.bad(row.month() + " " + code + "：" + PayrollPerformanceReportFacts.SETTLEMENT_CHANGED);
                results.put(code, receiptFacts(result));
            }
        }
        return results;
    }

    private <T> T readOrderBatch(YearMonth month, int people, String sourceName, Supplier<T> read) {
        try {
            return read.get();
        } catch (HttpServerErrorException | ResourceAccessException transientFailure) {
            log.warn("Retrying payroll export source={} month={} batchSize={}", sourceName, month, people, transientFailure);
            try {
                return read.get();
            } catch (RuntimeException unavailable) {
                throw sourceReadFailure(month, people, sourceName, unavailable);
            }
        } catch (RuntimeException unavailable) {
            throw sourceReadFailure(month, people, sourceName, unavailable);
        }
    }

    private BusinessException sourceReadFailure(YearMonth month, int people, String sourceName, RuntimeException unavailable) {
        log.warn("Payroll export source failed source={} month={} batchSize={}", sourceName, month, people, unavailable);
        return new BusinessException(ErrorCode.HR_PAYROLL_REPORT_SOURCE_UNAVAILABLE,
                sourceName + "数据读取失败，本次未生成报表，请稍后重新导出", List.of());
    }

    private static ReceiptFacts receiptFacts(PayrollSettlementAttribution.Result result) {
        return new ReceiptFacts(result.amount(), result.evidence(), result.issues(), result.rows());
    }

    private static boolean locked(PayrollDetailView row) {
        return "CONFIRMED".equals(row.statusCode()) || "PAID".equals(row.statusCode());
    }

    static List<Long> historicalOrderIds(YearMonth month, List<PayrollDetailView> rows) {
        var result = new LinkedHashSet<Long>();
        for (var row : rows) {
            if (locked(row)) archivedReceiptEvidence(month, row).stream()
                    .filter(order -> "FULLY_PAID".equals(order.kind()) && order.date() != null
                            && month.equals(YearMonth.from(order.date())))
                    .forEach(order -> addHistoricalOrderId(result, orderId(order)));
            var details = row.calculation().details();
            if (details != null) details.forEach(detail -> {
                if (detail.trace() != null) addHistoricalOrderId(result, detail.trace().orderId());
            });
        }
        return List.copyOf(result);
    }

    private static void addHistoricalOrderId(Set<Long> ids, String id) {
        if (id == null) return;
        try {
            long orderId = Long.parseLong(id);
            if (orderId > 0) ids.add(orderId);
        } catch (NumberFormatException legacyIdentifier) {
            // Old evidence may use a source key which cannot reference a formal numeric Order ID.
        }
    }

    private static List<PayrollCollectionEvidenceView> archivedReceiptEvidence(YearMonth month, PayrollDetailView row) {
        var calculation = row.calculation();
        var performance = calculation.performanceDetail();
        var evidence = calculation.settledOrders();
        if (evidence != null) return evidence;
        if (performance != null && performance.sources() != null
                && performance.sources().stream().anyMatch(s -> "FULLY_PAID".equals(s.kind())))
            return performance.sources();
        return SalesPayrollBoardService.employee(month, row, null, List.of()).orders().stream()
                .map(o -> new PayrollCollectionEvidenceView(o.id(), o.orderNo(), o.settledOn(), o.basis(), "FULLY_PAID"))
                .toList();
    }

    static ReceiptFacts archivedReceipts(
            YearMonth month, PayrollDetailView row, List<OrderPayrollLineView> lines) {
        var calculation = row.calculation();
        var performance = calculation.performanceDetail();
        var evidence = archivedReceiptEvidence(month, row);
        var salesOrders = lines.stream()
                .collect(Collectors.groupingBy(OrderPayrollLineView::orderId));
        var issues = new LinkedHashSet<String>();
        var orders = new LinkedHashMap<String, PayrollCollectionEvidenceView>();
        for (var order : evidence) {
            if (!"FULLY_PAID".equals(order.kind()) || order.date() == null
                    || !month.equals(YearMonth.from(order.date()))) continue;
            var orderId = orderId(order);
            if (order.productLines() != null) {
                orders.putIfAbsent(orderId, order);
                continue;
            }
            var historicalLines = salesOrders.getOrDefault(orderId, List.of());
            if (!historicalLines.isEmpty()) issues.add("部分历史工资的回款品类、数量及退款依据当前可查订单展示");
            var refunds = order.refundedAmount() == null && !historicalLines.isEmpty()
                    ? historicalLines.getFirst().refundedAmount() : order.refundedAmount();
            orders.putIfAbsent(orderId, new PayrollCollectionEvidenceView(
                    order.sourceId(), order.orderNo(), order.date(), order.amount(), order.kind(),
                    order.settlementPaymentId(), order.settlementPaymentNo(), order.paymentOwnerCode(),
                    order.paymentOwnerName(), order.paymentOwnerEvidence(), order.actualCashDate(),
                    refunds,
                    historicalLines.stream().map(line -> new PayrollCollectionEvidenceView.ProductLine(
                            line.lineId(), line.productId(), line.productVariantId(), line.productName(),
                            line.unitCode(), line.quantity(), line.lineAmount())).toList(),
                    order.settlementMethod(), order.returnNos(), order.reversalNos(), order.refundNos()));
        }
        var total = orders.values().stream().map(PayrollCollectionEvidenceView::amount).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (orders.isEmpty() && calculation.settledOrders() == null)
            total = performance == null ? null : performance.collections();
        return new ReceiptFacts(total, List.copyOf(orders.values()), List.copyOf(issues));
    }

    private static String orderId(PayrollCollectionEvidenceView order) {
        var id = order.sourceId();
        return id != null && id.startsWith("FULL:") ? id.substring(5) : id;
    }

    static PayrollPerformanceExportView summarize(PayrollDetailView row, List<OrderPayrollLineView> lines,
            Map<Long, ErpPayrollProductView> products,
            Map<Long, ErpPayrollCategoryView> categories, BigDecimal collectionTarget, BigDecimal salesTarget) {
        return summarize(row, lines, null, products, categories, collectionTarget, salesTarget);
    }

    static PayrollPerformanceExportView summarize(PayrollDetailView row, List<OrderPayrollLineView> lines,
            ReceiptFacts receipts, Map<Long, ErpPayrollProductView> products,
            Map<Long, ErpPayrollCategoryView> categories, BigDecimal collectionTarget, BigDecimal salesTarget) {
        return summarize(row, lines, receipts, products, categories, collectionTarget, salesTarget, Map.of());
    }

    static PayrollPerformanceExportView summarize(PayrollDetailView row, List<OrderPayrollLineView> lines,
            ReceiptFacts receipts, Map<Long, ErpPayrollProductView> products,
            Map<Long, ErpPayrollCategoryView> categories, BigDecimal collectionTarget, BigDecimal salesTarget,
            Map<String, String> cityNames) {
        var month = YearMonth.parse(row.month());
        var issues = new LinkedHashSet<String>();
        if (PayrollPerformanceReportFacts.previousCommission(row)) issues.add(PayrollPerformanceReportFacts.PREVIOUS_COMMISSION);
        var buckets = new LinkedHashMap<String, Amounts>();
        for (String code : List.of("NOODLES", "ACCESSORIES", "CLOTH", "OTHER")) buckets.put(code, new Amounts());
        var cloth = new LinkedHashMap<String, BigDecimal>();
        var quantities = new LinkedHashMap<String, Map<String, BigDecimal>>();
        for (String code : List.of("A300_A500", "A600_A800", "SNOOKER")) cloth.put(code, BigDecimal.ZERO);
        for (String code : cloth.keySet()) quantities.put(code, new TreeMap<>());
        var byOrder = lines.stream().collect(Collectors.groupingBy(OrderPayrollLineView::orderId, LinkedHashMap::new, Collectors.toList()));
        var cities = new PayrollPerformanceCityBreakdown();
        lines.forEach(line -> cities.observe(line.orderId(), line.cityCode(), line.qualityStatus()));
        if (receipts != null) receipts.settlements().stream().filter(order -> "COMPLETE".equals(order.qualityStatus()))
                .forEach(order -> cities.observe(order.orderId(), order.orderCityCode(), order.qualityStatus()));
        BigDecimal totalReceipts = BigDecimal.ZERO, refunds = BigDecimal.ZERO;
        BigDecimal totalSales = BigDecimal.ZERO;
        var seenLines = new HashSet<String>();
        for (var orderLines : byOrder.values()) {
            var first = orderLines.getFirst();
            // 订单服务同时返回本月下单、本月结清和快照关联的订单。仅当业绩归本月才计入销售额。
            if (first.fullyPaidDate() == null || !month.equals(YearMonth.from(first.fullyPaidDate()))) continue;
            for (var line : orderLines) {
                if (!seenLines.add(line.lineId())) throw HrPayrollService.bad("销售订单行重复，无法完整导出");
                if (!row.employeeCode().equals(line.employeeCode())) throw HrPayrollService.bad("订单销售归属不一致");
                if (!"COMPLETE".equals(line.qualityStatus())) throw HrPayrollService.bad("订单资料待核定，无法完整导出业绩汇总");
                if (line.lineAmount() == null || line.lineAmount().signum() < 0)
                    throw HrPayrollService.bad("商品行金额缺失或异常，请先核对订单");
            }
            var weights = orderLines.stream().map(OrderPayrollLineView::lineAmount).toList();
            var sales = allocate(roundedIncrement(totalSales, first.orderAmount()), weights);
            // 末笔有效回款人取得整单回款和商品数量。原销售额独立列示，历史锁定工资沿用快照。
            var paid = receipts == null ? sales : Collections.nCopies(orderLines.size(), ZERO);
            var city = cities.city(first.orderId(), null);
            if (first.orderAmount().signum() != 0) cities.include(city);
            for (int i = 0; i < orderLines.size(); i++) {
                var line = orderLines.get(i);
                var product = products.get(line.productVariantId());
                String category = category(product == null ? null : product.categoryId(), categories);
                var bucket = buckets.get(category);
                bucket.sales = bucket.sales.add(sales.get(i));
                bucket.receipts = bucket.receipts.add(paid.get(i));
                cities.add(city, category, sales.get(i), paid.get(i), ZERO);
                if ("CLOTH".equals(category)) {
                    String group = clothGroup(product == null ? line.productName() : product.productName(), product == null ? null : product.specification());
                    if (group != null) {
                        cloth.merge(group, sales.get(i), BigDecimal::add);
                        if (receipts == null) {
                            if (line.quantity() == null || line.quantity().signum() < 0 || line.unitCode() == null || line.unitCode().isBlank())
                                throw HrPayrollService.bad("整单付清台呢的数量或单位缺失，请先核对订单");
                            quantities.get(group).merge(line.unitCode(), line.quantity(), BigDecimal::add);
                        }
                    }
                    else if (sales.get(i).signum() != 0 || paid.get(i).signum() != 0)
                        issues.add("台呢含其他型号，销售及整单付清业绩包含该部分，未计入三组数量");
                }
                if (product == null) issues.add("部分商品未关联ERP分类，计入其他品类");
            }
            totalSales = totalSales.add(first.orderAmount());
            if (receipts == null) {
                totalReceipts = totalReceipts.add(first.orderAmount());
                if (first.refundedAmount() != null) refunds = refunds.add(first.refundedAmount());
            }
        }
        if (receipts != null) {
            issues.addAll(receipts.issues());
            for (var order : receipts.orders()) {
                if (order.refundedAmount() != null) refunds = refunds.add(order.refundedAmount());
                if (order.amount() == null) continue;
                var paid = roundedIncrement(totalReceipts, order.amount());
                addReceipt(order, paid, products, categories, buckets, quantities, issues, cities);
                totalReceipts = totalReceipts.add(order.amount());
            }
            if (receipts.amount() != null && receipts.amount().compareTo(totalReceipts) != 0) {
                var other = buckets.get("OTHER");
                other.receipts = other.receipts.add(money(receipts.amount()).subtract(money(totalReceipts)));
                issues.add("历史工资未保留完整结清商品明细，品类未分配金额列入其他品类");
            }
            totalReceipts = receipts.amount();
            if (totalReceipts == null)
                issues.add("回款总额待核，品类回款及台呢数量仅包含已核定订单");
        }
        var savedDetails = row.calculation().details();
        var commissionDetails = savedDetails == null ? List.<PayrollCommissionDetailView>of() : savedDetails;
        var commissionCities = new LinkedHashMap<String, String>();
        for (var detail : commissionDetails) {
            var trace = detail.trace();
            var line = detail.sourceLineId();
            if (line == null || line.isBlank()) continue;
            var city = trace == null ? null : cities.city(trace.orderId(), trace.cityCode());
            if (!commissionCities.containsKey(line)) commissionCities.put(line, city);
            else if (!Objects.equals(commissionCities.get(line), city)) commissionCities.put(line, null);
        }
        for (var detail : commissionDetails) {
            var product = detail.trace() == null ? null : detail.trace().product();
            String code = product == null ? "OTHER" : category(product.categoryId(), categories);
            var amount = buckets.get(code);
            if (detail.released() == null) amount.commissionPending = true;
            else {
                amount.commission = amount.commission.add(detail.released());
                cities.add(commissionCities.get(detail.sourceLineId()), code, ZERO, ZERO, detail.released());
            }
        }
        if (row.calculation().commission() == null) issues.add("提成待核对，详见核对事项");
        else {
            var detailsTotal = buckets.values().stream().map(a -> a.commission).reduce(BigDecimal.ZERO, BigDecimal::add);
            var adjustment = row.calculation().commission().subtract(detailsTotal);
            if (adjustment.signum() != 0) issues.add(savedDetails == null
                    ? "工资快照缺少提成明细，提成合计沿用工资快照，未分摊到品类"
                    : "提成调整 " + money(adjustment).toPlainString() + " 元，已计入总提成，未分摊到品类");
        }
        if (buckets.get("OTHER").sales.signum() != 0 || buckets.get("OTHER").receipts.signum() != 0)
            issues.add("其他品类销售及回款包含在总额中，详见品类业绩明细");
        if (refunds.signum() != 0) issues.add("本期付清订单累计退款 " + money(refunds).toPlainString() + " 元，业绩影响待核定");
        if (collectionTarget == null) issues.add("回款指标未配置");
        // 普通销售按入职阶段考核回款；未单独设置销售目标不等于薪酬规则缺失。
        return new PayrollPerformanceExportView(row.id(), row.revision(), row.month(), row.employeeCode(), row.employeeName(), row.cityName(),
                buckets.entrySet().stream().map(e -> new PayrollPerformanceExportView.Category(e.getKey(), categoryName(e.getKey()),
                        money(e.getValue().sales), money(e.getValue().receipts), e.getValue().commissionPending ? null : money(e.getValue().commission))).toList(),
                cloth.entrySet().stream().map(e -> new PayrollPerformanceExportView.ClothSales(e.getKey(), clothName(e.getKey()), money(e.getValue()),
                        quantities.get(e.getKey()).entrySet().stream().map(q -> new PayrollPerformanceExportView.UnitQuantity(q.getKey(), q.getValue())).toList())).toList(),
                money(totalSales), totalReceipts == null ? null : money(totalReceipts), money(refunds), collectionTarget, salesTarget, row.calculation().commission(), List.copyOf(issues),
                null, null, null, null, null, List.of(), null,
                cities.finish(totalReceipts, row.calculation().commission(), cityNames),
                commissionCities.entrySet().stream().map(entry -> new PayrollPerformanceExportView.CommissionCity(
                        entry.getKey(), entry.getValue(), entry.getValue() == null ? null : cityNames.get(entry.getValue())))
                        .toList());
    }

    private static BigDecimal roundedIncrement(BigDecimal prior, BigDecimal amount) {
        if (amount == null) throw HrPayrollService.bad("订单金额缺失，无法汇总销售额");
        return money(prior.add(amount)).subtract(money(prior));
    }

    private static void addReceipt(PayrollCollectionEvidenceView order, BigDecimal paidAmount,
            Map<Long, ErpPayrollProductView> products,
            Map<Long, ErpPayrollCategoryView> categories, Map<String, Amounts> buckets,
            Map<String, Map<String, BigDecimal>> quantities, Set<String> issues,
            PayrollPerformanceCityBreakdown cities) {
        var lines = order.productLines();
        var city = cities.city(orderId(order), null);
        if (order.amount().signum() != 0) cities.include(city);
        boolean invalidLines = lines == null || lines.isEmpty()
                || lines.stream().anyMatch(l -> l.lineAmount() == null || l.lineAmount().signum() < 0);
        if (invalidLines || lines.stream().allMatch(l -> l.lineAmount().signum() == 0)) {
            var other = buckets.get("OTHER");
            other.receipts = other.receipts.add(paidAmount);
            cities.add(city, "OTHER", ZERO, paidAmount, ZERO);
            issues.add(order.orderNo() + " 结清商品行缺失或金额异常，回款列入其他品类");
            return;
        }
        var paid = allocate(paidAmount, lines.stream().map(PayrollCollectionEvidenceView.ProductLine::lineAmount).toList());
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var product = line.productVariantId() == null ? null : products.get(line.productVariantId());
            var code = category(product == null ? null : product.categoryId(), categories);
            buckets.get(code).receipts = buckets.get(code).receipts.add(paid.get(i));
            cities.add(city, code, ZERO, paid.get(i), ZERO);
            if (product == null) issues.add("部分商品未关联ERP分类，计入其他品类");
            if (!"CLOTH".equals(code)) continue;
            var group = clothGroup(product.productName(), product.specification());
            if (group == null) {
                issues.add("台呢含其他型号，销售及整单付清业绩包含该部分，未计入三组数量");
            } else if (line.quantity() == null || line.quantity().signum() < 0 || line.unit() == null || line.unit().isBlank()) {
                issues.add(order.orderNo() + " 整单付清台呢的数量或单位缺失，数量待核");
            } else {
                quantities.get(group).merge(line.unit(), line.quantity(), BigDecimal::add);
            }
        }
    }

    record ReceiptFacts(BigDecimal amount, List<PayrollCollectionEvidenceView> orders,
                        List<String> issues, List<OrderPayrollSettlementView> settlements) {
        ReceiptFacts(BigDecimal amount, List<PayrollCollectionEvidenceView> orders, List<String> issues) {
            this(amount, orders, issues, List.of());
        }
    }

    /** Cumulative cent allocation preserves each order/receipt total, including small amounts. */
    static List<BigDecimal> allocate(BigDecimal amount, List<BigDecimal> weights) {
        if (amount == null) throw HrPayrollService.bad("订单金额缺失，无法汇总销售额");
        var total = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.signum() == 0) {
            if (amount.signum() != 0) throw HrPayrollService.bad("订单商品金额为零，无法分摊回款或整单折扣");
            return Collections.nCopies(weights.size(), BigDecimal.ZERO);
        }
        var result = new ArrayList<BigDecimal>();
        BigDecimal cumulative = BigDecimal.ZERO, previous = BigDecimal.ZERO;
        for (var weight : weights) {
            cumulative = cumulative.add(weight);
            var current = amount.multiply(cumulative).divide(total, 2, RoundingMode.HALF_UP);
            result.add(current.subtract(previous));
            previous = current;
        }
        return result;
    }

    static String category(Long id, Map<Long, ErpPayrollCategoryView> categories) {
        var names = new HashSet<String>();
        var visited = new HashSet<Long>();
        while (id != null && visited.add(id)) {
            var category = categories.get(id);
            if (category == null) break;
            names.add(category.name()); id = category.parentId();
        }
        if (names.contains("台呢")) return "CLOTH";
        if (names.contains("方便面")) return "NOODLES";
        if (names.contains("台球周边")) return "ACCESSORIES";
        return "OTHER";
    }

    static String clothGroup(String name, String specification) {
        String value = ((name == null ? "" : name) + " " + (specification == null ? "" : specification)).toUpperCase(Locale.ROOT);
        if (value.contains("斯诺克")) return "SNOOKER";
        if (value.matches(".*\\bA(?:300|500B?)\\b.*")) return "A300_A500";
        if (value.matches(".*\\bA(?:600|700|800)\\b.*")) return "A600_A800";
        return null;
    }
    static String categoryName(String code) { return switch (code) { case "NOODLES" -> "方便面"; case "ACCESSORIES" -> "台球周边"; case "CLOTH" -> "台呢"; default -> "其他品类"; }; }
    static String clothName(String code) { return switch (code) { case "A300_A500" -> "A300/A500B"; case "A600_A800" -> "A600/A700/A800"; default -> "澳洋斯诺克"; }; }
    static BigDecimal money(BigDecimal n) { return n.setScale(2, RoundingMode.HALF_UP); }
    private static final class Amounts {
        BigDecimal sales = BigDecimal.ZERO, receipts = BigDecimal.ZERO, commission = BigDecimal.ZERO;
        boolean commissionPending;
    }
}
