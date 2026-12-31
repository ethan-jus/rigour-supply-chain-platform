package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.StoreReminders.*;
import com.rigour.merchant.application.service.StoreReminderService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/crm/stores/reminders")
public class StoreReminderController {
    private final StoreReminderService service;
    public StoreReminderController(StoreReminderService service) { this.service = service; }

    @GetMapping("/summary")
    public ResponseEntity<ApiResponse<Summary>> summary() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.summary()));
    }
    @GetMapping
    public ResponseEntity<ApiResponse<Page>> page(@RequestParam String kind,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.page(kind, cursor, size)));
    }
    @PostMapping("/{storeId}/contact-records")
    public ApiResponse<Receipt> recordContact(@PathVariable String storeId, @RequestBody RecordContact command) {
        return ApiResponse.success(service.recordContact(storeId, command));
    }
}
