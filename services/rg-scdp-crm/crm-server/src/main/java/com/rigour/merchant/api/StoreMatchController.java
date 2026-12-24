package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import com.rigour.merchant.application.service.StoreMatchService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class StoreMatchController {
    private final StoreMatchService service;
    public StoreMatchController(StoreMatchService service){this.service=service;}

    @PostMapping(PATH)
    public ResponseEntity<ApiResponse<Receipt>> run(@RequestBody Submission command){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.run(command)));
    }
    @GetMapping("/api/v1/crm/matches/candidates")
    public ResponseEntity<ApiResponse<Page>> candidates(@RequestParam String city,
            @RequestParam(defaultValue="ALL") String state,@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int size){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.list(city,state,page,size)));
    }
}
