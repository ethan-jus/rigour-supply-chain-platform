package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.TemporaryCheckinHistoryModels.*;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
public class TemporaryCheckinHistoryController {
    private final JdbcTemplate jdbc;
    private final StorePoolService pools;

    public TemporaryCheckinHistoryController(JdbcTemplate jdbc, StorePoolService pools) {
        this.jdbc = jdbc;
        this.pools = pools;
    }

    private String historyTenant(String store, String view) {
        pools.detail(store, view);
        return pools.scopeForStore("crm:store:history-read", store).access().tenantId();
    }

    @GetMapping("/api/v1/crm/stores/{store}/temporary-checkins")
    public ApiResponse<List<Entry>> list(@PathVariable String store, @RequestParam String view) {
        var tenant = historyTenant(store, view);
        var entries = new LinkedHashMap<String, Entry>();
        jdbc.query("""
            SELECT h.submission_id,h.salesperson_id,h.salesperson_name,h.employee_code,h.submitted_at,h.located_at,
                   h.visit_result,a.attachment_id,a.media_type
              FROM crm_temporary_checkin_history h LEFT JOIN crm_temporary_checkin_attachment a
                ON a.tenant_id=h.tenant_id AND a.submission_id=h.submission_id
             WHERE h.tenant_id=? AND h.store_id=?
             ORDER BY h.submitted_at DESC,h.submission_id,a.attachment_id
            """, rs -> {
                String id = rs.getString("submission_id");
                var entry = entries.get(id);
                if (entry == null) {
                    entry = new Entry(id, rs.getString("salesperson_id"), rs.getString("salesperson_name"),
                        rs.getString("employee_code"), rs.getTimestamp("submitted_at").toInstant(),
                        rs.getTimestamp("located_at")==null ? null : rs.getTimestamp("located_at").toInstant(),
                        rs.getString("visit_result"), new ArrayList<>());
                    entries.put(id, entry);
                }
                if (rs.getString("attachment_id") != null)
                    entry.attachments().add(new Attachment(rs.getString("attachment_id"), rs.getString("media_type")));
            }, tenant,store);
        return ApiResponse.success(List.copyOf(entries.values()));
    }

    @GetMapping("/internal/v1/crm/stores/{store}/temporary-checkins/{visit}/attachments/{attachment}")
    public ApiResponse<MediaSource> source(@PathVariable String store, @PathVariable String visit,
            @PathVariable String attachment, @RequestParam String view) {
        var tenant = historyTenant(store, view);
        var rows = jdbc.query("""
            SELECT h.employee_code,a.media_type,a.object_key FROM crm_temporary_checkin_history h
              JOIN crm_temporary_checkin_attachment a ON a.tenant_id=h.tenant_id AND a.submission_id=h.submission_id
             WHERE h.tenant_id=? AND h.store_id=? AND h.submission_id=? AND a.attachment_id=?
            """,(rs,n)->new MediaSource(rs.getString(1),rs.getString(2),rs.getString(3)),tenant,store,visit,attachment);
        if (rows.size()!=1) throw new RequestValidationException("历史附件不存在");
        return ApiResponse.success(rows.getFirst());
    }
}
