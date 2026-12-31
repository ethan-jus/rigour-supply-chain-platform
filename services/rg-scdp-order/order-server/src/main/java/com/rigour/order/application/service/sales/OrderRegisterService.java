package com.rigour.order.application.service.sales;

import com.rigour.order.api.v1.model.FundDocumentAttachmentView;
import com.rigour.order.api.v1.model.OrderRegisterModels.NumberMappingView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderNumberMappingResult;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterLineView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterOrderView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPage;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPaymentView;
import com.rigour.order.api.v1.model.OrderRegisterModels.PaymentCheckCommand;
import com.rigour.order.application.port.out.CrmCustomerAreaDisplayClient;
import com.rigour.order.application.port.out.FundAttachmentUrlResolver;
import com.rigour.order.application.port.out.HrEmployeeDisplayClient;
import com.rigour.order.application.port.out.OrderInvoiceStore;
import com.rigour.order.application.port.out.OrderRegisterStore;
import com.rigour.order.application.port.out.OrderRegisterStore.ApplyNumberMapping;
import com.rigour.order.application.port.out.OrderRegisterStore.LineCriteria;
import com.rigour.order.application.port.out.OrderRegisterStore.NumberMappingCriteria;
import com.rigour.order.application.port.out.OrderRegisterStore.OrderCriteria;
import com.rigour.order.application.port.out.OrderRegisterStore.PaymentCriteria;
import com.rigour.order.domain.invoice.OrderInvoiceStatus;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 订单登记读取用例；归属和金额口径由仓储统一实现，服务层只做权限、校验和展示名补齐。 */
@Service
public class OrderRegisterService {
    private static final Logger log = LoggerFactory.getLogger(OrderRegisterService.class);
    private static final String READ_PERMISSION = "order:read";
    private static final String WRITE_PERMISSION = "order:write";
    private static final String CHECK_PERMISSION = "order:payment:check";
    private static final UUID SERVICE_PRINCIPAL_ID =
            UUID.nameUUIDFromBytes(
                    "service:rigour-order-center-service".getBytes(StandardCharsets.UTF_8));
    private static final Set<String> CRM_CUSTOMER_READ_PERMISSIONS = Set.of("crm:customer:read");
    private static final Set<String> HR_EMPLOYEE_READ_PERMISSIONS = Set.of("hr:employee:read");

    private final OrderRegisterStore store;
    private final CrmCustomerAreaDisplayClient crmAreaDisplayClient;
    private final HrEmployeeDisplayClient hrEmployeeDisplayClient;
    private final OrderInvoiceStore invoiceStore;
    private final FundAttachmentUrlResolver fundAttachmentUrlResolver;

    public OrderRegisterService(
            OrderRegisterStore store,
            CrmCustomerAreaDisplayClient crmAreaDisplayClient,
            HrEmployeeDisplayClient hrEmployeeDisplayClient,
            OrderInvoiceStore invoiceStore,
            ObjectProvider<FundAttachmentUrlResolver> fundAttachmentUrlResolverProvider) {
        this.store = store;
        this.crmAreaDisplayClient = crmAreaDisplayClient;
        this.hrEmployeeDisplayClient = hrEmployeeDisplayClient;
        this.invoiceStore = invoiceStore;
        this.fundAttachmentUrlResolver =
                fundAttachmentUrlResolverProvider.getIfAvailable(() -> FundAttachmentUrlResolver.NONE);
    }

