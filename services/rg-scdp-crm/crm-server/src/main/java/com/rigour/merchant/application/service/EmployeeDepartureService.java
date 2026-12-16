package com.rigour.merchant.application.service;

import com.rigour.merchant.application.port.out.CrmEmployeeClient;
import com.rigour.merchant.application.port.out.StoreLifecycleStore;
import com.rigour.merchant.application.port.out.StoreLifecycleStore.Holder;
import java.time.Clock;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public record EmployeeDepartureService(StoreLifecycleStore store, CrmEmployeeClient hr, Clock clock) {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(EmployeeDepartureService.class);

    public void reconcile() {
        var tenants = store.holders().stream().collect(Collectors.groupingBy(Holder::tenant,
                Collectors.mapping(Holder::employee, Collectors.toList())));
        tenants.forEach((tenant, ids) -> {
            for (int i = 0; i < ids.size(); i += 100) {
                try {
                    for (long employee : hr.departed(tenant, ids.subList(i, Math.min(i + 100, ids.size())))) {
                        for (var cycle : store.holdings(new Holder(tenant, employee))) {
                            try { store.releaseDeparted(cycle, clock.instant()); }
                            catch (RuntimeException e) { LOG.error("离职交接失败 tenant={} ownership={}", tenant, cycle.id(), e); }
                        }
                    }
                } catch (RuntimeException e) { LOG.error("HR 离职核对失败 tenant={}", tenant, e); }
            }
        });
    }
}
