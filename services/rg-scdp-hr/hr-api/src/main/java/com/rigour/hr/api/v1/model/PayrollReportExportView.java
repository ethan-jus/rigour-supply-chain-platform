package com.rigour.hr.api.v1.model;

import java.util.List;

public record PayrollReportExportView(
        List<PayrollDetailView> records, List<PayrollPerformanceExportView> facts) {}