    /** One consistent database view, bounded to one export worker and three minutes. */
    @org.springframework.transaction.annotation.Transactional(readOnly=true, timeout=180,
            isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public void exportSnapshot(Runnable task) {
        RegisterPage.readSnapshot(task);
    }

    public OrderRegisterPage<OrderRegisterOrderView> orders(
            int begin,
            int step,
            String orderNo,
            Long customerId,
            String customerName,
            String customerCode,
            String regionCode,
            String ownerEmployeeCode,
            Long departmentId,
            Boolean includeSubDepartments,
            Instant orderDateFrom,
            Instant orderDateTo,
            String orderStatusCode,
            String paymentStatusCode,
            Boolean hasUnpaid,
            String invoiceStatusCode,
            Boolean dhbLinked,
            String dhbOrderNo,
            Boolean hasDiscount, String sortBy, String sortDirection, String createdBy, Instant paymentTimeFrom, Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode, String paymentOwnerEmployeeCode, Long storeId) {
        CallerIdentity actor = actor(RegisterPage.ORDERS.permission());
        requireRange(settledFrom, settledTo, "结清日期范围无效");
        requireRange(paymentTimeFrom, paymentTimeTo, "paymentTimeFrom不能晚于paymentTimeTo");
        var criteria =
                new OrderCriteria(
                        text(orderNo, 80, "orderNo"),
                        optionalId(customerId, "customerId无效"),
                        text(customerName, 200, "customerName"),
                        text(customerCode, 64, "customerCode"),
                        text(regionCode, 128, "regionCode"),
                        text(ownerEmployeeCode, 50, "ownerEmployeeCode"),
                        departmentScopeIds(actor, departmentId, includeSubDepartments),
                        orderDateFrom,
                        orderDateTo,
                        text(orderStatusCode, 64, "orderStatusCode"),
                        text(paymentStatusCode, 64, "paymentStatusCode"),
                        hasUnpaid,
                        invoiceStatusCode(invoiceStatusCode),
                        dhbLinked, text(dhbOrderNo, 80, "dhbOrderNo"), hasDiscount, sortBy, sortDirection, text(createdBy, 200, "createdBy"), paymentTimeFrom, paymentTimeTo, Set.of(), Map.of(), text(paymentOwnerEmployeeCode, 50, "paymentOwnerEmployeeCode"), settledFrom, settledTo, settlementMethod(settlementMethodCode),
                        optionalId(storeId, "storeId无效"));
        requireRange(orderDateFrom, orderDateTo, "orderDateFrom不能晚于orderDateTo");
        var result = store.orders(actor.tenantId().toString(), pageBegin(begin), pageStep(step), criteria);
        if (RegisterPage.snapshot()!=null) return withRegionNames(actor,result);
        return withStores(actor, withInvoiceStatuses(actor, withRegionNames(actor, result)), OrderRegisterOrderView::id);
    }

    /** 同字段多值取并集，商品和规格必须命中同一明细；兼容旧版单规格参数。 */
    private static List<Long> filterVariantIds(List<Long> productIds, Long variantId, List<Long> values) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (variantId != null) ids.add(variantId);
        if (values != null) ids.addAll(values);
        if (ids.isEmpty()) return null;
        if (ids.size() > 500 || ids.stream().anyMatch(id -> id == null || id <= 0)) {
            throw badRequest("productVariantIds包含无效规格ID或超过500个规格");
        }
        if (productIds == null || productIds.isEmpty()) {
            throw badRequest("请选择商品后再选择商品规格");
        }
        return List.copyOf(ids);
    }

