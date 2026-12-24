package com.rigour.merchant.api;

import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.merchant.application.service.WecomDeltaService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;

@RestController
public class WecomDeltaController {
    private final WecomDeltaService service;
    public WecomDeltaController(WecomDeltaService service){this.service=service;}
    @PostMapping(WecomDelta.PATH)
    public ApiResponse<WecomDelta.Ack> receive(@RequestBody WecomDelta.Command command){
        return ApiResponse.success(service.accept(command));
    }
}
