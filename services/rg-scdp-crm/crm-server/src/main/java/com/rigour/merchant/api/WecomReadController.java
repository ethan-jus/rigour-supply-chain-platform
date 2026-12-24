package com.rigour.merchant.api;

import com.rigour.integration.api.v1.model.WecomRead;
import com.rigour.merchant.api.v1.model.WecomStatus.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.application.service.WecomReadService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class WecomReadController {
    private final WecomReadService service;
    public WecomReadController(WecomReadService service){this.service=service;}
    @PostMapping(WecomRead.PATH)
    public ApiResponse<WecomRead.Ack> renew(@RequestBody WecomRead.Renewal req){
        return ApiResponse.success(service.renew(req));
    }
    @PostMapping("/api/v1/crm/wecom/contact-status")
    public ResponseEntity<ApiResponse<Result>> status(@RequestBody Query q){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.read(q,false)));
    }
    @GetMapping("/api/v1/crm/wecom/contacts/{id}/profile")
    public ResponseEntity<ApiResponse<Result>> profile(@PathVariable String id,@RequestParam String view,
            @RequestParam(required=false) String storeId){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(
                service.read(new Query(view,storeId,List.of(),List.of(id),false),true)));
    }
    @PostMapping(WecomScene.CRM)
    public ResponseEntity<ApiResponse<WecomScene.Page>> candidates(@RequestBody WecomScene.Encrypted body){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.candidates(body)));
    }
}
