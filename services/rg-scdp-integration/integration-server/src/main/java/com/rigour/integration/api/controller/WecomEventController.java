package com.rigour.integration.api.controller;

import com.rigour.integration.application.service.wecom.EventAdmin;
import com.rigour.integration.application.service.wecom.EventStore.*;
import com.rigour.shared.core.api.ApiResponse;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;

@RestController
@RequestMapping("/api/v1/integration/wecom/events")
public class WecomEventController {
    private final EventAdmin admin;
    public WecomEventController(EventAdmin admin){this.admin=admin;}
    @GetMapping("/domains") public ApiResponse<List<EventAdmin.Choice>> choices(){return ApiResponse.success(admin.choices());}
    @GetMapping public ResponseEntity<ApiResponse<Report>> list(@RequestParam String scopeId,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(admin.list(scopeId,page,size)));
    }
    @PostMapping("/{id}/retry") public ApiResponse<Void> retry(@PathVariable UUID id,@RequestBody Action command){
        admin.operate(id,command,false);return ApiResponse.success(null);
    }
    @PostMapping("/{id}/dismiss") public ApiResponse<Void> dismiss(@PathVariable UUID id,@RequestBody Action command){
        admin.operate(id,command,true);return ApiResponse.success(null);
    }
}
