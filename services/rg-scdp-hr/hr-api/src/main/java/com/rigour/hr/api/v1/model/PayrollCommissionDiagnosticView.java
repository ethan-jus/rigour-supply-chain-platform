package com.rigour.hr.api.v1.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** Evidence for the exact lookup used to evaluate a commission or explain a pending order. */
public record PayrollCommissionDiagnosticView(
        String originalSellerCode,
        String recipientEmployeeCode,
        String closingPayerCode,
        Long departmentId,
        String departmentSource,
        LocalDate orderDate,
        LocalDate fullyPaidDate,
        LocalDate ruleDate,
        String ruleVersionId,
        Integer ruleVersion,
        String ruleCode,
        String skuCode,
        String issueCode,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDateTime orderAtUtc) {
    public PayrollCommissionDiagnosticView(String originalSellerCode, String recipientEmployeeCode,
            String closingPayerCode, Long departmentId, String departmentSource, LocalDate orderDate,
            LocalDate fullyPaidDate, LocalDate ruleDate, String ruleVersionId, Integer ruleVersion,
            String ruleCode, String skuCode, String issueCode) {
        this(originalSellerCode, recipientEmployeeCode, closingPayerCode, departmentId, departmentSource, orderDate,
                fullyPaidDate, ruleDate, ruleVersionId, ruleVersion, ruleCode, skuCode, issueCode, null);
    }
}
