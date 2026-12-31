package com.rigour.order.api.controller;

import com.rigour.order.api.v1.OrderRegisterApi;
import com.rigour.order.api.v1.model.OrderRegisterModels.NumberMappingView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderNumberMappingCommand;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderNumberMappingResult;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterLineView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterOrderView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPage;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPaymentView;
import com.rigour.order.api.v1.model.OrderRegisterModels.PaymentCheckCommand;
import com.rigour.order.application.service.sales.OrderRegisterService;
import com.rigour.order.application.service.sales.RegisterPage;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** 订货宝订单登记 HTTP 边界；只读查询与订单号映射入口。 */
@RestController
public class OrderRegisterController implements OrderRegisterApi {
    private static final int EXPORT_PAGE_STEP = 200;

    private final OrderRegisterService service;

    private final com.rigour.order.application.port.out.OrderStatusDictionary dictionaries;

    public OrderRegisterController(OrderRegisterService service,
            com.rigour.order.application.port.out.OrderStatusDictionary dictionaries) {
        this.service = service;
        this.dictionaries = dictionaries;
    }

    private java.util.Map<String, String> statusLabels(String code) {
        return dictionaries.labels(com.rigour.shared.context.AuthorizationContext.requireCurrent().tenantId().toString(), code);
    }

    @Override
    public ApiResponse<OrderRegisterPage<OrderRegisterOrderView>> orders(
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
        return ApiResponse.success(
                service.orders(
                        begin,
                        step,
                        orderNo,
                        customerId,
                        customerName,
                        customerCode,
                        regionCode,
                        ownerEmployeeCode,
                        departmentId,
                        includeSubDepartments,
                        orderDateFrom,
                        orderDateTo,
                        orderStatusCode,
                        paymentStatusCode,
                        hasUnpaid,
                        invoiceStatusCode,
                        dhbLinked, dhbOrderNo, hasDiscount, sortBy, sortDirection, createdBy, paymentTimeFrom, paymentTimeTo, settledFrom, settledTo, settlementMethodCode, paymentOwnerEmployeeCode, storeId));
    }

    @Override
    public ApiResponse<OrderRegisterPage<OrderRegisterLineView>> lines(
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
        return ApiResponse.success(
                service.lines(
                        begin,
                        step,
                        orderNo,
                        customerId,
                        customerName,
                        customerCode,
                        regionCode,
                        ownerEmployeeCode,
                        departmentId,
                        includeSubDepartments,
                        orderDateFrom,
                        orderDateTo,
                        orderStatusCode,
                        productKeyword,
                        productCode,
                        productIds, paymentStatusCode, hasDiscount, sortBy, sortDirection, productVariantId, productVariantIds, paymentTimeFrom, paymentTimeTo, paymentOwnerEmployeeCode));
    }

    @Override
    public ApiResponse<OrderRegisterPage<OrderRegisterPaymentView>> payments(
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
            String receiptStatusCode,
            String confirmationStatusCode,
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
        return ApiResponse.success(
                service.payments(
                        begin,
                        step,
                        orderNo,
                        customerId,
                        customerName,
                        customerCode,
                        regionCode,
                        ownerEmployeeCode,
                        departmentId,
                        includeSubDepartments,
                        orderDateFrom,
                        orderDateTo,
                        orderStatusCode,
                        paymentNo,
                        transactionNo,
                        PaymentStatusFilter.resolve(paymentStatusCode, receiptStatusCode, confirmationStatusCode),
                        paymentTimeFrom,
                        paymentTimeTo, settledFrom, settledTo, settlementMethodCode,
                        sortBy,
                        sortDirection, createdBy, productIds, productVariantId, productVariantIds));
    }

    @Override
    public ApiResponse<com.rigour.order.api.v1.model.OrderRegisterModels.MonthlyPerformanceReport> monthlyPerformance(
            String monthFrom, String monthTo) {
        requireExport("order:monthly-performance:export");
        return ApiResponse.success(RegisterPage.duringExport("order:monthly-performance:export",
                () -> service.monthlyPerformance(monthFrom, monthTo)));
    }

    @Override
    public ApiResponse<OrderRegisterPaymentView> checkPayment(Long id, PaymentCheckCommand command) {
        return ApiResponse.success(service.checkPayment(id, command));
    }

