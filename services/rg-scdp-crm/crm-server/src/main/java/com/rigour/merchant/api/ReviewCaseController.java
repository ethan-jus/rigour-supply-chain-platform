package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.ReviewCase.*;
import com.rigour.merchant.application.service.ReviewCaseService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(PATH)
public class ReviewCaseController {
    private final ReviewCaseService service;
    public ReviewCaseController(ReviewCaseService service){this.service=service;}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T value){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(value));
    }
    @GetMapping
    public ResponseEntity<ApiResponse<Page>> list(@RequestParam String view,@RequestParam(required=false) String storeId,
            @RequestParam(required=false) String city,@RequestParam(defaultValue="ACTIVE") String state,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size){
        return ok(service.list(view,storeId,city,state,page,size));
    }
    @PostMapping("/{id}/decision")
    public ResponseEntity<ApiResponse<List<Result>>> decide(@PathVariable UUID id,@RequestBody Command body){
        return ok(service.decide(id,body));
    }
    @PostMapping("/batch-preview")
    public ResponseEntity<ApiResponse<Preview>> preview(@RequestBody Command body){return ok(service.preview(body));}
    @PostMapping("/batch-decisions")
    public ResponseEntity<ApiResponse<List<Result>>> batch(@RequestBody Command body){return ok(service.decide(null,body));}
    @GetMapping("/export")
    public ResponseEntity<ApiResponse<List<ExportRow>>> export(@RequestParam String view,@RequestParam(required=false) String storeId,
            @RequestParam(required=false) String city,@RequestParam(defaultValue="ALL") String state){
        return ok(service.export(view,storeId,city,state));
    }
}
