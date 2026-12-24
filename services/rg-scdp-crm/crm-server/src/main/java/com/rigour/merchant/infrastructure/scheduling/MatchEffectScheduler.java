package com.rigour.merchant.infrastructure.scheduling;

import com.rigour.merchant.application.service.MatchEffectDelivery;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="crm.match.effect-scheduling",havingValue="true")
public class MatchEffectScheduler {
    private final MatchEffectDelivery service;
    private final Set<String> tenants;
    public MatchEffectScheduler(MatchEffectDelivery service,@Value("${crm.match.effect-tenants:}") Set<String> tenants){
        this.service=service;this.tenants=tenants;
    }
    @Scheduled(fixedDelayString="${crm.match.effect-delay-ms:5000}")
    public void run(){
        for(String t:tenants)try{service.run(t);}
        catch(RuntimeException unavailable){org.slf4j.LoggerFactory.getLogger(getClass()).warn("纠错回执未齐，等待下一轮");}
    }
}
