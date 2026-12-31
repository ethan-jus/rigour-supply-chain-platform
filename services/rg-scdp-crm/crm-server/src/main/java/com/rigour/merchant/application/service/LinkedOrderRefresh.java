package com.rigour.merchant.application.service;

import com.rigour.merchant.application.port.out.LinkedOrderDates;
import com.rigour.merchant.application.port.out.LinkedOrderDates.*;
import com.rigour.merchant.application.port.out.SourceLinkStore;
import java.time.Clock;
import java.util.*;
import org.springframework.stereotype.Service;

/** 收到完整的同租户映射后才将有效单日期交给门店汇总。超时、漏行或两端版本不一致时保留上次结果。 */
@Service
public class LinkedOrderRefresh {
    private final SourceLinkStore.Orders orders;
    private final LinkedOrderDates stores;
    private final Clock clock;

    public LinkedOrderRefresh(SourceLinkStore.Orders orders, LinkedOrderDates stores, Clock clock) {
        this.orders = orders;
        this.stores = stores;
        this.clock = clock;
    }

    public List<String> tenants() { return stores.tenants(); }

    public int refresh(String tenant) {
        var before = stores.links(tenant);
        if (before.isEmpty()) return 0;
        var links = new HashMap<String,String>();
        var groups = new LinkedHashMap<String,List<Link>>();
        for (var link : before) {
            if (link.active()) links.put(link.id(), link.storeId());
            groups.computeIfAbsent(link.storeId(), key -> new ArrayList<>()).add(link);
        }
        var page = orders.orderDates(tenant);
        if (page == null || !tenant.equals(page.tenantId()) || page.links() == null || page.links().size() != links.size())
            throw new IllegalStateException("归店范围已变化");
        var dates = new HashMap<String,Range>();
        for (var row : page.links()) {
            if (row.storeId() == null || !row.storeId().equals(links.remove(row.linkId())))
                throw new IllegalStateException("归店关系已变化");
            dates.merge(row.storeId(), new Range(row.firstAt(),row.lastAt()), Range::include);
        }
        var changes = new ArrayList<Change>();
        groups.forEach((id, group) -> {
            var range = dates.getOrDefault(id, new Range(null,null));
            if (!range.equals(group.getFirst().current())) changes.add(new Change(id, group, range));
        });
        var now = clock.instant();
        for (int i=0; i<changes.size(); i+=100)
            stores.apply(tenant, changes.subList(i, Math.min(i+100, changes.size())), now);
        return changes.size();
    }
}
