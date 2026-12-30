package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.merchant.application.service.SourceLinkService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class SourceLinkController {
    private final SourceLinkService service;
    public SourceLinkController(SourceLinkService service) { this.service = service; }

    @GetMapping(DIRECTORY)
    public ResponseEntity<Directory> directory() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.directory());
    }

    @GetMapping("/api/v1/crm/matches/source-links/capabilities")
    public ResponseEntity<ApiResponse<SourceLinkService.Capabilities>> capabilities() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.capabilities()));
    }

    @PostMapping("/api/v1/crm/matches/source-links/generate")
    public ApiResponse<Integer> generate() {
        return ApiResponse.success(service.generate());
    }

    @PostMapping("/api/v1/crm/matches/source-links/preview")
    public ApiResponse<Map<String,Preview>> preview(@RequestBody List<UUID> ids) {
        return ApiResponse.success(service.previews(ids));
    }

    @PostMapping("/api/v1/crm/matches/source-links/approve")
    public ApiResponse<Boolean> approve(@RequestBody Decision command) {
        service.decide(command, false);
        return ApiResponse.success(true);
    }

    @PostMapping("/api/v1/crm/matches/source-links/revoke")
    public ApiResponse<Boolean> revoke(@RequestBody Decision command) {
        service.decide(command, true);
        return ApiResponse.success(true);
    }

    public record Lookup(String customerCode, String sourceCode, List<String> customerIds) {}
    @PostMapping("/api/v1/crm/matches/source-links/lookup")
    public ApiResponse<List<Target>> lookup(@RequestBody Lookup query) {
        return ApiResponse.success(service.lookup(query.customerCode(), query.sourceCode(), query.customerIds()));
    }
}
