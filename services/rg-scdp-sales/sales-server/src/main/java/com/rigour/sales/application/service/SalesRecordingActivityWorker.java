package com.rigour.sales.application.service;

import com.rigour.sales.application.port.out.SalesRecordingAnalysisRepository;
import com.rigour.sales.application.port.out.SalesSpeechTranscriber;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Measure speech coverage even when the visit does not request a transcript. */
@Component
@ConditionalOnExpression(SalesRecordingActivityWorker.ENABLED)
public class SalesRecordingActivityWorker {
    public static final String ENABLED = "${rigour.sales.fieldwork.voice-activity-enabled:${rigour.sales.fieldwork.asr-enabled:false}}";
    private final SalesRecordingAnalysisRepository jobs;
    private final SalesSpeechTranscriber speech;
    private final Clock clock;

    public SalesRecordingActivityWorker(SalesRecordingAnalysisRepository jobs, SalesSpeechTranscriber speech, Clock clock) {
        this.jobs = jobs;
        this.speech = speech;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 15000, scheduler = "salesRecordingAnalysisScheduler")
    public void process() {
        var now = clock.instant();
        jobs.claimHistoricalActivity(now, UUID.randomUUID(), now.plus(Duration.ofMinutes(8))).ifPresent(job -> {
            try {
                var activity = speech.measureActivity(job.tenantId(), job.objectKey());
                jobs.saveHistoricalActivity(job, activity, clock.instant());
            } catch (RuntimeException error) {
                jobs.deferHistoricalActivity(job, clock.instant());
            }
        });
    }
}
