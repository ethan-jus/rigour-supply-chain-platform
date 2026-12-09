package com.rigour.order.api.v1.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 整单付清核算事实。orderDate 为上海业务日期，orderAtUtc 为原订单时间（UTC）。 */
public record OrderPayrollLineView(
        String lineId,
        String orderId,
        String orderNo,
        String employeeCode,
        String cityCode,
        Long departmentId,
        Long productId,
        Long productVariantId,
        String productName,
        String unitCode,
        LocalDate orderDate,
        BigDecimal quantity,
        BigDecimal lineAmount,
        BigDecimal orderLineTotal,
        BigDecimal orderAmount,
        BigDecimal paidAmount,
        LocalDate fullyPaidDate,
        BigDecimal refundedAmount,
        LocalDate lastRefundDate,
        String qualityStatus,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDateTime orderAtUtc) {
    public OrderPayrollLineView(String lineId, String orderId, String orderNo, String employeeCode, String cityCode,
            Long departmentId, Long productId, Long productVariantId, String productName, String unitCode,
            LocalDate orderDate, BigDecimal quantity, BigDecimal lineAmount, BigDecimal orderLineTotal,
            BigDecimal orderAmount, BigDecimal paidAmount, LocalDate fullyPaidDate, BigDecimal refundedAmount,
            LocalDate lastRefundDate, String qualityStatus) {
        this(lineId, orderId, orderNo, employeeCode, cityCode, departmentId, productId, productVariantId, productName,
                unitCode, orderDate, quantity, lineAmount, orderLineTotal, orderAmount, paidAmount, fullyPaidDate,
                refundedAmount, lastRefundDate, qualityStatus, null);
    }

    public OrderPayrollLineView withoutOrderAtUtc() {
        if (orderAtUtc == null) return this;
        return new OrderPayrollLineView(lineId, orderId, orderNo, employeeCode, cityCode, departmentId, productId,
                productVariantId, productName, unitCode, orderDate, quantity, lineAmount, orderLineTotal, orderAmount,
                paidAmount, fullyPaidDate, refundedAmount, lastRefundDate, qualityStatus);
    }
}
