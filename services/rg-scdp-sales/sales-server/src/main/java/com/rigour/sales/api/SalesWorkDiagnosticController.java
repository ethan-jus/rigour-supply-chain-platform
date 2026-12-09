package com.rigour.sales.api;

import com.rigour.sales.api.v1.SalesWorkDiagnosticApi;
import com.rigour.sales.application.service.SalesWorkDiagnosticService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class SalesWorkDiagnosticController implements SalesWorkDiagnosticApi {
    private final SalesWorkDiagnosticService diagnostics;

    public SalesWorkDiagnosticController(SalesWorkDiagnosticService diagnostics) {
        this.diagnostics = diagnostics;
    }

    @Override
    public ApiResponse<Receipt> submit(Batch batch) {
        return ApiResponse.success(diagnostics.submit(batch));
    }
}
