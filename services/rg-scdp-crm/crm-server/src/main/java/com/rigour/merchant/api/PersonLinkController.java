package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.merchant.application.service.PersonLinkService;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.RequestValidationException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class PersonLinkController {
    private final PersonLinkService service;
    public PersonLinkController(PersonLinkService service){this.service=service;}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T result){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(result));
    }
    @PostMapping(PATH)
    public ResponseEntity<ApiResponse<Receipt>> receive(@RequestBody Envelope body){return ok(service.receive(body));}
    @GetMapping("/api/v1/crm/matches/person-candidates")
    public ResponseEntity<ApiResponse<Options>> options(@RequestParam String storeId,@RequestParam String view,
            @RequestParam String source,@RequestParam(required=false) String cursor,@RequestParam(required=false) String identity){
        return ok(service.list(storeId,view,source,cursor,identity));
    }
    @PostMapping("/api/v1/crm/matches/person-decisions")
    public ResponseEntity<ApiResponse<Confirmed>> confirm(@RequestBody Command body){return ok(service.confirm(body));}
    @PostMapping("/api/v1/crm/wecom/contacts/{identity}/bind")
    public ResponseEntity<ApiResponse<Confirmed>> bind(@PathVariable String identity,@RequestBody Command body){
        if(!identity.equals(body.identity()) || !"MINE".equals(body.view()))
            throw new RequestValidationException("请刷新并使用当前候选确认");
        return confirm(body);
    }
}
