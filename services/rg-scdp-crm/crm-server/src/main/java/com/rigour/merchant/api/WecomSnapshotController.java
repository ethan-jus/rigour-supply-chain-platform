package com.rigour.merchant.api;

import com.rigour.integration.api.v1.model.WecomSnapshot;
import com.rigour.merchant.application.service.WecomSnapshotService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;

@RestController
public class WecomSnapshotController {
    private final WecomSnapshotService service;
    public WecomSnapshotController(WecomSnapshotService service){this.service=service;}
    @PostMapping(WecomSnapshot.PATH+"{op}")
    public ApiResponse<WecomSnapshot.Signed> handle(@PathVariable String op,@RequestBody WecomSnapshot.Call body){
        return ApiResponse.success(service.handle(op,body));
    }
}
