package com.rigour.sales.api;

import com.rigour.sales.api.v1.model.SalesFieldworkEvidenceModels.*;
import com.rigour.sales.application.service.SalesFieldworkEvidenceService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
public class SalesFieldworkEvidenceController {
    private final SalesFieldworkEvidenceService service;
    public SalesFieldworkEvidenceController(SalesFieldworkEvidenceService service) {this.service=service;}
    @GetMapping("/api/v1/sales/management/profiles/{profile}/work-days/{day}/devices")
    public ApiResponse<DeviceEvidence> devices(@PathVariable UUID profile,@PathVariable UUID day) {return ApiResponse.success(service.devices(profile,day));}
    @GetMapping("/api/v1/sales/management/profiles/{profile}/device-history")
    public ApiResponse<DeviceEvidence> deviceHistory(@PathVariable UUID profile, @RequestParam java.time.LocalDate date) {
        return ApiResponse.success(service.devicesOnDate(profile,date));
    }

    @GetMapping("/api/v1/sales/management/profiles/{profile}/punches/{punch}/device-comparison")
    public ApiResponse<DeviceComparison> comparison(@PathVariable UUID profile,@PathVariable UUID punch) {
        return ApiResponse.success(service.compare(profile,punch));
    }

    @PostMapping("/api/v1/sales/management/profiles/{profile}/punches/{punch}/usual-device")
    public ApiResponse<Void> confirm(@PathVariable UUID profile,@PathVariable UUID punch,@RequestBody ConfirmDevice command) {
        service.confirm(profile,punch,command);
        return ApiResponse.success(null);
    }

    @GetMapping("/api/v1/sales/management/visits/{visit}/history")
    public ApiResponse<VisitHistory> history(@PathVariable UUID visit,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="10") int pageSize,
            @RequestParam(defaultValue="false") boolean throughVisit, @RequestParam(required=false) Boolean fromFieldwork) {
        return ApiResponse.success(service.history(visit,page,pageSize,throughVisit,fromFieldwork != null ? fromFieldwork : !throughVisit));
    }
}
