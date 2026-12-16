package com.rigour.merchant.infrastructure.scheduling;

import com.rigour.merchant.application.service.StoreLifecycleService;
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
    public StoreLifecycleScheduler(StoreLifecycleService service, com.rigour.merchant.application.service.EmployeeDepartureService departures) {
        this.service=service;
        this.departures=departures;
    }
    @Scheduled(fixedDelay=60000, initialDelay=20000)
    public void reconcileDepartures() { departures.reconcile(); }

    @Scheduled(fixedDelayString="${rigour.crm.store-lifecycle.delay:10000}", initialDelayString="${rigour.crm.store-lifecycle.initial-delay:15000}")
    public void check() { service.tick(); }
}
