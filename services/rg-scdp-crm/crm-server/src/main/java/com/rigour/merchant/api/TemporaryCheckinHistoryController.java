package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.TemporaryCheckinHistoryModels.*;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.shared.core.api.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import com.rigour.merchant.application.port.out.SalesStoreHistory;
import org.springframework.web.bind.annotation.*;

@RestController
public class TemporaryCheckinHistoryController {
    private final JdbcTemplate archive;
    private final SalesStoreHistory history;
    private final StorePoolService pools;

    public TemporaryCheckinHistoryController(SalesStoreHistory history, StorePoolService pools, JdbcTemplate archive) {
        this.archive=archive;
        this.history = history;
        this.pools = pools;
    }

    private String historyTenant(String store, String view) {
        pools.detail(store, view);
        return pools.scopeForStore("crm:store:history-read", store).access().tenantId();
    }

    @GetMapping("/api/v1/crm/stores/{store}/temporary-checkins")
    public ApiResponse<List<Entry>> list(@PathVariable String store, @RequestParam String view) {
        var tenant = historyTenant(store, view);
        var timestamps=new HashMap<String,java.time.Instant>();
        archive.query("SELECT submission_id,located_at FROM crm_temporary_checkin_history WHERE tenant_id=? AND store_id=?",r->{
            var located=r.getTimestamp(2);
            timestamps.put(r.getString(1),located==null?null:located.toInstant());
        },tenant,store);
        return ApiResponse.success(history.files(tenant,store).stream().map(e->new Entry(e.id(),e.salespersonId(),e.salespersonName(),
                e.employeeCode(),e.submittedAt(),timestamps.getOrDefault(e.id(),e.locatedAt()),e.result(),e.attachments())).toList());
    }

    @GetMapping("/internal/v1/crm/stores/{store}/temporary-checkins/{visit}/attachments/{attachment}")
    public ApiResponse<MediaSource> source(@PathVariable String store, @PathVariable String visit,
            @PathVariable String attachment, @RequestParam String view) {
        var tenant = historyTenant(store, view);
        return ApiResponse.success(history.media(tenant,store,visit,attachment));
    }
}
