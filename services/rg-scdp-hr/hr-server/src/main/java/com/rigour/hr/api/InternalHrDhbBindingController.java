package com.rigour.hr.api;

import com.rigour.hr.api.v1.model.DhbEmployeeBindingBatch;
import com.rigour.hr.application.service.HrDhbBindingReviewService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
public final class InternalHrDhbBindingController {
    private final HrDhbBindingReviewService service;
    public InternalHrDhbBindingController(HrDhbBindingReviewService service) { this.service = service; }

    @PostMapping("/internal/v1/hr/employees/dhb-bindings/reconcile")
    public ApiResponse<List<DhbEmployeeBindingBatch.Outcome>> reconcile(
            @RequestBody DhbEmployeeBindingBatch batch) {
        return ApiResponse.success(service.reconcile(batch));
    }
}
