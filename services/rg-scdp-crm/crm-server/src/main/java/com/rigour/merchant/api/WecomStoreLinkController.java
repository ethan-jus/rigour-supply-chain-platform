package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.WecomStoreLink.*;
import com.rigour.merchant.application.service.WecomStoreLinkService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/crm/wecom/store-links")
public class WecomStoreLinkController {
    private final WecomStoreLinkService service;
    public WecomStoreLinkController(WecomStoreLinkService service){this.service=service;}

    @GetMapping("/capability")
    public ApiResponse<Capability> capability(){return ApiResponse.success(service.capability());}

    @PostMapping("/preview")
    public ApiResponse<Preview> preview(@RequestBody Target target){return ApiResponse.success(service.preview(target));}

    @PostMapping
    public ApiResponse<Receipt> submit(@RequestBody Submit command){return ApiResponse.success(service.submit(command));}

    @GetMapping
    public ApiResponse<Requests> requests(@RequestParam(defaultValue="false") boolean review,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="20") int size,
            @RequestParam(required=false) String identityId){
        return ApiResponse.success(service.requests(review,cursor,size,identityId));
    }

    @GetMapping("/{id}/review")
    public ApiResponse<Preview> review(@PathVariable String id){return ApiResponse.success(service.review(id));}

    @PostMapping("/{id}/decision")
    public ApiResponse<Receipt> decide(@PathVariable String id,@RequestBody Decision command){
        return ApiResponse.success(service.decide(id,command));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<Receipt> cancel(@PathVariable String id){return ApiResponse.success(service.cancel(id));}
}
