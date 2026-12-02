package com.rigour.order.api.v1.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** 薪酬回款业绩使用的整单首次付清事实。城市取订单生效归属，个人业绩仍按结清回款人归属。 */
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
        BigDecimal verifiedPaidAmount) {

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
