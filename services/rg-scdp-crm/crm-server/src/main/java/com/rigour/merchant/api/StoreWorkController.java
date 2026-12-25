package com.rigour.merchant.api;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.merchant.application.service.StoreWorkService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
@RestController
@RequestMapping("/api/v1/crm/stores/{store}")
public class StoreWorkController {
    @org.springframework.beans.factory.annotation.Value("${crm.contact-email.read-enabled:false}") private boolean readEmail;
    private final StoreWorkService service;
    public StoreWorkController(StoreWorkService service){this.service=service;}
    @org.springframework.beans.factory.annotation.Autowired private com.rigour.merchant.application.service.StoreVisitFieldworkService fieldwork;
    @GetMapping("/fieldwork-profile") public ApiResponse<com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Profile> profile(@PathVariable String store,@RequestParam(defaultValue="MINE") String view){return ApiResponse.success(fieldwork.profile(store,view));}
    @GetMapping("/visits/{visit}/fieldwork") public ApiResponse<com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Form> fieldwork(@PathVariable String store,@PathVariable String visit){return ApiResponse.success(fieldwork.form(store,visit));}
    @PostMapping("/visits/{visit}/fieldwork/validate")
    public ApiResponse<com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted> validateFieldwork(@PathVariable String store,@PathVariable String visit,@RequestBody com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft draft,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(fieldwork.validate(store,visit,draft).project(show));
    }
    @GetMapping("/visits/{visit}/capture") public ApiResponse<com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Context> capture(@PathVariable String store,@PathVariable String visit){return ApiResponse.success(service.capture(store,visit));}
    @GetMapping("/visits/{visit}/evidence-access") public ApiResponse<String> evidenceAccess(@PathVariable String store,@PathVariable String visit){return ApiResponse.success(service.evidenceAccess(store,visit));}
    @PostMapping("/visits") public ApiResponse<Visit> checkIn(@PathVariable String store,@RequestBody CheckIn c){if(c==null || c.captureRef()==null)throw new com.rigour.shared.core.exception.RequestValidationException("请从销售工作台开始门店拜访");
        return ApiResponse.success(service.checkIn(store,c));}
    @PostMapping("/visits/{visit}/submit") public ApiResponse<Visit> submit(@PathVariable String store,@PathVariable String visit,@RequestBody SubmitVisit c){return ApiResponse.success(service.submit(store,visit,c));}
    @PostMapping("/visits/{visit}/cancel") public ApiResponse<Visit> cancel(@PathVariable String store,@PathVariable String visit,@RequestBody CancelVisit c){return ApiResponse.success(service.cancel(store,visit,c));}
    @PostMapping("/visits/{visit}/invalidate") public ApiResponse<Visit> invalidate(@PathVariable String store,@PathVariable String visit,@RequestBody InvalidateVisit c){return ApiResponse.success(service.invalidate(store,visit,c));}
    @PostMapping("/visits/{visit}/review") public ApiResponse<Visit> review(@PathVariable String store,@PathVariable String visit,@RequestBody ReviewVisit c){return ApiResponse.success(service.review(store,visit,c));}
    @GetMapping("/visits") public ResponseEntity<ApiResponse<List<Visit>>> visits(@PathVariable String store,@RequestParam(defaultValue="MINE") String view){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.visits(store,view)));
    }
    @PostMapping("/order-authorization") public ApiResponse<OrderPermit> authorize(@PathVariable String store,@RequestBody OrderAuthorization c){return ApiResponse.success(service.authorize(store,c));}
    @PostMapping("/refresh-protection") public ApiResponse<RefreshResult> refresh(@PathVariable String store){return ApiResponse.success(service.refresh(store));}
}
