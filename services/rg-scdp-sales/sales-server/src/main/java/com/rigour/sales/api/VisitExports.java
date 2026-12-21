package com.rigour.sales.api;

import com.rigour.sales.application.service.FieldworkReportService.ExportQuery;
import com.rigour.sales.application.service.VisitWorkbook;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.export.*;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/sales/management/exports")
public class VisitExports extends ExportEndpoints {
    private final VisitWorkbook workbook;

    public VisitExports(VisitWorkbook workbook) {
        this.workbook = workbook;
    }

    @PostMapping("/visits")
    public ApiResponse<ExportJobs.Status> create(@ModelAttribute ExportQuery query) {
        boolean images = Boolean.TRUE.equals(query.images());
        return ApiResponse.success(
                jobs.submit(
                        images ? "拜访记录（含门头照）.zip" : "拜访记录.xlsx",
                        query,
                        images,
                        () -> workbook.access(query),
                        (progress, out) -> workbook.generate(query, progress, out)));
    }
}
