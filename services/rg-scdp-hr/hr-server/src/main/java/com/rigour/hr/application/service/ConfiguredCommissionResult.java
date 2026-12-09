package com.rigour.hr.application.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.rigour.hr.api.v1.model.PayrollCommissionDetailView;
import com.rigour.hr.api.v1.model.PayrollCommissionDiagnosticView;
import com.rigour.hr.api.v1.model.PayrollCommissionReviewView.OrderIssue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

record ConfiguredCommissionResult(
        BigDecimal released,
        BigDecimal held,
        List<PayrollCommissionDetailView> details,
        List<String> issues,
        @JsonIgnore Map<LineKey, PayrollCommissionDiagnosticView> diagnostics,
        @JsonIgnore List<OrderIssue> orderIssues) {
    ConfiguredCommissionResult(BigDecimal released, BigDecimal held, List<PayrollCommissionDetailView> details,
                               List<String> issues) {
        this(released, held, details, issues, Map.of(), List.of());
    }

    record LineKey(String sourceLineId, String role) {}

    PayrollCommissionDiagnosticView diagnostic(PayrollCommissionDetailView detail) {
        return diagnostics.get(new LineKey(detail.sourceLineId(), detail.recipientRoleCode()));
    }

    // The calculation fingerprint serializes the original details, not report-only diagnostics.
    List<PayrollCommissionDetailView> detailsWithDiagnostics() {
        return details.stream().map(detail -> {
            var diagnostic = diagnostic(detail);
            if (diagnostic == null || detail.trace() == null) return detail;
            return new PayrollCommissionDetailView(detail.sourceLineId(), detail.recipientRoleCode(),
                    detail.orderNo(), detail.productName(), detail.unitCode(), detail.quantity(), detail.ruleId(),
                    detail.ruleName(), detail.ruleRevision(), detail.accrued(), detail.released(), detail.message(),
                    detail.sourceEmployeeCode(), detail.trace().withDiagnostic(diagnostic));
        }).toList();
    }
}
