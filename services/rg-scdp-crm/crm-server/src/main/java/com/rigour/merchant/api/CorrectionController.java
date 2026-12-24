package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.application.service.CorrectionService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(PATH)
public class CorrectionController {
    private final CorrectionService service;
    public CorrectionController(CorrectionService service){this.service=service;}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T value){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(value));
    }
    @GetMapping public ResponseEntity<ApiResponse<List<Subject>>> list(@RequestParam String storeId){return ok(service.list(storeId));}
    @PostMapping("/preview") public ResponseEntity<ApiResponse<Preview>> preview(@RequestBody Change c){return ok(service.preview(c));}
    @PostMapping public ResponseEntity<ApiResponse<Result>> commit(@RequestBody Commit c){return ok(service.commit(c));}
    @PostMapping("/replay") public ResponseEntity<ApiResponse<Result>> retry(@RequestBody Replay c){return ok(service.retry(c));}
}
