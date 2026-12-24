package com.rigour.merchant.api;

import com.rigour.integration.api.v1.model.WecomDelivery.Notice;
import com.rigour.merchant.api.v1.model.WecomModels.Snapshot;
import com.rigour.merchant.application.service.WecomDeliveryService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/crm/wecom")
public class WecomProjectionController {
    private final WecomDeliveryService service;
    public WecomProjectionController(WecomDeliveryService service){this.service=service;}
    @PutMapping("/snapshot") public ApiResponse<Void> snapshot(@RequestBody Snapshot c){
        service.legacy(c);return ApiResponse.success(null);
    }
    @PutMapping("/snapshot/v2") public ApiResponse<Void> versioned(@RequestBody WecomDeliveryService.Versioned c){
        service.snapshot(c);return ApiResponse.success(null);
    }
    @PostMapping("/scope-fence") public ApiResponse<Notice> fence(@RequestBody Notice c){
        service.receive(c);return ApiResponse.success(c);
    }
}
