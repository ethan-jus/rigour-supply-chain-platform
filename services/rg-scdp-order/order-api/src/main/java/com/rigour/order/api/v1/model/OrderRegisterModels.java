package com.rigour.order.api.v1.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 订单登记读取契约：订单、明细、收款三个列表共用统一的归属筛选和金额口径。
 * 时间字段为业务时间；同步审计与来源审计分离，缺少历史事件时不把未知余额填成 0。
 */
public final class OrderRegisterModels {
    private OrderRegisterModels() {
    }

    public record LinkedStore(String storeId, String storeName) {}

    /** 登记列表统一分页包装；totals 来自当前筛选命中的全部记录，不是当前页。 */
    public record OrderRegisterPage<T>(
            long total,
            int begin,
            int step,
            List<T> items,
            Map<String, BigDecimal> totals,
            HistoryCoverage coverage,
            Map<String, LinkedStore> stores) {
        public OrderRegisterPage(long total,int begin,int step,List<T> items,
                                 Map<String,BigDecimal> totals,HistoryCoverage coverage) {
            this(total,begin,step,items,totals,coverage,Map.of());
        }
        public OrderRegisterPage {
            stores = stores == null ? Map.of() : Map.copyOf(stores);
            items = items == null ? List.of() : List.copyOf(items);
            totals = totals == null ? Map.of() : Map.copyOf(totals);
        }
    }

    /** 历史覆盖说明；historyComplete=false 时不得把结果解读为“确认没有历史欠款/回款”。 */
    public record HistoryCoverage(
            boolean historyComplete,
            Instant coverageFrom,
            String message,
            long missingCount) {
        public static HistoryCoverage covered() {
            return new HistoryCoverage(true, null, null, 0);
        }

        public static HistoryCoverage incomplete(Instant coverageFrom, String message, long missingCount) {
            return new HistoryCoverage(false, coverageFrom, message, missingCount);
        }
    }

    /** 整单有效回款的逐笔贡献，不重复分摊到商品行。 */
    public record PaymentContribution(String ownerName, BigDecimal amount, Instant paymentTime,
                                      String departmentName, String basis, BigDecimal reversedAmount) {}

    private static List<String> names(List<PaymentContribution> contributions) {
        return contributions.stream().map(PaymentContribution::ownerName).distinct().sorted().toList();
    }

    /** 与薪酬共用的整单首次结清事实，未结清时整个字段为空。 */
    public record Settlement(Instant settledAt, String method, String methodCode) {
        @com.fasterxml.jackson.annotation.JsonProperty(value = "performanceMonth", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String performanceMonth() {
            return java.time.YearMonth.from(settledAt.atZone(java.time.ZoneId.of("Asia/Shanghai"))).toString();
        }
    }

