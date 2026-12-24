package com.rigour.integration.api.controller;

import com.rigour.integration.application.service.wecom.SnapshotSync;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;

@RestController
public class WecomSnapshotController {
    private final SnapshotSync sync;
    public WecomSnapshotController(SnapshotSync sync){this.sync=sync;}
    @PostMapping("/internal/v1/integration/wecom/snapshot/run")
    public ApiResponse<Boolean> run(@RequestParam String scopeId){return ApiResponse.success(sync.manual(scopeId));}
}
