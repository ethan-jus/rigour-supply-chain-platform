package com.rigour.integration.api.controller;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import static com.rigour.integration.api.v1.model.WecomScope.*;
import com.rigour.integration.application.service.wecom.EmployeeScopeService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;

@RestController
public class EmployeeScopeController {
    private static final String ROOT="/api/v1/integration/wecom/employee-scope";
    private final EmployeeScopeService service;
    public EmployeeScopeController(EmployeeScopeService service){this.service=service;}
    @GetMapping(ROOT+"/domains")
    public ApiResponse<List<Choice>> domains(){return ApiResponse.success(service.choices());}
    @GetMapping(ROOT)
    public ResponseEntity<ApiResponse<Report>> report(@RequestParam String scopeId,
            @RequestParam(defaultValue="ALL") String filter,@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int size){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.report(scopeId,filter,page,size)));
    }
    @PostMapping(ROOT+"/checks")
    public ApiResponse<Result> check(@RequestBody Check c){return ApiResponse.success(service.check(c));}
    @PostMapping(ROOT+"/bindings")
    public ApiResponse<Result> bind(@RequestBody Confirm c){return ApiResponse.success(service.bind(c));}
    @PostMapping(RESOLVE)
    public ApiResponse<Decision> resolve(@RequestBody Request q){return ApiResponse.success(service.resolve(q));}
}
