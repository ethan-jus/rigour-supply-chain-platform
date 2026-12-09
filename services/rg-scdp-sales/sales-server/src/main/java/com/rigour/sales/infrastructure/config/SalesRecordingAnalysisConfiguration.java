package com.rigour.sales.infrastructure.config;

import com.rigour.sales.application.service.SalesVoiceEnrollmentWorker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods=false)
public class SalesRecordingAnalysisConfiguration {
    // With exactly one inference worker, Spring would otherwise route all unqualified scheduled jobs to its thread.
    @Bean
    @ConditionalOnMissingBean(name="taskScheduler")
    @ConditionalOnExpression("${rigour.sales.fieldwork.asr-enabled:false} or ${rigour.sales.fieldwork.voice-enrollment-enabled:false}")
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("sales-scheduled-");
        return scheduler;
    }

    @Bean
    @ConditionalOnExpression(SalesVoiceEnrollmentWorker.ENABLED)
    ThreadPoolTaskScheduler salesVoiceEnrollmentScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("sales-voice-enrollment-");
        return scheduler;
    }

    @Bean
    @ConditionalOnProperty(name="rigour.sales.fieldwork.asr-enabled",havingValue="true")
    ThreadPoolTaskScheduler salesRecordingAnalysisScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("sales-recording-analysis-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(70);
        return scheduler;
    }
}
