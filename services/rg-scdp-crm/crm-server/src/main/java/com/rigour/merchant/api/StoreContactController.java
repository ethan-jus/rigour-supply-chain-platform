package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.StoreContactModels.*;
import com.rigour.merchant.application.service.StoreContactService;
import com.rigour.shared.core.api.ApiResponse;
import static com.rigour.merchant.api.v1.model.StoreContactModels.project;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/crm/stores/{store}")
public class StoreContactController {
    @org.springframework.beans.factory.annotation.Value("${crm.contact-email.read-enabled:false}") private boolean readEmail;
    @org.springframework.beans.factory.annotation.Value("${crm.contact-email.write-enabled:false}") private boolean writeEmail;
    private final StoreContactService service;
    public StoreContactController(StoreContactService service){this.service=service;}
    @GetMapping("/contacts")
    public ApiResponse<List<Contact>> list(@PathVariable String store,@RequestParam(defaultValue="MINE") String view,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(service.list(store,view).stream().map(row -> project(row,show)).toList());
    }
    @PostMapping("/contacts")
    public ApiResponse<Contact> create(@PathVariable String store,@RequestParam(defaultValue="MINE") String view,@RequestBody Create c,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(project(service.create(store,view,c, show && writeEmail),show));
    }
    @PutMapping("/contacts/{contact}")
    public ApiResponse<Contact> update(@PathVariable String store,@PathVariable String contact,@RequestParam(defaultValue="MINE") String view,@RequestBody Update c,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(project(service.update(store,contact,view,c),show));
    }
    @PostMapping("/contacts/link")
    public ApiResponse<Contact> link(@PathVariable String store,@RequestParam(defaultValue="MINE") String view,@RequestBody Link c,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(project(service.link(store,view,c),show));
    }
    @PostMapping("/contacts/{contact}/methods")
    public ApiResponse<Contact> add(@PathVariable String store,@PathVariable String contact,@RequestParam(defaultValue="MINE") String view,@RequestBody AddMethod c,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(project(service.addMethod(store,contact,view,c, show && writeEmail),show));
    }
    @PutMapping("/contacts/{contact}/methods/{method}/verification")
    public ApiResponse<Contact> verify(@PathVariable String store,@PathVariable String contact,@PathVariable String method,@RequestParam(defaultValue="MINE") String view,@RequestBody VerifyMethod c,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(project(service.verifyMethod(store,contact,method,view,c, show && writeEmail),show));
    }
    @GetMapping("/contacts/{contact}/changes") public ApiResponse<List<Change>> changes(@PathVariable String store,@PathVariable String contact,@RequestParam(defaultValue="MINE") String view){return ApiResponse.success(service.changes(store,contact,view));}
    @GetMapping("/visits/{visit}/contacts")
    public ApiResponse<List<Contact>> reception(@PathVariable String store,@PathVariable String visit,@RequestParam(defaultValue="MINE") String view,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(service.reception(store,visit,view).stream().map(row -> project(row,show)).toList());
    }
    @PutMapping("/visits/{visit}/contacts")
    public ApiResponse<List<Contact>> reception(@PathVariable String store,@PathVariable String visit,@RequestBody Reception c,
            @RequestParam(defaultValue="false") boolean includeEmail) {
        boolean show = includeEmail && readEmail;
        return ApiResponse.success(service.reception(store,visit,c).stream().map(row -> project(row,show)).toList());
    }
}