    @Override
    public ApiResponse<List<String>> creators() {
        return ApiResponse.success(service.creators());
    }

    @Override
    public ApiResponse<OrderNumberMappingResult> mapOrderNumber(
            OrderNumberMappingCommand command) {
        return ApiResponse.success(
                service.mapOrderNumber(
                        command.connectorId(),
                        command.sourceObjectType(),
                        command.sourceObjectId(),
                        command.internalOrderNo(),
                        command.dhbOrderNo(),
                        command.evidence(),
                        command.revision()));
    }

    @Override
    public ApiResponse<OrderRegisterPage<NumberMappingView>> numberMappings(
            int begin,
            int step,
            String state,
            String internalOrderNo,
            String dhbOrderNo) {
        return ApiResponse.success(
                service.numberMappings(begin, step, state, internalOrderNo, dhbOrderNo));
    }

    @Override
    public ResponseEntity<byte[]> exportOrders(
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
            String dhbOrderNo,
            Boolean hasDiscount, String sortBy, String sortDirection, String createdBy, Instant paymentTimeFrom, Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode, String paymentOwnerEmployeeCode, Long storeId) {
        requireExport("order:export");
        return RegisterCsv.small(
                "orders.csv",
                csv ->
                        writeOrders(
                                csv,
                                orderNo,
                                customerId,
                                customerName,
                                customerCode,
                                regionCode,
                                ownerEmployeeCode,
                                departmentId,
                                includeSubDepartments,
                                orderDateFrom,
                                orderDateTo,
                                orderStatusCode,
                                paymentStatusCode,
                                hasUnpaid,
                                invoiceStatusCode,
                                null,
                                dhbOrderNo,
                                hasDiscount,
                                sortBy,
                                sortDirection,
                                createdBy,
                                paymentTimeFrom,
                                paymentTimeTo, settledFrom, settledTo, settlementMethodCode,
                                paymentOwnerEmployeeCode, storeId));
    }

    void writeOrders(
            RegisterCsv csv,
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
            Boolean hasDiscount,
            String sortBy,
            String sortDirection,
            String createdBy,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode,
            String paymentOwnerEmployeeCode, Long storeId) {
        var settlementLabels = statusLabels("ORDER_SETTLEMENT_METHOD");
        var orderLabels = statusLabels("SALES_ORDER_STATUS");
        var collectionLabels = statusLabels("ORDER_COLLECTION_STATUS");
        csv.start(
                new String[] {
                    "订单号", "旧内部订单号", "来源系统", "来源单号", "客户编码", "客户名称", "归属地区", "所属业务员", "回款人", "部门",
                    "订单状态", "收款状态", "订货金额", "订单金额", "优惠额", "优惠率", "收款金额", "收款日期", "结清时间", "结清方式", "业绩所属月份", "待收金额", "已确认金额",
                    "下单时间", "创建人", "创建时间", "修改人", "修改时间", "同步人", "同步时间"
                });
        for (int offset = 0; ; offset += EXPORT_PAGE_STEP) {
            int start = offset;
            var page =
                    RegisterPage.duringExport(
                            "order:export",
                            () ->
                                    service.orders(
                                            start,
                                            EXPORT_PAGE_STEP,
                                            orderNo,
                                            customerId,
                                            customerName,
                                            customerCode,
                                            regionCode,
                                            ownerEmployeeCode,
                                            departmentId,
                                            includeSubDepartments,
                                            orderDateFrom,
                                            orderDateTo,
                                            orderStatusCode,
                                            paymentStatusCode,
                                            hasUnpaid,
                                            invoiceStatusCode,
                                            dhbLinked,
                                            dhbOrderNo,
                                            hasDiscount,
                                            sortBy,
                                            sortDirection,
                                            createdBy,
                                            paymentTimeFrom,
                                            paymentTimeTo, settledFrom, settledTo, settlementMethodCode,
                                            paymentOwnerEmployeeCode, storeId));
            csv.page(
                    page,
                    start,
                    r ->
                            List.of(
                                    str(r.orderNo()),
                                    str(r.legacyOrderNo()),
                                    str(r.sourceSystemCode()),
                                    str(r.sourceOrderNo()),
                                    str(r.customerCode()),
                                    str(r.customerName()),
                                    str(r.regionName() == null ? r.regionCode() : r.regionName()),
                                    str(
                                            r.ownerEmployeeName() == null
                                                    ? r.ownerEmployeeCode()
                                                    : r.ownerEmployeeName()),
                                    String.join("、", r.paymentOwnerNames()),
                                    str(r.departmentName()),
                                    orderLabels.getOrDefault(
                                            str(r.orderStatusCode()), str(r.orderStatusCode())),
                                    collectionLabels.getOrDefault(
                                            str(r.paymentStatusCode()), str(r.paymentStatusCode())),
                                    r.originalAmount() == null
                                            ? ""
                                            : r.originalAmount().toPlainString(),
                                    dec(r.payableAmount()),
                                    r.discountAmount() == null
                                            ? ""
                                            : r.discountAmount().toPlainString(),
                                    r.discountRate() == null
                                            ? ""
                                            : r.discountRate()
                                                            .movePointRight(2)
                                                            .setScale(
                                                                    2,
                                                                    java.math.RoundingMode.HALF_UP)
                                                    + "%",
                                    dec(r.paidAmount()),
                                    r.paymentTime() == null
                                            ? ""
                                            : r.paymentTime()
                                                    .atZone(ZoneId.of("Asia/Shanghai"))
                                                    .toLocalDate()
                                                    .toString(),
                                    settlementTime(r.settlement()),
                                    r.settlement() == null ? "" : settlementLabels.getOrDefault(r.settlement().methodCode(), r.settlement().method()),
                                    r.settlement() == null ? "" : r.settlement().performanceMonth(),
                                    dec(r.unpaidAmount()),
                                    dec(r.checkedAmount()),
                                    time(r.orderDate()),
                                    str(r.createdBy()),
                                    time(r.createdTime()),
                                    str(r.updatedBy()),
                                    time(r.updatedTime()),
                                    str(r.syncedBy()),
                                    time(r.syncedAt())));
            if (offset + EXPORT_PAGE_STEP >= page.total()) break;
        }
    }

