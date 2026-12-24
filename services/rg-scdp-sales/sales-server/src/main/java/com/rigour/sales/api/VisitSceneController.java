package com.rigour.sales.api;

import com.rigour.sales.application.service.VisitSceneService;
import com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/sales/visits/{visitId}/wecom-scene")
public class VisitSceneController {
    private final VisitSceneService service;
    public VisitSceneController(VisitSceneService service){this.service=service;}
    public record Create(UUID requestId){}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T value){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(value));
    }
    @GetMapping public ResponseEntity<ApiResponse<Display>> current(@PathVariable UUID visitId){
        return ok(service.display(visitId,Action.CURRENT,null,null));
    }
    @PostMapping public ResponseEntity<ApiResponse<Display>> create(@PathVariable UUID visitId,@RequestBody Create body){
        return ok(service.display(visitId,Action.CREATE,body.requestId(),null));
    }
    @GetMapping("/image") public ResponseEntity<ApiResponse<Display>> image(@PathVariable UUID visitId,@RequestParam UUID scene){
        return ok(service.display(visitId,Action.IMAGE,null,scene));
    }
    @GetMapping("/candidates") public ResponseEntity<ApiResponse<Choices>> list(@PathVariable UUID visitId,
            @RequestParam String source,@RequestParam(required=false) String cursor){
        return ok(service.list(visitId,source,cursor));
    }
    @PostMapping("/selection") public ResponseEntity<ApiResponse<Selected>> select(@PathVariable UUID visitId,@RequestBody Selection cmd){
        return ok(service.select(visitId,cmd));
    }
}
