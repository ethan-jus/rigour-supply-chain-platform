package com.rigour.sales.application.port.out;

import com.rigour.sales.api.v1.SalesVoiceProfileApi.EnrollmentStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface SalesVoiceEnrollmentQueue {
    record Job(long id, UUID tenant, UUID profile, UUID actor, String name, String requestId,
               long revision, int attempts, UUID lease, byte[] audio, Instant submittedAt) {}

    EnrollmentStatus latest(UUID tenant, UUID profile);
    EnrollmentStatus submit(UUID tenant, UUID profile, UUID actor, String name, long revision,
                            String requestId, byte[] audio, Instant now);
    Optional<Job> claim(Instant now);
    void complete(Job job, SalesVoiceEnrollmentClient.Enrollment voice, Instant now);
    void retry(Job job, Instant nextAttempt);
    void reject(Job job, String reason);
}
