package com.rigour.order.api.controller;

import com.rigour.merchant.api.v1.model.SourceLink;
import com.rigour.order.application.service.sales.StoreRehearsalService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class StoreRehearsalController {
    private final StoreRehearsalService service;
    public StoreRehearsalController(StoreRehearsalService service) { this.service = service; }

    @GetMapping(SourceLink.LINKED_DATES)
    public ResponseEntity<SourceLink.OrderSnapshot> orderDates() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.orderDates());
    }

    @GetMapping(SourceLink.HISTORY)
    public ResponseEntity<List<SourceLink.History>> history(
            @RequestParam(required=false) String region, @RequestParam(required=false) String storeId,
            @RequestParam(required=false) String code) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.history(region, storeId, code));
    }

    @GetMapping("/api/v1/orders/store-links/xian/rehearsal")
    public ResponseEntity<ApiResponse<StoreRehearsalService.Report>> report() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.report()));
    }
}
