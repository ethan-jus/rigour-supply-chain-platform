package com.rigour.integration.api.controller;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.integration.application.service.wecom.PersonLinkCheck;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class PersonLinkCheckController {
    private final PersonLinkCheck service;
    public PersonLinkCheckController(PersonLinkCheck service){this.service=service;}
    @PostMapping(CHECK)
    public ResponseEntity<ApiResponse<Receipt>> check(@RequestBody Envelope body){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.verify(body)));
    }
}
