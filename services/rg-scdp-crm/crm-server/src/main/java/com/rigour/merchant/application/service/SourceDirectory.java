package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.merchant.api.v1.model.StoreModels.StoreSources;
import com.rigour.merchant.application.port.out.SourceLinkStore;
import com.rigour.shared.context.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class SourceDirectory {
    private final SourceLinkStore links;
    private final SourceLinkStore.Orders orders;
    private final Set<String> flags;
    private final boolean sources;

    public SourceDirectory(SourceLinkStore links, SourceLinkStore.Orders orders,
            @Value("${crm.match.actions:}") Set<String> flags,
            @Value("${crm.store-detail.sources-enabled:false}") boolean sources) {
        this.links = links;
        this.orders = orders;
        this.flags = flags;
        this.sources = sources;
    }

    boolean enabled(String tenant, String action) {
        return sources && flags.contains(tenant + "/" + CITY + "/DINGHUOBAO/" + action);
    }

    boolean national(String tenant) {
        return sources && flags.contains(tenant + "/ALL/DINGHUOBAO/lookup");
    }

    List<History> linkedHistory(String tenant, String storeId, String code) {
        if (!national(tenant)) return history(tenant);
        if (!AuthorizationContext.hasPermission(LEDGER)) return List.of();
        return Objects.requireNonNull(orders.linked(storeId, code));
    }

    List<History> history(String tenant) {
        if (!AuthorizationContext.hasPermission(LEDGER)) return List.of();
        return Objects.requireNonNull(orders.history(links.region(tenant)));
    }

    StoreSources sources(StoreScope scope, String id) {
        String tenant = scope.access().tenantId();
        if (!national(tenant) && !enabled(tenant, "read")) return new StoreSources(id, "NOT_CONNECTED");
        var items = links.sources(tenant, id, List.of());
        if (!items.isEmpty() && AuthorizationContext.hasPermission(LEDGER)) {
            var history = linkedHistory(tenant, id, null);
            if (!history.isEmpty()) items = links.sources(tenant, id, history);
        }
        return new StoreSources(id, items.isEmpty() ? "CONFIRMED_EMPTY" : "CONNECTED", items);
    }
}