    @Override
    public ResponseEntity<byte[]> exportLines(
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
            Instant paymentTimeTo,
            String paymentOwnerEmployeeCode) {
        requireExport("order:line:export");
        return RegisterCsv.small(
                "lines.csv",
                csv ->
                        writeLines(
                                csv,
                                orderNo,
                                customerId,
                                customerName,
                                customerCode,
                                regionCode,
                                ownerEmployeeCode,
                                departmentId,
                                includeSubDepartments,
                                orderDateFrom,
                                orderDateTo,
                                orderStatusCode,
                                productKeyword,
                                productCode,
                                productIds,
                                paymentStatusCode,
                                hasDiscount,
                                sortBy,
                                sortDirection,
                                productVariantId,
                                productVariantIds,
                                paymentTimeFrom,
                                paymentTimeTo,
                                paymentOwnerEmployeeCode));
    }

    void writeLines(
            RegisterCsv csv,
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
            Instant paymentTimeTo,
            String paymentOwnerEmployeeCode) {
        var collectionLabels = statusLabels("ORDER_COLLECTION_STATUS");
        csv.start(
                new String[] {
                    "订单号",
                    "来源明细号",
                    "客户名称",
                    "归属地区",
                    "所属业务员",
                    "回款人",
                    "商品编码",
                    "商品名称",
                    "规格",
                    "单位",
                    "数量",
                    "单价",
                    "订货金额",
                    "订单金额（分摊后）",
                    "优惠额（分摊后）",
                    "优惠率",
                    "收款状态",
                    "收款日期",
                    "下单时间"
                });
        for (int offset = 0; ; offset += EXPORT_PAGE_STEP) {
            int start = offset;
            var page =
                    RegisterPage.duringExport(
                            "order:line:export",
                            () ->
                                    service.lines(
                                            start,
                                            EXPORT_PAGE_STEP,
                                            orderNo,
                                            customerId,
                                            customerName,
                                            customerCode,
                                            regionCode,
                                            ownerEmployeeCode,
                                            departmentId,
                                            includeSubDepartments,
                                            orderDateFrom,
                                            orderDateTo,
                                            orderStatusCode,
                                            productKeyword,
                                            productCode,
                                            productIds,
                                            paymentStatusCode,
                                            hasDiscount,
                                            sortBy,
                                            sortDirection,
                                            productVariantId,
                                            productVariantIds,
                                            paymentTimeFrom,
                                            paymentTimeTo,
                                            paymentOwnerEmployeeCode));
            csv.page(
                    page,
                    start,
                    r ->
                            List.of(
                                    str(r.orderNo()),
                                    str(r.sourceLineId()),
                                    str(r.customerName()),
                                    str(r.regionName() == null ? r.regionCode() : r.regionName()),
                                    str(
                                            r.ownerEmployeeName() == null
                                                    ? r.ownerEmployeeCode()
                                                    : r.ownerEmployeeName()),
                                    String.join("、", r.paymentOwnerNames()),
                                    str(r.productCode()),
                                    str(r.productName()),
                                    str(r.specification()),
                                    str(r.unitCode()),
                                    dec(r.quantity()),
                                    dec(r.unitPrice()),
                                    dec(r.lineAmount()),
                                    dec(r.orderAmount()),
                                    dec(r.discountAmount()),
                                    r.discountRate() == null
                                            ? ""
                                            : r.discountRate()
                                                            .multiply(BigDecimal.valueOf(100))
                                                            .setScale(
                                                                    2,
                                                                    java.math.RoundingMode.HALF_UP)
                                                            .toPlainString()
                                                    + "%",
                                    collectionLabels.getOrDefault(
                                            str(r.paymentStatusCode()), str(r.paymentStatusCode())),
                                    r.paymentTime() == null
                                            ? ""
                                            : r.paymentTime()
                                                    .atZone(ZoneId.of("Asia/Shanghai"))
                                                    .toLocalDate()
                                                    .toString(),
                                    time(r.orderDate())));
            if (offset + EXPORT_PAGE_STEP >= page.total()) break;
        }
    }

