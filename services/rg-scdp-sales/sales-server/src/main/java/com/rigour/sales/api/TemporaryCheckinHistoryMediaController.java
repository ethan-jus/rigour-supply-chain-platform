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
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.rigour.sales.infrastructure.persistence.JdbcStoreHistoryReader history;
    private final HttpCrmStoreVisitClient crm;
    private final SalesManagementScope scopes;
    private final CosRecordingFileStorage files;
    public TemporaryCheckinHistoryMediaController(HttpCrmStoreVisitClient crm, SalesManagementScope scopes,
                                                 CosRecordingFileStorage files, org.springframework.jdbc.core.JdbcTemplate jdbc, com.rigour.sales.infrastructure.persistence.JdbcStoreHistoryReader history) {
        this.history=history;
        this.jdbc = jdbc;
        this.crm = crm;
        this.scopes = scopes;
        this.files = files;
    }

    public record HistoricalFile(String id, String type) {}
    private record FileRow(String id, String type, String key, String employee) {}
    private java.util.List<FileRow> historicalFiles(java.util.UUID visit) {
        var caller = AuthorizationContext.requireCurrent();
        AuthorizationContext.requirePermission(SalesManagementScope.VISIT_RECORD_READ);
        var access = scopes.resolve(caller, SalesManagementScope.VISIT_RECORD_READ);
        return jdbc.query("""
                SELECT BIN_TO_UUID(e.id), e.evidence_type, e.object_key, v.crm_employee_code
                  FROM sales_visit v JOIN sales_visit_evidence e ON e.tenant_id=v.tenant_id AND e.visit_id=v.id
                 WHERE v.tenant_id=UUID_TO_BIN(?) AND v.id=UUID_TO_BIN(?) AND v.final_reason_code='TEMPORARY_H5' AND e.evidence_status<>'WITHDRAWN'
                 ORDER BY e.evidence_type, e.client_evidence_id, e.id
                """, (r,n)->new FileRow(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),
                caller.tenantId().toString(), visit.toString()).stream().filter(f->access.allows(f.employee())).toList();
    }
    @GetMapping("/api/v1/sales/management/historical-visits/{visit}/files")
    public ApiResponse<java.util.List<HistoricalFile>> files(@PathVariable java.util.UUID visit) {
        return ApiResponse.success(historicalFiles(visit).stream().map(f->new HistoricalFile(f.id(),f.type())).toList());
    }
    @GetMapping("/api/v1/sales/management/historical-visits/{visit}/files/{id}")
    public ResponseEntity<ApiResponse<String>> file(@PathVariable java.util.UUID visit, @PathVariable String id) {
        var file=historicalFiles(visit).stream().filter(f->f.id().equals(id)).findFirst()
                .orElseThrow(()->new AuthorizationDeniedException("historical-evidence"));
        return sign(file.type(),file.employee(),file.key());
    }

    @GetMapping("/api/v1/sales/management/temporary-checkins/{store}/{visit}/attachments/{attachment}")
    public ResponseEntity<ApiResponse<String>> open(@PathVariable long store, @PathVariable String visit,
            @PathVariable String attachment, @RequestParam String view) {
        var caller = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(caller.principalScope()) || caller.tenantId()==null || caller.userId()==null)
            throw new AuthorizationDeniedException("tenant-user");
        crm.requireStoreHistory(store,view);
        var source = history.media(caller.tenantId(),store,visit,attachment);
        return sign(source.type(),source.employeeCode(),source.objectKey());
    }

    private ResponseEntity<ApiResponse<String>> sign(String type,String employee,String key) {
        var caller=AuthorizationContext.requireCurrent();
        String action = switch(type) {
            case "AUDIO" -> "sales:recording:sensitive:play";
            case "PHOTO", "WECHAT" -> "sales:evidence:sensitive:read";
            default -> throw new AuthorizationDeniedException("historical-evidence");
        };
        AuthorizationContext.requirePermission(action);
        if (!scopes.resolve(caller,action).allows(employee))
            throw new AuthorizationDeniedException(action);
        String tenant = caller.tenantId().toString();
        if (!key.startsWith(tenant+"/temporary-sales-checkin/"))
            throw new AuthorizationDeniedException("historical-object");
        String url=files.generatePresignedGetUrl(tenant,key).toExternalForm();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(url));
    }
}
