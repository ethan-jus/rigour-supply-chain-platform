package com.rigour.merchant.infrastructure.scheduling;

import com.rigour.merchant.application.service.StoreLifecycleService;
import com.rigour.merchant.application.service.LinkedOrderRefresh;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="rigour.crm.store-lifecycle.enabled", havingValue="true")
public class StoreLifecycleScheduler {
    private final StoreLifecycleService service;
    private final com.rigour.merchant.application.service.EmployeeDepartureService departures;
    private final LinkedOrderRefresh orders;
    public StoreLifecycleScheduler(StoreLifecycleService service, com.rigour.merchant.application.service.EmployeeDepartureService departures,
                                   LinkedOrderRefresh orders) {
        this.orders=orders;
        this.service=service;
        this.departures=departures;
    }
    @Scheduled(fixedDelay=60000, initialDelay=20000)
    public void reconcileDepartures() { departures.reconcile(); }

    @Scheduled(fixedDelay=60000, initialDelay=12000)
    public void refreshLinkedOrders() {
        for (String tenant : orders.tenants()) {
            try {
                int count = orders.refresh(tenant);
                if (count > 0) org.slf4j.LoggerFactory.getLogger(getClass()).info("刷新归店交易日期 {} 家",count);
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("归店交易日期刷新未完成，下轮重试 {}",e.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelayString="${rigour.crm.store-lifecycle.delay:10000}", initialDelayString="${rigour.crm.store-lifecycle.initial-delay:15000}")
    public void check() { service.tick(); }
}
