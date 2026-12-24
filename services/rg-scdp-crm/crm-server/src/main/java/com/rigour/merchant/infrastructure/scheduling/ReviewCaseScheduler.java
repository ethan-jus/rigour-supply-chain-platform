package com.rigour.merchant.infrastructure.scheduling;

import com.rigour.merchant.application.service.ReviewCaseDispatcher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="crm.match.case-scheduling",havingValue="true")
public class ReviewCaseScheduler {
    private final ReviewCaseDispatcher service;
    public ReviewCaseScheduler(ReviewCaseDispatcher service){this.service=service;}
    @Scheduled(fixedDelayString="${crm.match.case-delay-ms:60000}",initialDelay=15000)
    public void run(){service.dispatch();}
}
