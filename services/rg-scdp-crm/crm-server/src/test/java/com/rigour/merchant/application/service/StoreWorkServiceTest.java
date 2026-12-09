package com.rigour.merchant.application.service;

import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.CheckIn;
import com.rigour.merchant.api.v1.model.StoreWorkModels.RefreshResult;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Clock;
import java.time.Instant;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class StoreWorkServiceTest {
    @Test void recordingRiskDecisionRequiresMatchingPlaybackAfterThisAppeal() {
        var pools=mock(StorePoolService.class); var visits=mock(StoreVisitStore.class);
        var check=mock(StoreRecordingPlaybackCheck.class); var scope=mock(StoreScope.class);
        when(scope.access()).thenReturn(mock(StoreAccessView.class));
        when(pools.scopeForStore("crm:store:visit-review","123")).thenReturn(scope);
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),Clock.systemUTC(),mock(StoreVisitPolicyStore.class),check);
        var capture=java.util.UUID.randomUUID(); var since=Instant.now(); String version="c".repeat(64);
        var command=new com.rigour.merchant.api.v1.model.StoreWorkModels.ReviewVisit(3,"RISK_UPHELD","核对原录音",version);
        when(visits.pendingAudioAppeal(scope,"123","456",3)).thenReturn(java.util.Optional.of(new StoreVisitStore.AudioAppeal(capture,since)));
        assertThatThrownBy(()->service.review("123","456",command)).hasMessageContaining("先试听");
        verify(visits,never()).review(any(),any(),any(),any(),any());
        when(check.playedForReview(capture,version,since)).thenReturn(true);
        service.review("123","456",command);
        verify(visits).review(eq(scope),eq("123"),eq("456"),eq(command),any());
    }
    @Test void releasingTheCallersOwnOverdueCycleReportsOwnershipChangeBeforeVisitCreation(){
        var pools=mock(StorePoolService.class);
        var scope=mock(StoreScope.class);var access=mock(StoreAccessView.class);
        when(pools.scopeForStore("crm:store:visit-write","123")).thenReturn(scope);
        when(scope.access()).thenReturn(access);
        when(access.tenantId()).thenReturn("tenant");when(access.employeeId()).thenReturn("8");
        var cycles=mock(StoreLifecycleStore.class);var lifecycle=mock(StoreLifecycleService.class);
        var cycle=new StoreLifecycleStore.Cycle("tenant","123","456","8",1,Instant.EPOCH,Instant.EPOCH,null);
        when(cycles.current("tenant","123")).thenReturn(cycle);
        when(lifecycle.refresh("tenant","123")).thenReturn(new RefreshResult("456","RELEASED","FOLLOW_UP",Instant.EPOCH,null));
        var visits=mock(StoreVisitStore.class);var policies=mock(StoreVisitPolicyStore.class);
        var service=new StoreWorkService(pools,visits,cycles,lifecycle,Clock.systemUTC(),policies,mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class));
        assertThatThrownBy(()->service.checkIn("123",new CheckIn("test_expired_request","456",BigDecimal.ONE,BigDecimal.ONE,"GCJ02",null)))
                .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CRM_STORE_OWNERSHIP_CHANGED));
        verifyNoInteractions(visits,policies);
    }
    @Test void invisibleStoreCannotTriggerRecoveryOrCreateVisit(){
        var pools=mock(StorePoolService.class);var visits=mock(StoreVisitStore.class);var cycles=mock(StoreLifecycleStore.class);var lifecycle=mock(StoreLifecycleService.class);
        when(pools.scopeForStore("crm:store:visit-write","123")).thenThrow(new AuthorizationDeniedException("store-area"));
        var service=new StoreWorkService(pools,visits,cycles,lifecycle,Clock.systemUTC(),mock(StoreVisitPolicyStore.class),mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class));
        assertThatThrownBy(()->service.checkIn("123",new CheckIn("test_visibility_request","456",BigDecimal.ONE,BigDecimal.ONE,"GCJ02",null))).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(visits,cycles,lifecycle);
    }
    @Test void evidenceReadMustPassStoreScopeBeforeReadingCapture(){
        var pools=mock(StorePoolService.class);var visits=mock(StoreVisitStore.class);
        when(pools.scopeForStore("crm:store:history-read","123")).thenThrow(new AuthorizationDeniedException("store-area"));
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),Clock.systemUTC(),mock(StoreVisitPolicyStore.class),mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class));
        assertThatThrownBy(()->service.evidenceAccess("123","456")).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(visits);
    }

}
