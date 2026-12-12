package com.rigour.sales.api;

import com.rigour.merchant.api.v1.model.StoreHistoryFact;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft;
import com.rigour.merchant.api.v1.model.TemporaryCheckinHistoryModels.*;
import com.rigour.sales.infrastructure.persistence.JdbcStoreHistoryReader;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/sales/store-history/{store}")
public class InternalStoreHistoryController {
    private static final UUID CRM=UUID.nameUUIDFromBytes("service:rigour-merchant-crm-service".getBytes(StandardCharsets.UTF_8));
    private final JdbcStoreHistoryReader reader;
    public InternalStoreHistoryController(JdbcStoreHistoryReader reader){this.reader=reader;}
    private UUID tenant(){
        var c=AuthorizationContext.requireCurrent();
        if(!"SERVICE".equals(c.principalScope()) || !CRM.equals(c.principalId()) || c.tenantId()==null)
            throw new AuthorizationDeniedException("crm-store-history");
        AuthorizationContext.requirePermission("sales:store-history:read");
        return c.tenantId();
    }
    @GetMapping public ApiResponse<List<StoreHistoryFact>> history(@PathVariable long store) {
        return ApiResponse.success(reader.history(tenant(),store));
    }
    @GetMapping("/{visit}/draft") public ApiResponse<Draft> draft(@PathVariable long store,@PathVariable long visit){
        return ApiResponse.success(reader.draft(tenant(),store,visit));
    }
    @GetMapping("/historical-files") public ApiResponse<List<Entry>> files(@PathVariable long store){
        return ApiResponse.success(reader.historicalFiles(tenant(),store));
    }
    @GetMapping("/historical-files/{visit}/{attachment}") public ApiResponse<MediaSource> media(@PathVariable long store,
            @PathVariable String visit,@PathVariable String attachment){
        return ApiResponse.success(reader.media(tenant(),store,visit,attachment));
    }
}
