package com.rigour.integration.api.controller;

import com.rigour.integration.application.service.wecom.WecomSceneService;
import com.rigour.integration.application.service.wecom.SceneStore.Summary;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.shared.core.api.ApiResponse;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;

@RestController
public class WecomSceneController {
    private final WecomSceneService service;
    public WecomSceneController(WecomSceneService service){this.service=service;}
    @PostMapping(WecomScene.PATH)
    public ResponseEntity<ApiResponse<WecomScene.Answer>> scene(@RequestBody WecomScene.Encrypted body){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.handle(body)));
    }
    @GetMapping("/api/v1/integration/wecom/scenes")
    public ResponseEntity<ApiResponse<Summary>> report(@RequestParam String scopeId){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.report(scopeId)));
    }
    public record Retry(String scopeId,long revision){}
    @PostMapping("/api/v1/integration/wecom/scenes/{id}/retry")
    public ApiResponse<Void> retry(@PathVariable UUID id,@RequestBody Retry cmd){
        service.retry(cmd.scopeId(),id,cmd.revision());
        return ApiResponse.success(null);
    }
}
