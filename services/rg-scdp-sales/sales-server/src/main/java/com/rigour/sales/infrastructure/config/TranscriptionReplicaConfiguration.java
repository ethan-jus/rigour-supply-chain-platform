package com.rigour.sales.infrastructure.config;

import com.rigour.sales.application.port.out.SalesRecordingAnalysisRepository;
import com.rigour.sales.application.service.SalesRecordingAnalysisWorker;
import com.rigour.sales.infrastructure.integration.HttpFunasrSpeechTranscriber;
import com.rigour.shared.file.FileStorage;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${rigour.sales.fieldwork.asr-enabled:false} && !'${rigour.sales.fieldwork.asr-replicas:}'.isEmpty()")
public class TranscriptionReplicaConfiguration {
    private final List<String> endpoints;

    public TranscriptionReplicaConfiguration(@Value("${rigour.sales.fieldwork.asr-replicas}") String replicas,
            @Value("${rigour.sales.fieldwork.asr-base-url}") String primary) {
        endpoints = Arrays.stream(replicas.split(",")).map(String::strip)
                .map(url -> url.replaceAll("/+$", "")).filter(url -> !url.isEmpty()).distinct().toList();
        if (endpoints.isEmpty() || endpoints.contains(primary.replaceAll("/+$", "")))
            throw new IllegalArgumentException("Configure distinct additional ASR replicas");
    }

    @Bean
    ThreadPoolTaskScheduler transcriptionReplicaScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(endpoints.size());
        scheduler.setThreadNamePrefix("sales-asr-replica-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(70);
        return scheduler;
    }

    @Bean
    ApplicationRunner startTranscriptionReplicas(
            @Qualifier("transcriptionReplicaScheduler") ThreadPoolTaskScheduler scheduler,
            FileStorage files, RestClient.Builder http, SalesRecordingAnalysisRepository queue, Clock clock,
            @Value("${rigour.sales.fieldwork.asr-token}") String token,
            @Value("${rigour.sales.fieldwork.voice-enrollment-base-url}") String enrollment) {
        return args -> {
            for (String endpoint : endpoints) {
                var transcriber = new HttpFunasrSpeechTranscriber(files, http.clone(), endpoint, enrollment, token);
                var worker = new SalesRecordingAnalysisWorker(queue, transcriber, clock);
                scheduler.scheduleWithFixedDelay(worker::process, Duration.ofSeconds(2));
            }
        };
    }
}
