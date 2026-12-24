package com.rigour.hr.api;

import static com.rigour.hr.api.v1.model.WecomStaff.*;
import com.rigour.hr.infrastructure.persistence.repository.WecomStaffQuery;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(PATH)
public class WecomStaffController {
    private final WecomStaffQuery query;
    public WecomStaffController(WecomStaffQuery query) { this.query=query; }

    static String tenant(String permission) {
        var actor=AuthorizationContext.requireCurrent();
        if (!"SERVICE".equals(actor.principalScope()) || actor.tenantId()==null
                || !actor.principalId().equals(UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8)))
                || !actor.permissions().contains(permission)) throw new AuthorizationDeniedException(permission);
        return actor.tenantId().toString();
    }
    @GetMapping
    public ApiResponse<Page> list(@RequestParam String departmentId,@RequestParam(defaultValue="0") long after,
                                  @RequestParam(required=false) Long version) {
        return ApiResponse.success(query.staff(tenant(READ),departmentId,after,version));
    }
    @PostMapping("/verify-mobiles")
    public ResponseEntity<ApiResponse<Numbers>> verify(@RequestBody Verify command) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(query.numbers(tenant(VERIFY),command)));
    }
}