    /** 订单列表行；归属地区/业务员/部门为历史证据或订单自身冻结值。 */
    public record OrderRegisterOrderView(
            Long id,
            String orderNo,
            String legacyOrderNo,
            String sourceSystemCode,
            String sourceOrderNo,
            /** 订货宝关联单号：来源为订货宝时取来源单号，其余来源按订单号映射解析。 */
            String dhbOrderNo,
            String orderNumberState,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            String orderStatusCode,
            String paymentStatusCode,
            /** 数据完善状态；草稿且 NEEDS_REVIEW 的历史来源单在列表展示为“待完善”。 */
            String dataQualityStatusCode,
            String invoiceStatusCode,
            String invoiceStatusName,
            BigDecimal originalAmount,
            BigDecimal payableAmount,
            BigDecimal paidAmount,
            BigDecimal unpaidAmount,
            BigDecimal checkedAmount,
            Instant orderDate,
            Instant shipmentTime,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            Integer revision,
            Instant paymentTime,
            /** 有效回款的归属快照姓名；多人去重，未知归属显示待补齐。 */
            List<String> paymentOwnerNames, SyncReview syncReview, List<PaymentContribution> paymentContributions, Settlement settlement) {
        public OrderRegisterOrderView {
            paymentContributions = paymentContributions == null ? List.of() : List.copyOf(paymentContributions);
            if (!paymentContributions.isEmpty()) paymentOwnerNames = names(paymentContributions);
        }
        public OrderRegisterOrderView(
            Long id,
            String orderNo,
            String legacyOrderNo,
            String sourceSystemCode,
            String sourceOrderNo,

            String dhbOrderNo,
            String orderNumberState,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            String orderStatusCode,
            String paymentStatusCode,

            String dataQualityStatusCode,
            String invoiceStatusCode,
            String invoiceStatusName,
            BigDecimal originalAmount,
            BigDecimal payableAmount,
            BigDecimal paidAmount,
            BigDecimal unpaidAmount,
            BigDecimal checkedAmount,
            Instant orderDate,
            Instant shipmentTime,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            Integer revision,
            Instant paymentTime,

            List<String> paymentOwnerNames) {
            this(id, orderNo, legacyOrderNo, sourceSystemCode, sourceOrderNo, dhbOrderNo, orderNumberState, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderStatusCode, paymentStatusCode, dataQualityStatusCode, invoiceStatusCode, invoiceStatusName, originalAmount, payableAmount, paidAmount, unpaidAmount, checkedAmount, orderDate, shipmentTime, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, revision, paymentTime, paymentOwnerNames, null, List.of(), null);
        }

        @com.fasterxml.jackson.annotation.JsonProperty("discountAmount")
        public BigDecimal discountAmount() {
            return originalAmount == null || payableAmount == null ? null : originalAmount.subtract(payableAmount);
        }

        @com.fasterxml.jackson.annotation.JsonProperty("discountRate")
        public BigDecimal discountRate() {
            return discountAmount() == null || originalAmount.signum() == 0 ? null
                    : discountAmount().divide(originalAmount, 8, java.math.RoundingMode.HALF_UP);
        }
    }

    /** 订单明细行；整单字段来自订单头，金额按明细行聚合，不跨单位求和。 */
    public record OrderRegisterLineView(
            Long id,
            Long orderId,
            Integer lineNo,
            String sourceLineId,
            Long productId,
            Long productVariantId,
            String productCode,
            String skuCode,
            String productName,
            String specification,
            String unitCode,
            BigDecimal quantity,
            BigDecimal unitPrice,
            BigDecimal lineAmount,
            /** 整单实际应收按订货金额比例分摊；优惠额为明细订货金额减分摊应收。 */
            BigDecimal orderAmount,
            BigDecimal discountAmount,
            BigDecimal discountRate,
            /** 分摊收款金额：按明细订货金额占整单的比例分摊账本已收金额，累计差额处理分币尾差。 */
            BigDecimal receivedAmount,
            String orderNo,
            /** 来源系统单号；页面与订单列表口径一致，便于按来源核对。 */
            String sourceOrderNo,
            /** 订货宝关联单号（订单级）。 */
            String dhbOrderNo,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            String orderStatusCode,
            String paymentStatusCode,
            Instant orderDate,
            Integer revision,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            /** 最近一次有效收款时间，未收款或无有效记录时为空。 */
            Instant paymentTime,
            /** 有效回款的归属快照姓名；多人去重，未知归属显示待补齐。 */
            List<String> paymentOwnerNames, List<PaymentContribution> paymentContributions) {
        public OrderRegisterLineView {
            paymentContributions = paymentContributions == null ? List.of() : List.copyOf(paymentContributions);
            if (!paymentContributions.isEmpty()) paymentOwnerNames = names(paymentContributions);
        }
    }

