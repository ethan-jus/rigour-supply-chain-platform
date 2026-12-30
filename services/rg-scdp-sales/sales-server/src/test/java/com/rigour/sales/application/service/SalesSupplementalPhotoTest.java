package com.rigour.sales.application.service;

import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitSnapshot;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository.VisitPolicy;
import com.rigour.sales.api.v1.model.SalesVisitPolicyModels.CaptureRules;
import com.rigour.shared.core.exception.BusinessException;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class SalesSupplementalPhotoTest {
    final VisitSnapshot visit=mock(VisitSnapshot.class);
    final VisitPolicy policy=mock(VisitPolicy.class);
    final Instant end=Instant.parse("2026-12-16T12:59:36Z");

    SalesSupplementalPhotoTest() {
        when(visit.checkedInAt()).thenReturn(end.minusSeconds(647));
        when(visit.checkedOutAt()).thenReturn(end);
        // checkOutVisit also sets submitted_at; only result_submitted_at closes the form.
        when(visit.submittedAt()).thenReturn(end);
        when(visit.status()).thenReturn("CHECKED_OUT");
        when(policy.checkInRadiusMeters()).thenReturn(500);
        when(policy.captureRules()).thenReturn(new CaptureRules(true,100,true,false,false,true,500));
    }
    void check(Instant time,BigDecimal distance,int accuracy) {
        SalesWorkEvidenceService.validateCaptureTime(visit,time,end.plusSeconds(16000),"APP_CAMERA",policy,distance,BigDecimal.valueOf(accuracy));
    }
    @Test void supportsDelayedUploadButNeverChangesEndOrAllowsLateCapture() {
        SalesWorkEvidenceService.validateCaptureTime(visit,end.plusSeconds(60),end.plusSeconds(60),"APP_CAMERA",policy,null,null);
        assertThatThrownBy(()->check(end.plusSeconds(15),BigDecimal.valueOf(501),10)).hasMessageContaining("门店范围");
        check(Instant.parse("2026-12-16T15:59:59Z"),BigDecimal.valueOf(500),100);
        assertThatThrownBy(()->check(Instant.parse("2026-12-16T16:00:00Z"),BigDecimal.ONE,10)).hasMessageContaining("当天");
        assertThat(visit.checkedOutAt()).isEqualTo(end);
    }
    @Test void returningToTheOriginalStoreAfterAutomaticCheckoutAllowsAnUnsubmittedVisitOnly() {
        var arrival = Instant.parse("2026-12-30T07:35:09Z");
        var departed = Instant.parse("2026-12-30T08:22:57Z");
        var attempt = Instant.parse("2026-12-30T08:38:00Z");
        when(visit.checkedInAt()).thenReturn(arrival);
        when(visit.checkedOutAt()).thenReturn(departed);
        when(visit.submittedAt()).thenReturn(departed);
        when(policy.checkInRadiusMeters()).thenReturn(200);
        when(policy.captureRules()).thenReturn(new CaptureRules(true,100,true,false,false,true,200));
        var received = attempt.plusSeconds(5);
        assertThatThrownBy(() -> SalesWorkEvidenceService.validateCaptureTime(visit,attempt,received,
                "APP_CAMERA",policy,BigDecimal.valueOf(783),BigDecimal.valueOf(4.05))).hasMessageContaining("门店范围");
        SalesWorkEvidenceService.validateCaptureTime(visit,attempt,received,"APP_CAMERA",policy,
                BigDecimal.valueOf(200),BigDecimal.TEN);
        assertThat(visit.checkedOutAt()).isEqualTo(departed);
        when(visit.status()).thenReturn("CANCELLED");
        assertThatThrownBy(() -> SalesWorkEvidenceService.validateCaptureTime(visit,attempt,received,
                "APP_CAMERA",policy,BigDecimal.TEN,BigDecimal.TEN)).hasMessageContaining("不能补拍");
    }

    @Test void requiresOpenResultAndAccurateOnSitePhoto() {
        Instant at=end.plusSeconds(61);
        assertThatThrownBy(()->check(at,null,10)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->check(at,BigDecimal.ONE,101)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->check(at,BigDecimal.valueOf(501),10)).hasMessageContaining("门店范围");
        when(visit.resultSubmittedAt()).thenReturn(end);
        assertThatThrownBy(()->check(at,BigDecimal.ONE,10)).hasMessageContaining("不能补拍");
        when(visit.resultSubmittedAt()).thenReturn(null);
        when(visit.status()).thenReturn("CANCELLED");
        assertThatThrownBy(()->check(at,BigDecimal.ONE,10)).hasMessageContaining("不能补拍");
    }
}
