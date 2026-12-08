package com.rigour.sales.application.service;

import com.rigour.sales.application.port.out.SalesAudioAiClient.AiClientException;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentClient;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentQueue;
import com.rigour.sales.domain.VoiceIdentity;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression(SalesVoiceEnrollmentWorker.ENABLED)
public class SalesVoiceEnrollmentWorker {
    public static final String ENABLED = "${rigour.sales.fieldwork.voice-enrollment-enabled:${rigour.sales.fieldwork.asr-enabled:false}}";
    private final SalesVoiceEnrollmentQueue queue;
    private final SalesVoiceEnrollmentClient client;
    private final Clock clock;

    public SalesVoiceEnrollmentWorker(SalesVoiceEnrollmentQueue queue, SalesVoiceEnrollmentClient client, Clock clock) {
        this.queue = queue;
        this.client = client;
        this.clock = clock;
    }

    @Scheduled(fixedDelay=1000, scheduler="salesVoiceEnrollmentScheduler")
    public void process() {
        var candidate = queue.claim(clock.instant());
        if (candidate.isEmpty()) return;
        var job = candidate.get();
        SalesVoiceEnrollmentClient.Enrollment voice;
        try {
            voice = client.enroll(job.audio());
            if (voice == null || !VoiceIdentity.valid(voice.embedding()) || voice.model() == null
                    || voice.model().isBlank() || voice.model().length() > 128)
                throw new AiClientException("VOICE_RESPONSE_INVALID");
        } catch (AiClientException error) {
            String reason = SalesVoiceProfileService.sampleProblem(error.code());
            if (reason != null) queue.reject(job, reason);
            else queue.retry(job, clock.instant().plusSeconds(5L << Math.min(6, job.attempts())));
            return;
        }
        if (voice.speechMs() < 8000) {
            queue.reject(job, "有效人声不足，请靠近手机重新录制");
            return;
        }
        queue.complete(job, voice, clock.instant());
    }
}
