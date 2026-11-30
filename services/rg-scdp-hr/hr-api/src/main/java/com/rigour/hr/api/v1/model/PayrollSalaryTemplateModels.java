package com.rigour.hr.api.v1.model;

import java.math.BigDecimal;
import java.util.List;

public final class PayrollSalaryTemplateModels {
    private PayrollSalaryTemplateModels() {}

    public record Template(
            String id,
            Long departmentId,
            String name,
            String role,
            int version,
            PayrollSchemeBaseSalary baseSalary,
            BigDecimal performanceBase,
            PayrollProrationPolicy proration) {}

    public record SaveCommand(
            Long departmentId,
            String name,
            String role,
            PayrollSchemeBaseSalary baseSalary,
            BigDecimal performanceBase,
            PayrollProrationPolicy proration,
            String previousId) {}

    public record PreviewCommand(String month) {}

    public record Preview(List<Row> rows) {}

    public record Row(
            String employeeCode,
            String employeeName,
            Status status,
            String message,
            String currentVersionId,
            PayrollSchemeBaseSalary currentBaseSalary,
            BigDecimal currentPerformanceBase) {}

    public enum Status {
        CREATE,
        UPDATE,
        BLOCKED
    }

    public record Selection(String employeeCode, String expectedVersionId) {}

    public record ApplyCommand(String month, String requestId, List<Selection> selections) {}

    public record ApplyResult(int created, int updated) {}
}
