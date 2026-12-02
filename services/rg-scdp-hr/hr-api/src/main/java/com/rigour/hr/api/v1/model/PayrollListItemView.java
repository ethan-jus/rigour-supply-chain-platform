package com.rigour.hr.api.v1.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** List-only payroll facts. The detail and export contracts retain the full saved snapshot. */
public record PayrollListItemView(
        String id, String month, String employeeCode, String employeeName,
        Long departmentId, String departmentName, String cityName, String statusCode,
        int revision, Instant updatedTime, String createdBy, String createdByName, Instant createdTime,
        String payrollRole, BigDecimal actualPaid, boolean hasPayments, String paymentBlockReason,
        Calculation calculation) {
    public record Calculation(
            BigDecimal baseSalary, BigDecimal performance, BigDecimal commission, BigDecimal allowance,
            BigDecimal deduction, BigDecimal grossPay, BigDecimal netPay, BigDecimal correctionAmount,
            List<String> issues) {
        public Calculation {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }

    public PayrollListItemView withPaymentBlockReason(String reason) {
        return new PayrollListItemView(id, month, employeeCode, employeeName, departmentId,
                departmentName, cityName, statusCode, revision, updatedTime, createdBy, createdByName,
                createdTime, payrollRole, actualPaid, hasPayments, reason, calculation);
    }
}