    @Override
    public ResponseEntity<byte[]> exportPayments(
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
            String receiptStatusCode,
            String confirmationStatusCode,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode,
            String createdBy,
            List<Long> productIds,
            String sortBy,
            String sortDirection,
            Long productVariantId,
            List<Long> productVariantIds) {
        requireExport("order:payment:export");
        return RegisterCsv.small(
                "payments.csv",
                csv ->
                        writePayments(
                                csv,
                                orderNo,
                                customerId,
                                customerName,
                                customerCode,
                                regionCode,
                                ownerEmployeeCode,
                                departmentId,
                                includeSubDepartments,
                                orderDateFrom,
                                orderDateTo,
                                orderStatusCode,
                                paymentNo,
                                transactionNo,
                                paymentStatusCode,
                                receiptStatusCode,
                                confirmationStatusCode,
                                paymentTimeFrom,
                                paymentTimeTo, settledFrom, settledTo, settlementMethodCode,
                                createdBy,
                                productIds,
                                sortBy,
                                sortDirection,
                                productVariantId,
                                productVariantIds));
    }

    void writePayments(
            RegisterCsv csv,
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
            String receiptStatusCode,
            String confirmationStatusCode,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode,
            String createdBy,
            List<Long> productIds,
            String sortBy,
            String sortDirection,
            Long productVariantId,
            List<Long> productVariantIds) {
        var settlementLabels = statusLabels("ORDER_SETTLEMENT_METHOD");
        var receiptLabels = statusLabels("PAYMENT_RECEIPT_STATUS");
        var confirmationLabels = statusLabels("PAYMENT_CONFIRMATION_STATUS");
        var headers =
                new ArrayList<>(
                        List.of(
                                "收款编码", "来源付款编码", "订单号", "客户名称", "归属地区", "业务员", "回款人", "归属状态",
                                "归属依据", "订单金额", "收款金额", "回款状态", "财务确认", "收款时间", "结清时间", "结清方式", "业绩所属月份", "交易单号", "财务确认人",
                                "财务确认时间"));
        if (productIds != null) headers.add("筛选商品分摊金额");
        csv.start(headers.toArray(String[]::new));
        for (int offset = 0; ; offset += EXPORT_PAGE_STEP) {
            int start = offset;
            var page =
                    RegisterPage.duringExport(
                            "order:payment:export",
                            () ->
                                    service.payments(
                                            start,
                                            EXPORT_PAGE_STEP,
                                            orderNo,
                                            customerId,
                                            customerName,
                                            customerCode,
                                            regionCode,
                                            ownerEmployeeCode,
                                            departmentId,
                                            includeSubDepartments,
                                            orderDateFrom,
                                            orderDateTo,
                                            orderStatusCode,
                                            paymentNo,
                                            transactionNo,
                                            PaymentStatusFilter.resolve(
                                                    paymentStatusCode,
                                                    receiptStatusCode,
                                                    confirmationStatusCode),
                                            paymentTimeFrom,
                                            paymentTimeTo, settledFrom, settledTo, settlementMethodCode,
                                            sortBy,
                                            sortDirection,
                                            createdBy,
                                            productIds,
                                            productVariantId,
                                            productVariantIds));
            csv.page(
                    page,
                    start,
                    r -> {
                        List<String> values =
                                new ArrayList<>(
                                        List.of(
                                                str(r.paymentNo()),
                                                str(r.sourceRecordId()),
                                                str(r.orderNo()),
                                                str(r.customerName()),
                                                str(
                                                        r.regionName() == null
                                                                ? r.regionCode()
                                                                : r.regionName()),
                                                str(
                                                        r.ownerEmployeeName() == null
                                                                ? r.ownerEmployeeCode()
                                                                : r.ownerEmployeeName()),
                                                r.paymentOwner() == null
                                                                || !"CONFIRMED"
                                                                        .equals(
                                                                                r.paymentOwner()
                                                                                        .status())
                                                        ? "待确认"
                                                        : str(
                                                                r.paymentOwner().employeeName()
                                                                                == null
                                                                        ? r.paymentOwner()
                                                                                .employeeCode()
                                                                        : r.paymentOwner()
                                                                                .employeeName()),
                                                r.paymentOwner() == null
                                                                || !"CONFIRMED"
                                                                        .equals(
                                                                                r.paymentOwner()
                                                                                        .status())
                                                        ? "待确认"
                                                        : "已确认",
                                                r.paymentOwner() == null
                                                        ? ""
                                                        : str(r.paymentOwner().evidence()),
                                                dec(r.orderAmount()),
                                                dec(r.paidAmount()),
                                                receiptLabels.getOrDefault(
                                                        str(r.receiptStatusCode()),
                                                        str(r.receiptStatusCode())),
                                                confirmationLabels.getOrDefault(
                                                        str(r.confirmationStatusCode()),
                                                        str(r.confirmationStatusCode())),
                                                time(r.paymentTime()),
                                                settlementTime(r.settlement()),
                                                r.settlement() == null ? "" : settlementLabels.getOrDefault(r.settlement().methodCode(), r.settlement().method()),
                                                r.settlement() == null ? "" : r.settlement().performanceMonth(),
                                                str(r.transactionNo()),
                                                str(r.checkedBy()),
                                                time(r.checkedAt())));
                        if (productIds != null)
                            values.add(
                                    r.allocatedPaymentAmount() == null
                                            ? "无法分摊"
                                            : dec(r.allocatedPaymentAmount()));
                        return values;
                    });
            if (offset + EXPORT_PAGE_STEP >= page.total()) break;
        }
    }

    private static void requireExport(String permission) {
        if (SupplyAuthorizationContext.current().map(SupplyAuthorizationContext::active).orElse(false)) {
            AuthorizationContext.requirePermission(permission);
        }
    }

    void snapshot(Runnable run) {
        service.exportSnapshot(run);
    }

    private static String str(String value) {
        return value == null ? "" : value;
    }

    private static String dec(java.math.BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }

    private static final java.time.format.DateTimeFormatter SETTLED_TIME =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private static String settlementTime(com.rigour.order.api.v1.model.OrderRegisterModels.Settlement value) {
        return value == null ? "" : SETTLED_TIME.format(value.settledAt());
    }

    private static String time(Instant value) {
        return value == null ? "" : value.toString();
    }
}
