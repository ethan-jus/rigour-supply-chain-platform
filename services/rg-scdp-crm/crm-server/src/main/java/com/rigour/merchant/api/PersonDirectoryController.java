package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.PersonDirectory.*;
import com.rigour.merchant.application.service.PersonDirectoryService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/crm/people")
public class PersonDirectoryController {
    private final PersonDirectoryService service;
    public PersonDirectoryController(PersonDirectoryService service) { this.service = service; }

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

    @GetMapping("/{contactId}")
    public ResponseEntity<ApiResponse<Page>> detail(@PathVariable String contactId,
            @RequestParam(defaultValue="MINE") String view, @RequestParam(required=false) String cursor,
            @RequestParam(required=false) Integer size) {
        return result(new Query(view,null,null,null,null,null,null,cursor,size), contactId);
    }

    private ResponseEntity<ApiResponse<Page>> result(Query query, String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.read(query,id)));
    }
}