    /** 收款列表行；一行是一笔关联订单的收款记录，订单金额只做关联参考。 */
    public record OrderRegisterPaymentView(
        @com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Long id,
            String paymentNo,
            String sourceRecordId,
            Long orderId,
            String orderNo,
            /** 订货宝关联单号（订单级）。 */
            String dhbOrderNo,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            Instant orderDate,
            BigDecimal orderAmount,
            BigDecimal paidAmount,
            String paymentStatusCode,
            Instant paymentTime,
            String transactionNo,
            List<String> attachments,
            List<FundDocumentAttachmentView> attachmentViews,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            String checkedBy,
            Instant checkedAt,
            Integer revision,
            BigDecimal allocatedPaymentAmount,
            List<PaymentProductAllocation> productAllocations,
            List<String> voucherTransactionNos, PaymentOwner paymentOwner, SyncReview syncReview, BigDecimal reversedAmount, Settlement settlement) {
        public OrderRegisterPaymentView(
         Long id,
            String paymentNo,
            String sourceRecordId,
            Long orderId,
            String orderNo,

            String dhbOrderNo,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            Instant orderDate,
            BigDecimal orderAmount,
            BigDecimal paidAmount,
            String paymentStatusCode,
            Instant paymentTime,
            String transactionNo,
            List<String> attachments,
            List<FundDocumentAttachmentView> attachmentViews,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            String checkedBy,
            Instant checkedAt,
            Integer revision,
            BigDecimal allocatedPaymentAmount,
            List<PaymentProductAllocation> productAllocations,
            List<String> voucherTransactionNos, PaymentOwner paymentOwner) {
            this(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision, allocatedPaymentAmount, productAllocations, voucherTransactionNos, paymentOwner, null, null, null);
        }

            public OrderRegisterPaymentView(
            @com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Long id,
            String paymentNo,
            String sourceRecordId,
            Long orderId,
            String orderNo,
            /** 订货宝关联单号（订单级）。 */
            String dhbOrderNo,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            Instant orderDate,
            BigDecimal orderAmount,
            BigDecimal paidAmount,
            String paymentStatusCode,
            Instant paymentTime,
            String transactionNo,
            List<String> attachments,
            List<FundDocumentAttachmentView> attachmentViews,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            String checkedBy,
            Instant checkedAt,
            Integer revision,
            BigDecimal allocatedPaymentAmount,
            List<PaymentProductAllocation> productAllocations,
            List<String> voucherTransactionNos) {
            this(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision, allocatedPaymentAmount, productAllocations, voucherTransactionNos, null);
        }
        @com.fasterxml.jackson.annotation.JsonProperty
        public String receiptStatusCode() {
            return "CHECKED".equals(paymentStatusCode) ? "RECEIVED" : paymentStatusCode;
        }
        @com.fasterxml.jackson.annotation.JsonProperty
        public String confirmationStatusCode() {
            return "CHECKED".equals(paymentStatusCode) ? "CONFIRMED"
                    : "RECEIVED".equals(paymentStatusCode) ? "UNCONFIRMED" : null;
        }

        public OrderRegisterPaymentView(
            Long id,
            String paymentNo,
            String sourceRecordId,
            Long orderId,
            String orderNo,
            /** 订货宝关联单号（订单级）。 */
            String dhbOrderNo,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            Instant orderDate,
            BigDecimal orderAmount,
            BigDecimal paidAmount,
            String paymentStatusCode,
            Instant paymentTime,
            String transactionNo,
            List<String> attachments,
            List<FundDocumentAttachmentView> attachmentViews,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            String checkedBy,
            Instant checkedAt,
            Integer revision,
            BigDecimal allocatedPaymentAmount,
            List<PaymentProductAllocation> productAllocations) {
            this(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision, allocatedPaymentAmount, productAllocations, List.of());
        }
        public OrderRegisterPaymentView withVoucherTransactionNos(List<String> numbers) {
            return new OrderRegisterPaymentView(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision, allocatedPaymentAmount, productAllocations, numbers, paymentOwner, syncReview, reversedAmount, settlement);
        }

        public OrderRegisterPaymentView(
            Long id,
            String paymentNo,
            String sourceRecordId,
            Long orderId,
            String orderNo,
            String dhbOrderNo,
            Long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String regionName,
            String ownerEmployeeCode,
            String ownerEmployeeName,
            Long departmentId,
            String departmentName,
            Instant orderDate,
            BigDecimal orderAmount,
            BigDecimal paidAmount,
            String paymentStatusCode,
            Instant paymentTime,
            String transactionNo,
            List<String> attachments,
            List<FundDocumentAttachmentView> attachmentViews,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime,
            String syncedBy,
            Instant syncedAt,
            String checkedBy,
            Instant checkedAt,
            Integer revision) {
            this(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode,
                    customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId,
                    departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime,
                    transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime,
                    syncedBy, syncedAt, checkedBy, checkedAt, revision, null, List.of());
        }

        public OrderRegisterPaymentView withAllocation(BigDecimal amount, List<PaymentProductAllocation> lines) {
            return new OrderRegisterPaymentView(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo,
                    customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode,
                    ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount,
                    paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy,
                    createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision,
                    amount, lines, voucherTransactionNos, paymentOwner, syncReview, reversedAmount, settlement);
        }
        public OrderRegisterPaymentView withPaymentOwner(PaymentOwner value) {
            return new OrderRegisterPaymentView(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision, allocatedPaymentAmount, productAllocations, voucherTransactionNos, value, syncReview, reversedAmount, settlement);
        }
        public OrderRegisterPaymentView withReconciliation(SyncReview value, BigDecimal refunded, Settlement settlement) {
            return new OrderRegisterPaymentView(id, paymentNo, sourceRecordId, orderId, orderNo, dhbOrderNo, customerId, customerCode, customerName, regionCode, regionName, ownerEmployeeCode, ownerEmployeeName, departmentId, departmentName, orderDate, orderAmount, paidAmount, paymentStatusCode, paymentTime, transactionNo, attachments, attachmentViews, createdBy, createdTime, updatedBy, updatedTime, syncedBy, syncedAt, checkedBy, checkedAt, revision, allocatedPaymentAmount, productAllocations, voucherTransactionNos, paymentOwner, value, refunded, settlement);
        }
        public OrderRegisterPaymentView {
            voucherTransactionNos = voucherTransactionNos == null ? List.of() : List.copyOf(voucherTransactionNos);
            productAllocations = productAllocations == null ? List.of() : List.copyOf(productAllocations);
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            attachmentViews = attachmentViews == null ? List.of() : List.copyOf(attachmentViews);
        }
    }

