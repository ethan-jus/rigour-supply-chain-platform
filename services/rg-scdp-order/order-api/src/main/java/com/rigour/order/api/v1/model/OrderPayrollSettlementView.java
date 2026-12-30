package com.rigour.order.api.v1.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 薪酬按首次整单结清日归月，调减后应收金额和整行商品归结清时最后一笔有效收款的回款人。
 * 城市取订单生效归属。末笔回款人依据缺失时仅返回待核定记录，不回退给此前回款人或原销售。
 * bookedEmployeeCode 仅用于核对默认归属订单是否按旧规则考核。
 */
public record OrderPayrollSettlementView(
        String orderId,
        String orderNo,
        String originalEmployeeCode,
        String paymentId,
        String paymentNo,
        String paymentOwnerCode,
        String paymentOwnerName,
        String paymentOwnerEvidence,
        LocalDate fullyPaidDate,
        LocalDate actualCashDate,
        BigDecimal orderAmount,
        BigDecimal refundedAmount,
        String qualityStatus,
        List<ProductLine> lines,
        String orderCityCode,
        LocalDate orderDate,
        Long originalDepartmentId,
        BigDecimal verifiedPaidAmount,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDateTime orderAtUtc,
        @JsonInclude(JsonInclude.Include.NON_NULL) String bookedEmployeeCode,
        @JsonInclude(JsonInclude.Include.NON_NULL) String settlementMethod,
        @JsonInclude(JsonInclude.Include.NON_NULL) String returnNos,
        @JsonInclude(JsonInclude.Include.NON_NULL) String reversalNos,
        @JsonInclude(JsonInclude.Include.NON_NULL) String refundNos) {

    public OrderPayrollSettlementView(String orderId, String orderNo, String originalEmployeeCode,
            String paymentId, String paymentNo, String paymentOwnerCode, String paymentOwnerName,
            String paymentOwnerEvidence, LocalDate fullyPaidDate, LocalDate actualCashDate, BigDecimal orderAmount,
            BigDecimal refundedAmount, String qualityStatus, List<ProductLine> lines, String orderCityCode,
            LocalDate orderDate, Long originalDepartmentId, BigDecimal verifiedPaidAmount, LocalDateTime orderAtUtc,
            String bookedEmployeeCode) {
        this(orderId, orderNo, originalEmployeeCode, paymentId, paymentNo, paymentOwnerCode, paymentOwnerName,
                paymentOwnerEvidence, fullyPaidDate, actualCashDate, orderAmount, refundedAmount, qualityStatus,
                lines, orderCityCode, orderDate, originalDepartmentId, verifiedPaidAmount, orderAtUtc,
                bookedEmployeeCode, null, null, null, null);
    }

    public OrderPayrollSettlementView(String orderId, String orderNo, String originalEmployeeCode,
            String paymentId, String paymentNo, String paymentOwnerCode, String paymentOwnerName,
            String paymentOwnerEvidence, LocalDate fullyPaidDate, LocalDate actualCashDate, BigDecimal orderAmount,
            BigDecimal refundedAmount, String qualityStatus, List<ProductLine> lines, String orderCityCode,
            LocalDate orderDate, Long originalDepartmentId, BigDecimal verifiedPaidAmount, LocalDateTime orderAtUtc) {
        this(orderId, orderNo, originalEmployeeCode, paymentId, paymentNo, paymentOwnerCode, paymentOwnerName,
                paymentOwnerEvidence, fullyPaidDate, actualCashDate, orderAmount, refundedAmount, qualityStatus,
                lines, orderCityCode, orderDate, originalDepartmentId, verifiedPaidAmount, orderAtUtc, null);
    }

    public OrderPayrollSettlementView(String orderId, String orderNo, String originalEmployeeCode,
            String paymentId, String paymentNo, String paymentOwnerCode, String paymentOwnerName,
            String paymentOwnerEvidence, LocalDate fullyPaidDate, LocalDate actualCashDate, BigDecimal orderAmount,
            BigDecimal refundedAmount, String qualityStatus, List<ProductLine> lines, String orderCityCode,
            LocalDate orderDate, Long originalDepartmentId, BigDecimal verifiedPaidAmount) {
        this(orderId, orderNo, originalEmployeeCode, paymentId, paymentNo, paymentOwnerCode, paymentOwnerName,
                paymentOwnerEvidence, fullyPaidDate, actualCashDate, orderAmount, refundedAmount, qualityStatus,
                lines, orderCityCode, orderDate, originalDepartmentId, verifiedPaidAmount, null);
    }

    public OrderPayrollSettlementView forPayrollFingerprint() {
        if (orderAtUtc == null && bookedEmployeeCode == null) return this;
        return new OrderPayrollSettlementView(orderId, orderNo, originalEmployeeCode, paymentId, paymentNo,
                paymentOwnerCode, paymentOwnerName, paymentOwnerEvidence, fullyPaidDate, actualCashDate, orderAmount,
                refundedAmount, qualityStatus, lines, orderCityCode, orderDate, originalDepartmentId, verifiedPaidAmount,
                null, null, settlementMethod, returnNos, reversalNos, refundNos);
    }

    public OrderPayrollSettlementView(
            String orderId,
            String orderNo,
            String originalEmployeeCode,
            String paymentId,
            String paymentNo,
            String paymentOwnerCode,
            String paymentOwnerName,
            String paymentOwnerEvidence,
            LocalDate fullyPaidDate,
            LocalDate actualCashDate,
            BigDecimal orderAmount,
            BigDecimal refundedAmount,
            String qualityStatus,
            List<ProductLine> lines,
            String orderCityCode) {
        this(orderId, orderNo, originalEmployeeCode, paymentId, paymentNo, paymentOwnerCode,
                paymentOwnerName, paymentOwnerEvidence, fullyPaidDate, actualCashDate, orderAmount,
                refundedAmount, qualityStatus, lines, orderCityCode, null, null, null);
    }

    public OrderPayrollSettlementView(
            String orderId,
            String orderNo,
            String originalEmployeeCode,
            String paymentId,
            String paymentNo,
            String paymentOwnerCode,
            String paymentOwnerName,
            String paymentOwnerEvidence,
            LocalDate fullyPaidDate,
            LocalDate actualCashDate,
            BigDecimal orderAmount,
            BigDecimal refundedAmount,
            String qualityStatus,
            List<ProductLine> lines) {
        this(orderId, orderNo, originalEmployeeCode, paymentId, paymentNo, paymentOwnerCode,
                paymentOwnerName, paymentOwnerEvidence, fullyPaidDate, actualCashDate, orderAmount,
                refundedAmount, qualityStatus, lines, null);
    }

    public record ProductLine(
            String lineId,
            Long productId,
            Long productVariantId,
            String productName,
            String unit,
            BigDecimal quantity,
            BigDecimal lineAmount) {}
}
