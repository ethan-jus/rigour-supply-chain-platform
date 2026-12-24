package com.rigour.sales.api;
import com.rigour.sales.application.service.StoreVisitCaptureService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;
@RestController
public class StoreVisitCaptureController {
    private final StoreVisitCaptureService service;
    public StoreVisitCaptureController(StoreVisitCaptureService service){this.service=service;}
    @GetMapping("/api/v1/sales/me/visits/{capture}/fieldwork") public ApiResponse<com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted> fieldwork(@PathVariable java.util.UUID capture){
        // Sales history permission alone cannot establish an active store relationship.
        // Email-capable clients read reception via the CRM store endpoint.
        var result = service.readFieldwork(capture);
        return ApiResponse.success(result == null ? null : result.project(false));
    }
    @PostMapping("/api/v1/sales/work/store-visits") public ApiResponse<StoreVisitCaptureService.Created> create(@RequestBody StoreVisitCaptureService.Command c){return ApiResponse.success(service.create(c));}
}
