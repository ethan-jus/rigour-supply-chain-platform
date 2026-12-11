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

    @Scheduled(fixedDelay = 5000, initialDelay = 5000, scheduler = "salesRecordingActivityScheduler")
    public void process() {
        for (int i=0; i<4; i++) {
            var now = clock.instant();
            var candidate=jobs.claimHistoricalActivity(now, UUID.randomUUID(), now.plus(Duration.ofMinutes(8)));
            if (candidate.isEmpty()) return;
            var job=candidate.get();
            try {
                var activity = speech.measureActivity(job.tenantId(), job.objectKey());
                jobs.saveHistoricalActivity(job, activity, clock.instant());
            } catch (RuntimeException error) {
                jobs.deferHistoricalActivity(job, clock.instant());
                return;
            }
        }
    }
}
