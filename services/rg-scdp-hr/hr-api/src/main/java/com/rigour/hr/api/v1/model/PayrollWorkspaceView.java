package com.rigour.hr.api.v1.model;

import java.util.List;

/** Summary covers the entire filter. Pagination only applies to items. */
public record PayrollWorkspaceView(
        long total, int begin, int step, List<PayrollListItemView> items, PayrollSummaryView summary) {}
