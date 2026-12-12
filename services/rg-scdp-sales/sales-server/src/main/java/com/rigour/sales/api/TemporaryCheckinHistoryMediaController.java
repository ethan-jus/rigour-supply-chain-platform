package com.rigour.sales.api;

import com.rigour.sales.application.service.SalesManagementScope;
import com.rigour.sales.infrastructure.integration.HttpCrmStoreVisitClient;
import com.rigour.sales.infrastructure.storage.CosRecordingFileStorage;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(prefix="sales.recording", name="storage-type", havingValue="cos")
public class TemporaryCheckinHistoryMediaController {
    private final HttpCrmStoreVisitClient crm;
    private final SalesManagementScope scopes;
    private final CosRecordingFileStorage files;
    public TemporaryCheckinHistoryMediaController(HttpCrmStoreVisitClient crm, SalesManagementScope scopes,
                                                 CosRecordingFileStorage files) {
        this.crm = crm;
        this.scopes = scopes;
        this.files = files;
    }

    @GetMapping("/api/v1/sales/management/temporary-checkins/{store}/{visit}/attachments/{attachment}")
    public ResponseEntity<ApiResponse<String>> open(@PathVariable long store, @PathVariable String visit,
            @PathVariable String attachment, @RequestParam String view) {
        var caller = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(caller.principalScope()) || caller.tenantId()==null || caller.userId()==null)
            throw new AuthorizationDeniedException("tenant-user");
        var source = crm.historicalMedia(store,visit,attachment,view);
        String action = switch(source.type()) {
            case "AUDIO" -> "sales:recording:sensitive:play";
            case "PHOTO", "WECHAT" -> "sales:evidence:sensitive:read";
            default -> throw new AuthorizationDeniedException("historical-evidence");
        };
        AuthorizationContext.requirePermission(action);
        if (!scopes.resolve(caller,action).allows(source.employeeCode()))
            throw new AuthorizationDeniedException(action);
        String tenant = caller.tenantId().toString();
        if (!source.objectKey().startsWith(tenant+"/temporary-sales-checkin/"))
            throw new AuthorizationDeniedException("historical-object");
        String url=files.generatePresignedGetUrl(tenant,source.objectKey()).toExternalForm();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(url));
    }
}
