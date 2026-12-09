package com.rigour.sales.infrastructure.persistence;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PunchDeviceReviewJob {
    private final JdbcPunchDeviceReview review;
    public PunchDeviceReviewJob(JdbcPunchDeviceReview review) { this.review = review; }

    @Scheduled(fixedDelayString="${rigour.sales.device-review.delay-ms:5000}")
    public void evaluate() {
        for (int i=0; i<100; i++) {
            if (!review.next()) break;
        }
    }
}
