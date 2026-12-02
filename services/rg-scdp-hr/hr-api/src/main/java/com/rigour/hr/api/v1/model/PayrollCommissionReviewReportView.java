package com.rigour.hr.api.v1.model;

import java.util.List;

public record PayrollCommissionReviewReportView(
        List<PayrollDetailView> records, List<PayrollCommissionReviewView> facts) {}
