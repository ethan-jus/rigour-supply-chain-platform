package com.rigour.sales.application.service;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OfflineWindowTest {
    @Test void checkWorkdayAndActualVisitTimes() {
        var start = Instant.parse("2026-12-15T03:00:00Z");
        var end = start.plusSeconds(731);
        var cutoff = end.plusSeconds(7200);
        var now = cutoff.plusSeconds(18000);
        StoreVisitCaptureService.validateOffline(start,end,start.minusSeconds(100),end.plusSeconds(20),cutoff,now);
        for (var invalid : java.util.List.of(start, start.minusSeconds(1),cutoff.plusSeconds(1),now.plusSeconds(100)))
            assertThatThrownBy(()->StoreVisitCaptureService.validateOffline(start,invalid,start,null,cutoff,now))
                    .isInstanceOf(com.rigour.shared.core.exception.RequestValidationException.class);
        assertThatThrownBy(()->StoreVisitCaptureService.validateOffline(start,end,start,end.minusSeconds(1),cutoff,now))
                .isInstanceOf(com.rigour.shared.core.exception.RequestValidationException.class);
    }
}