    private static List<Long> filterProductIds(List<Long> values) {
        if (values == null || values.isEmpty()) return null;
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Long value : values) {
            if (value == null) continue;
            if (value < 1) throw badRequest("productIds包含无效商品ID");
            ids.add(value);
        }
        if (ids.isEmpty()) return null;
        if (ids.size() > 500) throw badRequest("productIds单次最多筛选500个商品");
        return List.copyOf(ids);
    }

    /** 发票状态筛选只接受列表展示口径：未申请、待开票、已开票。 */
    /** 发票状态筛选只接受白名单；非法值返回 400，避免被当成“不筛选”放大成全量。 */
    private static String invoiceStatusCode(String value) {
        String code = text(value, 32, "invoiceStatusCode");
        if (code == null) return null;
        if (!Set.of("NOT_APPLIED", "PENDING", "INVOICED").contains(code)) {
            throw badRequest("invoiceStatusCode无效");
        }
        return code;
    }

    /** 财务核对回款：与银行流水核对后写入交易单号（凭证验重 + 方便对账）并标记已核对。 */
    public OrderRegisterPaymentView checkPayment(Long id, PaymentCheckCommand command) {
        CallerIdentity actor = actor(CHECK_PERMISSION);
        if (id == null || id < 1) throw badRequest("回款ID无效");
        if (command == null) throw badRequest("核对参数不能为空");
        String transactionNo = text(command.transactionNo(), 128, "transactionNo");
        if (transactionNo == null) throw badRequest("交易单号不能为空");
        if (command.revision() == null || command.revision() < 1) {
            throw badRequest("回款版本不能为空");
        }
        return store.checkPayment(
                actor.tenantId().toString(),
                id,
                transactionNo,
                command.revision(),
                actor.principalId() == null ? null : actor.principalId().toString(),
                Instant.now());
    }

    public OrderRegisterPage<OrderRegisterLineView> lines(
            int begin,
            int step,
            String orderNo,
            Long customerId,
            String customerName,
            String customerCode,
            String regionCode,
            String ownerEmployeeCode,
            Long departmentId,
            Boolean includeSubDepartments,
            Instant orderDateFrom,
            Instant orderDateTo,
            String orderStatusCode,
            String productKeyword,
            String productCode,
            List<Long> productIds,
            String paymentStatusCode,
            Boolean hasDiscount,
            String sortBy,
            String sortDirection,
            Long productVariantId,
            List<Long> productVariantIds,
            Instant paymentTimeFrom,
            Instant paymentTimeTo, String paymentOwnerEmployeeCode) {
        CallerIdentity actor = actor(RegisterPage.LINES.permission());
        productVariantIds = filterVariantIds(productIds, productVariantId, productVariantIds);
        requireRange(orderDateFrom, orderDateTo, "orderDateFrom不能晚于orderDateTo");
        requireRange(paymentTimeFrom, paymentTimeTo, "paymentTimeFrom不能晚于paymentTimeTo");
        var criteria =
                new LineCriteria(
                        text(orderNo, 80, "orderNo"),
                        optionalId(customerId, "customerId无效"),
                        text(customerName, 200, "customerName"),
                        text(customerCode, 64, "customerCode"),
                        text(regionCode, 128, "regionCode"),
                        text(ownerEmployeeCode, 50, "ownerEmployeeCode"),
                        departmentScopeIds(actor, departmentId, includeSubDepartments),
                        orderDateFrom,
                        orderDateTo,
                        text(orderStatusCode, 64, "orderStatusCode"),
                        text(productKeyword, 200, "productKeyword"),
                        text(productCode, 128, "productCode"),
                        filterProductIds(productIds),
                        text(paymentStatusCode, 64, "paymentStatusCode"), hasDiscount, sortBy, sortDirection, null, productVariantIds, paymentTimeFrom, paymentTimeTo, Set.of(), Map.of(), text(paymentOwnerEmployeeCode, 50, "paymentOwnerEmployeeCode"));
        var result = store.lines(actor.tenantId().toString(), pageBegin(begin), pageStep(step), criteria);
        return withStores(actor, withRegionNames(actor, result), OrderRegisterLineView::orderId);
    }

    // The only ids sent to the projection are from this caller's authorised, paginated results.
    private <T> OrderRegisterPage<T> withStores(CallerIdentity actor, OrderRegisterPage<T> page,
                                                java.util.function.Function<T,Long> orderId) {
        if (page.items().isEmpty() || RegisterPage.snapshot()!=null) return page;
        var ids = page.items().stream().map(orderId).filter(java.util.Objects::nonNull).distinct().toList();
        var links = store.linkedStores(actor.tenantId().toString(),ids);
        if (links==null || links.isEmpty()) return page;
        return new OrderRegisterPage<>(page.total(),page.begin(),page.step(),page.items(),page.totals(),page.coverage(),links);
    }

    public OrderRegisterPage<OrderRegisterPaymentView> payments(
            int begin,
            int step,
            String orderNo,
            Long customerId,
            String customerName,
            String customerCode,
            String regionCode,
            String ownerEmployeeCode,
            Long departmentId,
            Boolean includeSubDepartments,
            Instant orderDateFrom,
            Instant orderDateTo,
            String orderStatusCode,
            String paymentNo,
            String transactionNo,
            String paymentStatusCode,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode,
            String sortBy,
            String sortDirection, String createdBy,
            List<Long> productIds,
            Long productVariantId,
            List<Long> productVariantIds) {
        CallerIdentity actor = actor(RegisterPage.PAYMENTS.permission());
        productVariantIds = filterVariantIds(productIds, productVariantId, productVariantIds);
        if (productIds != null && (productIds.size() > 10000 || productIds.stream().anyMatch(id -> id == null || id < 0))) {
            throw badRequest("productIds无效或超过10000个");
        }
        requireRange(orderDateFrom, orderDateTo, "orderDateFrom不能晚于orderDateTo");
        requireRange(settledFrom, settledTo, "结清日期范围无效");
        requireRange(paymentTimeFrom, paymentTimeTo, "paymentTimeFrom不能晚于paymentTimeTo");
        var criteria =
                new PaymentCriteria(
                        text(orderNo, 80, "orderNo"),
                        optionalId(customerId, "customerId无效"),
                        text(customerName, 200, "customerName"),
                        text(customerCode, 64, "customerCode"),
                        text(regionCode, 128, "regionCode"),
                        text(ownerEmployeeCode, 50, "ownerEmployeeCode"),
                        departmentScopeIds(actor, departmentId, includeSubDepartments),
                        orderDateFrom,
                        orderDateTo,
                        text(orderStatusCode, 64, "orderStatusCode"),
                        text(paymentNo, 64, "paymentNo"),
                        text(transactionNo, 128, "transactionNo"),
                        text(paymentStatusCode, 32, "paymentStatusCode"),
                        paymentTimeFrom,
                        paymentTimeTo,
                        text(sortBy, 32, "sortBy"),
                        text(sortDirection, 8, "sortDirection"), text(createdBy, 200, "createdBy"), productIds, null, productVariantIds, Set.of(), Map.of(), settledFrom, settledTo, settlementMethod(settlementMethodCode));
        var result = store.payments(actor.tenantId().toString(), pageBegin(begin), pageStep(step), criteria);
        if (RegisterPage.snapshot()!=null) return withRegionNames(actor,result);
        var page = withAttachmentViews(actor, withRegionNames(actor, result));
        var numbers = store.voucherTransactionNos(actor.tenantId().toString(), page.items().stream().map(OrderRegisterPaymentView::id).filter(java.util.Objects::nonNull).toList());
        return withStores(actor, new OrderRegisterPage<>(page.total(), page.begin(), page.step(),
                page.items().stream().map(item -> item.withVoucherTransactionNos(item.id()==null?List.of():numbers.getOrDefault(item.id(), List.of()))).toList(),
                page.totals(), page.coverage()), OrderRegisterPaymentView::orderId);
    }

    public com.rigour.order.api.v1.model.OrderRegisterModels.MonthlyPerformanceReport monthlyPerformance(
            String monthFrom, String monthTo) {
        CallerIdentity actor = actor(RegisterPage.ORDERS.permission());
        java.time.YearMonth from;
        java.time.YearMonth to;
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        try {
            from = java.time.YearMonth.parse(monthFrom);
            to = java.time.YearMonth.parse(monthTo);
        } catch (RuntimeException e) { throw badRequest("月份格式必须为YYYY-MM"); }
        if (to.isBefore(from) || to.isAfter(java.time.YearMonth.now(zone))
                || java.time.temporal.ChronoUnit.MONTHS.between(from, to) > 23) {
            throw badRequest("请选择不超过24个月且不晚于本月的月份范围");
        }
        Instant generatedAt = Instant.now();
        Instant end = to.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
        var rows = store.monthlyPerformance(actor.tenantId().toString(),
                from.atDay(1).atStartOfDay(zone).toInstant(), end.isAfter(generatedAt) ? generatedAt : end);
        Set<String> codes = new LinkedHashSet<>();
        rows.forEach(row -> { if (row.regionCode() != null && !row.regionCode().isBlank()) codes.add(row.regionCode()); });
        Map<String, String> names = new LinkedHashMap<>();
        if (!codes.isEmpty()) {
            // 导出必须能辨认城市；依赖失败直接提示重试，不生成只有编码的正式报表。
            for (var area : crmAreaDisplayClient.resolve(crmServiceCaller(actor.tenantId()), codes)) {
                if (area != null && area.areaCode() != null && area.areaName() != null) names.put(area.areaCode(), area.areaName());
            }
        }
        var namedRows = rows.stream().map(row -> new com.rigour.order.api.v1.model.OrderRegisterModels.MonthlyPerformanceRow(
                row.month(), row.regionCode(), row.regionCode() == null ? "未归属城市" : names.getOrDefault(row.regionCode(), row.regionCode()),
                row.employeeCode(), row.employeeName(), row.transactionAmount(), row.receivedAmount(), row.unpaidAmount())).toList();
        return new com.rigour.order.api.v1.model.OrderRegisterModels.MonthlyPerformanceReport(monthFrom, monthTo, generatedAt, namedRows);
    }

    /** 创建人下拉数据源；返回订单真实创建人（来源创建人优先），去空、去重、稳定排序。 */
    public List<String> creators() {
        CallerIdentity actor = actor(RegisterPage.ORDERS.permission());
        return store.creators(actor.tenantId().toString());
    }

    public OrderRegisterPage<NumberMappingView> numberMappings(
            int begin, int step, String state, String internalOrderNo, String dhbOrderNo) {
        CallerIdentity actor = actor(READ_PERMISSION);
        var criteria =
                new NumberMappingCriteria(
                        text(state, 32, "state"),
                        text(internalOrderNo, 80, "internalOrderNo"),
                        text(dhbOrderNo, 128, "dhbOrderNo"));
        return store.numberMappings(
                actor.tenantId().toString(), pageBegin(begin), pageStep(step), criteria);
    }

    public OrderNumberMappingResult mapOrderNumber(
            String connectorId,
            String sourceObjectType,
            String sourceObjectId,
            String internalOrderNo,
            String dhbOrderNo,
            String evidence,
            Integer revision) {
        CallerIdentity actor = action(WRITE_PERMISSION);
        if (!"SERVICE".equals(actor.principalScope()))
            throw new AuthorizationDeniedException("service-caller-required");
        var command =
                new ApplyNumberMapping(
                        text(connectorId, 36, "connectorId"),
                        text(sourceObjectType, 64, "sourceObjectType"),
                        text(sourceObjectId, 128, "sourceObjectId"),
                        text(internalOrderNo, 80, "internalOrderNo"),
                        text(dhbOrderNo, 128, "dhbOrderNo"),
                        text(evidence, 1000, "evidence"),
                        revision);
        if (command.internalOrderNo() == null || command.dhbOrderNo() == null) {
            throw badRequest("旧内部订单号和订货宝单号不能为空");
        }
        if (command.evidence() == null || command.evidence().length() < 5) {
            throw badRequest("请填写至少5字的核对依据");
        }
        return store.applyNumberMapping(
                actor.tenantId().toString(), command, actor.principalId().toString());
    }

    private <T> OrderRegisterPage<T> withRegionNames(
            CallerIdentity actor, OrderRegisterPage<T> page) {
        if (page == null || page.items().isEmpty()) return page;
        Set<String> regionCodes = new LinkedHashSet<>();
        for (T item : page.items()) {
            String code = regionCodeOf(item);
            if (code != null && !code.isBlank()) regionCodes.add(code.strip());
        }
        if (regionCodes.isEmpty()) return page;
        Map<String, String> names = new LinkedHashMap<>();
        try {
            for (CrmCustomerAreaDisplayClient.CustomerAreaDisplay display :
                    crmAreaDisplayClient.resolve(crmServiceCaller(actor.tenantId()), regionCodes)) {
                if (display == null || display.areaCode() == null || display.areaName() == null)
                    continue;
                names.put(display.areaCode().strip(), display.areaName().strip());
            }
        } catch (RuntimeException ignored) {
            // 展示名补齐失败不阻断登记列表；地区编码仍可正常展示与筛选。
        }
        if (names.isEmpty()) return page;
        List<T> items =
                page.items().stream().map(item -> withRegionName(item, names)).toList();
        return new OrderRegisterPage<>(
                page.total(), page.begin(), page.step(), items, page.totals(), page.coverage());
    }

    @SuppressWarnings("unchecked")
    private static <T> T withRegionName(T item, Map<String, String> names) {
        String code = regionCodeOf(item);
        String name = code == null ? null : names.get(code.strip());
        if (name == null || name.isBlank()) return item;
        if (item instanceof OrderRegisterOrderView v) {
            return (T)
                    new OrderRegisterOrderView(
                            v.id(), v.orderNo(), v.legacyOrderNo(), v.sourceSystemCode(),
                            v.sourceOrderNo(), v.dhbOrderNo(), v.orderNumberState(), v.customerId(), v.customerCode(),
                            v.customerName(), v.regionCode(), name, v.ownerEmployeeCode(),
                            v.ownerEmployeeName(), v.departmentId(), v.departmentName(),
                            v.orderStatusCode(), v.paymentStatusCode(), v.dataQualityStatusCode(),
                            v.invoiceStatusCode(), v.invoiceStatusName(), v.originalAmount(),
                            v.payableAmount(), v.paidAmount(), v.unpaidAmount(), v.checkedAmount(),
                            v.orderDate(), v.shipmentTime(), v.createdBy(), v.createdTime(),
                            v.updatedBy(), v.updatedTime(), v.syncedBy(), v.syncedAt(), v.revision(), v.paymentTime(), v.paymentOwnerNames(), v.syncReview(), v.paymentContributions(), v.settlement());
        }
        if (item instanceof OrderRegisterLineView v) {
            return (T)
                    new OrderRegisterLineView(
                            v.id(), v.orderId(), v.lineNo(), v.sourceLineId(), v.productId(),
                            v.productVariantId(), v.productCode(), v.skuCode(), v.productName(),
                            v.specification(), v.unitCode(), v.quantity(), v.unitPrice(),
                            v.lineAmount(), v.orderAmount(), v.discountAmount(), v.discountRate(), v.receivedAmount(), v.orderNo(), v.sourceOrderNo(),
                            v.dhbOrderNo(), v.customerId(),
                            v.customerCode(), v.customerName(), v.regionCode(), name,
                            v.ownerEmployeeCode(),
                            v.ownerEmployeeName(), v.departmentId(), v.departmentName(),
                            v.orderStatusCode(), v.paymentStatusCode(), v.orderDate(), v.revision(),
                            v.createdBy(), v.createdTime(), v.updatedBy(), v.updatedTime(),
                            v.syncedBy(), v.syncedAt(), v.paymentTime(), v.paymentOwnerNames(), v.paymentContributions());
        }
        if (item instanceof OrderRegisterPaymentView v) {
            return (T)
                    new OrderRegisterPaymentView(
                            v.id(), v.paymentNo(), v.sourceRecordId(), v.orderId(), v.orderNo(), v.dhbOrderNo(),
                            v.customerId(), v.customerCode(), v.customerName(), v.regionCode(), name,
                            v.ownerEmployeeCode(), v.ownerEmployeeName(), v.departmentId(),
                            v.departmentName(), v.orderDate(), v.orderAmount(), v.paidAmount(),
                            v.paymentStatusCode(), v.paymentTime(), v.transactionNo(),
                            v.attachments(), v.attachmentViews(), v.createdBy(), v.createdTime(),
                            v.updatedBy(),
                            v.updatedTime(), v.syncedBy(), v.syncedAt(), v.checkedBy(),
                            v.checkedAt(), v.revision(), v.allocatedPaymentAmount(), v.productAllocations(),
                        v.voucherTransactionNos(), v.paymentOwner(), v.syncReview(), v.reversedAmount(), v.settlement());
        }
        return item;
    }

    private <T> OrderRegisterPage<T> withInvoiceStatuses(CallerIdentity actor, OrderRegisterPage<T> page) {
        if (page == null || page.items().isEmpty()) return page;
        Set<Long> orderIds = new LinkedHashSet<>();
        for (T item : page.items()) {
            if (item instanceof OrderRegisterOrderView view && view.id() != null) orderIds.add(view.id());
        }
        if (orderIds.isEmpty()) return page;
        Map<Long, String> statuses;
        try {
            statuses = invoiceStore.statusesByOrderIds(actor.tenantId().toString(), orderIds);
        } catch (RuntimeException exception) {
            log.warn(
                    "开票状态批量回填失败，列表仍可展示其他字段 tenantId={} errorType={}",
                    actor.tenantId(),
                    exception.getClass().getSimpleName());
            return page;
        }
        if (statuses.isEmpty()) return page;
        List<T> items = page.items().stream().map(item -> withInvoiceStatus(item, statuses)).toList();
        return new OrderRegisterPage<>(
                page.total(), page.begin(), page.step(), items, page.totals(), page.coverage());
    }

    @SuppressWarnings("unchecked")
    private static <T> T withInvoiceStatus(T item, Map<Long, String> statuses) {
        if (!(item instanceof OrderRegisterOrderView v) || v.id() == null) return item;
        String status = statuses.get(v.id());
        if (status == null) return item;
        return (T)
                new OrderRegisterOrderView(
                        v.id(), v.orderNo(), v.legacyOrderNo(), v.sourceSystemCode(),
                        v.sourceOrderNo(), v.dhbOrderNo(), v.orderNumberState(), v.customerId(), v.customerCode(),
                        v.customerName(), v.regionCode(), v.regionName(), v.ownerEmployeeCode(),
                        v.ownerEmployeeName(), v.departmentId(), v.departmentName(),
                        v.orderStatusCode(), v.paymentStatusCode(), v.dataQualityStatusCode(), status,
                        OrderInvoiceStatus.displayNameOf(status), v.originalAmount(),
                        v.payableAmount(), v.paidAmount(), v.unpaidAmount(), v.checkedAmount(),
                        v.orderDate(), v.shipmentTime(), v.createdBy(), v.createdTime(),
                        v.updatedBy(), v.updatedTime(), v.syncedBy(), v.syncedAt(), v.revision(), v.paymentTime(), v.paymentOwnerNames(), v.syncReview(), v.paymentContributions(), v.settlement());
    }

    private static CallerIdentity hrServiceCaller(UUID tenantId) {
        return new CallerIdentity(
                "SERVICE",
                SERVICE_PRINCIPAL_ID,
                tenantId,
                null,
                null,
                UUID.randomUUID(),
                0,
                0,
                0,
                Set.of(),
                HR_EMPLOYEE_READ_PERMISSIONS);
    }

    /**
     * 只用组织树展开筛选范围，归属由台账历史证据决定。
     * HR 不可用时抛依赖错误，避免把“查不到”当成“没有数据”。
     */
    private Set<Long> departmentScopeIds(
            CallerIdentity actor, Long departmentId, Boolean includeSubDepartments) {
        Long departmentKey = optionalId(departmentId, "departmentId无效");
        if (departmentKey == null) return null;
        try {
            Set<Long> scope = hrEmployeeDisplayClient.departmentIdsInScope(
                    hrServiceCaller(actor.tenantId()), departmentKey, includeSubDepartments);
            log.info(
                    "部门筛选解析完成 tenantId={} departmentId={} includeSubDepartments={} departmentCount={}",
                    actor.tenantId(),
                    departmentKey,
                    includeSubDepartments,
                    scope.size());
            return scope;
        } catch (RuntimeException exception) {
            log.warn(
                    "部门筛选解析部门范围失败 tenantId={} departmentId={} errorType={}",
                    actor.tenantId(),
                    departmentKey,
                    exception.getClass().getSimpleName());
            throw new BusinessException(
                    ErrorCode.SERVICE_UNAVAILABLE, "部门范围暂时无法解析，请稍后重试", List.of());
        }
    }

    private static String regionCodeOf(Object item) {
        if (item instanceof OrderRegisterOrderView v) return v.regionCode();
        if (item instanceof OrderRegisterLineView v) return v.regionCode();
        if (item instanceof OrderRegisterPaymentView v) return v.regionCode();
        return null;
    }

    /** 给回款列表行签发凭证短时预览地址；签名不可用或失败时保持原始对象键。 */
    private OrderRegisterPage<OrderRegisterPaymentView> withAttachmentViews(
            CallerIdentity actor, OrderRegisterPage<OrderRegisterPaymentView> page) {
        if (page == null || page.items().isEmpty()) return page;
        String tenantId = actor.tenantId().toString();
        List<OrderRegisterPaymentView> items =
                page.items().stream()
                        .map(item -> item.attachments().isEmpty() ? item : withAttachmentViews(tenantId, item))
                        .toList();
        return new OrderRegisterPage<>(
                page.total(), page.begin(), page.step(), items, page.totals(), page.coverage());
    }

    private OrderRegisterPaymentView withAttachmentViews(String tenantId, OrderRegisterPaymentView item) {
        List<FundDocumentAttachmentView> views = new ArrayList<>();
        for (String key : new LinkedHashSet<>(item.attachments())) {
            String objectKey = plainAttachmentKey(key);
            if (objectKey == null) continue;
            views.add(
                    new FundDocumentAttachmentView(
                            objectKey,
                            attachmentFileName(objectKey),
                            temporaryFundAttachmentUrl(tenantId, objectKey)));
        }
        if (views.isEmpty()) return item;
        return new OrderRegisterPaymentView(
                item.id(), item.paymentNo(), item.sourceRecordId(), item.orderId(), item.orderNo(),
                item.dhbOrderNo(), item.customerId(), item.customerCode(), item.customerName(), item.regionCode(),
                item.regionName(), item.ownerEmployeeCode(), item.ownerEmployeeName(),
                item.departmentId(), item.departmentName(), item.orderDate(), item.orderAmount(),
                item.paidAmount(), item.paymentStatusCode(), item.paymentTime(), item.transactionNo(),
                item.attachments(), views, item.createdBy(), item.createdTime(), item.updatedBy(),
                item.updatedTime(), item.syncedBy(), item.syncedAt(), item.checkedBy(),
                item.checkedAt(), item.revision(), item.allocatedPaymentAmount(), item.productAllocations(),
                        item.voucherTransactionNos(), item.paymentOwner(), item.syncReview(), item.reversedAmount(), item.settlement());
    }

    private String temporaryFundAttachmentUrl(String tenantId, String objectKey) {
        if (!objectKey.startsWith(tenantId + "/")) return null;
        try {
            return fundAttachmentUrlResolver.temporaryUrl(tenantId, objectKey);
        } catch (RuntimeException exception) {
            log.debug(
                    "回款凭证临时URL生成失败 tenantId={} objectKey={} errorType={}",
                    tenantId,
                    objectKey.length() <= 96 ? objectKey : objectKey.substring(0, 96) + "...",
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private static String plainAttachmentKey(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.strip();
        if (normalized.startsWith("http://")
                || normalized.startsWith("https://")
                || normalized.startsWith("file:")) {
            return null;
        }
        return normalized;
    }

    private static String attachmentFileName(String objectKey) {
        String value = objectKey == null ? "" : objectKey.strip();
        int query = value.indexOf('?');
        if (query >= 0) value = value.substring(0, query);
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        return slash >= 0 && slash < value.length() - 1 ? value.substring(slash + 1) : value;
    }

    private static CallerIdentity actor(String permission) {
        CallerIdentity caller = AuthorizationContext.requireCurrent();
        if (caller.tenantId() == null) throw new AuthorizationDeniedException("tenant-caller");
        AuthorizationContext.requirePermission(permission);
        return caller;
    }

    private static CallerIdentity action(String permission) {

        return actor(permission);
    }

    private static CallerIdentity crmServiceCaller(UUID tenantId) {
        return new CallerIdentity(
                "SERVICE",
                SERVICE_PRINCIPAL_ID,
                tenantId,
                null,
                null,
                UUID.randomUUID(),
                0,
                0,
                0,
                Set.of("ORDER_CENTER"),
                CRM_CUSTOMER_READ_PERMISSIONS);
    }

    private static int pageBegin(int value) {
        if (value < 0) throw badRequest("begin必须大于等于0");
        return value;
    }

    private static int pageStep(int value) {
        if (value < 1 || value > 200) throw badRequest("step必须在1到200之间");
        return value;
    }

    private static Long optionalId(Long id, String message) {
        if (id == null) return null;
        if (id < 1) throw badRequest(message);
        return id;
    }

    private static String text(String value, int max, String name) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.strip();
        if (normalized.length() > max) throw badRequest(name + "长度不能超过" + max);
        return normalized;
    }

    private static void requireRange(Instant from, Instant to, String message) {
        if (from != null && to != null && !from.isBefore(to)) throw badRequest(message);
    }

    private static BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message, List.of());
    }

    private static String settlementMethod(String input) {
        String code = text(input, 32, "settlementMethodCode");
        if (code != null && !Set.of("RECEIPT", "REFUND", "RETURN", "ADJUSTMENT", "REVIEW").contains(code)) {
            throw badRequest("结清方式无效");
        }
        return code;
    }
}