    /** 只读展示人工确认依据；普通业务备注本身不授予或解除同步保护。 */
    public record SyncReview(String remark, List<SyncProtection> protections) {
        public SyncReview { protections = protections == null ? List.of() : List.copyOf(protections); }
    }
    public record SyncProtection(String sourceNo, String reason, String operationId,
            String recordedBy, Instant recordedAt) {}

    public record PaymentOwner(String employeeCode, String employeeName, String evidence,
            String departmentName, String regionCode) {
        @com.fasterxml.jackson.annotation.JsonProperty
        public String status() { return employeeCode == null || evidence == null ? "PENDING" : "CONFIRMED"; }
    }

    /** 分析分摊，不代表来源付款单指定了具体商品。 */
    public record PaymentProductAllocation(Long lineId, Long productId, String productCode,
            String productName, Long productVariantId, String skuCode, String specification,
            BigDecimal originalAmount, BigDecimal allocatedAmount, boolean matched) {}

    /** 交易额按下单月份、回款按实际回款月份；未回款为截至月末的累计欠款，当前月截至导出时。 */
    public record MonthlyPerformanceRow(String month, String regionCode, String regionName,
            String employeeCode, String employeeName, BigDecimal transactionAmount,
            BigDecimal receivedAmount, BigDecimal unpaidAmount) {}

    public record MonthlyPerformanceReport(String monthFrom, String monthTo, Instant generatedAt,
            List<MonthlyPerformanceRow> rows) {}

    /** 可靠订单号映射命令；旧内部编号必须精确命中一张订单。 */
    public record OrderNumberMappingCommand(
            String connectorId,
            String sourceObjectType,
            String sourceObjectId,
            String internalOrderNo,
            String dhbOrderNo,
            String evidence,
            Integer revision) {
    }

    /** 订单号映射结果；失败时 state 与 message 说明保留待处理的原因。 */
    public record OrderNumberMappingResult(
            Long mappingId,
            Long orderId,
            String previousOrderNo,
            String orderNo,
            String state,
            String message) {
    }

    /** 订单号映射记录，用于核对旧内部编号到订货宝单号的迁移过程。 */
    public record NumberMappingView(
            Long id,
            String connectorId,
            String sourceSystemCode,
            String sourceObjectType,
            String sourceObjectId,
            String internalOrderNo,
            String dhbOrderNo,
            String state,
            String evidence,
            String createdBy,
            Instant createdTime,
            String updatedBy,
            Instant updatedTime) {
    }

    /** 财务核对命令；交易单号用于凭证验重与对账。 */
    /** 回款核对：交易单号 + 页面版本，版本用于状态流转的乐观锁。 */
    public record PaymentCheckCommand(String transactionNo, Integer revision) {
    }
}
