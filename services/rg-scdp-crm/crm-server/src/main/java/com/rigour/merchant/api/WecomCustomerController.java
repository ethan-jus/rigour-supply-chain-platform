package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.WecomCustomer.*;
import com.rigour.merchant.application.service.WecomCustomerService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/crm/wecom/customers")
public class WecomCustomerController {
    private final WecomCustomerService service;
    public WecomCustomerController(WecomCustomerService service) { this.service = service; }

    @PostMapping("/query")
    public ResponseEntity<ApiResponse<Page>> search(@RequestBody Query query) {
        return result(query, null);
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Page>> list(@RequestParam(defaultValue="MINE") String view,
            @RequestParam(required=false) String cursor, @RequestParam(required=false) Integer size,
            @RequestParam(required=false) Integer page) {
        return result(new Query(view,null,null,null,null,null,null,cursor,size,page), null);
    }

    @GetMapping("/{identityId}")
    public ResponseEntity<ApiResponse<Page>> detail(@PathVariable String identityId,
            @RequestParam(defaultValue="MINE") String view, @RequestParam(required=false) String cursor,
            @RequestParam(required=false) Integer size) {
        return result(new Query(view,null,null,"ANY",null,null,null,cursor,size), identityId);
    }

    private ResponseEntity<ApiResponse<Page>> result(Query query, String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.read(query,id)));
    }
}
