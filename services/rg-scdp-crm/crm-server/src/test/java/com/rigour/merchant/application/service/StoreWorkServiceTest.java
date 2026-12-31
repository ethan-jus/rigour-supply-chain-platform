package com.rigour.merchant.application.service;

import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.CheckIn;
import com.rigour.merchant.api.v1.model.StoreWorkModels.RefreshResult;
import com.rigour.merchant.api.v1.model.StoreWorkModels.Visit;
import com.rigour.merchant.api.v1.model.StoreHistoryFact;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Clock;
import java.time.Instant;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class StoreWorkServiceTest {
    @Test void mobileStoreHistoryBoundsBothCaptureAndStandaloneVisitsAndKeepsManagementUnchanged() {
        var pools=mock(StorePoolService.class);
        var visits=mock(StoreVisitStore.class);
        var history=mock(SalesStoreHistory.class);
        var now=Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"),java.time.ZoneOffset.UTC);
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),
                now,mock(StoreVisitPolicyStore.class),mock(StoreRecordingPlaybackCheck.class),history);
        var scope=mock(StoreScope.class,RETURNS_DEEP_STUBS);
        when(pools.history(eq("12"),anyString(),any())).thenAnswer(call->
                call.<java.util.function.Function<StoreScope,?>>getArgument(2).apply(scope));
        when(scope.access().tenantId()).thenReturn("tenant");
        var start=Instant.parse("2025-12-31T16:00:00Z");
        var end=Instant.parse("2026-01-01T16:00:00Z");
        var times=java.util.List.of(start.minusSeconds(1),start,end.minusSeconds(1),end);
        var captures=times.stream().map(t->new StoreHistoryFact(null,"c"+t.getEpochSecond(),"78","销售甲",
                t,t,null,"CHECKED_OUT",1L,1L)).toList();
        var standalone=times.stream().map(t->new Visit("s"+t.getEpochSecond(),"12","56","78","EFFECTIVE",
                t,t,t,"已到店",null,1L,1L,1L,1L,"INITIAL",null,null,null,"EFFECTIVE")).toList();
        when(history.history("tenant","12")).thenReturn(captures);
        when(visits.standaloneHistory(scope,"12")).thenReturn(standalone);
        assertThat(service.visits("12","MINE")).extracting(Visit::visitedAt)
                .containsExactly(end.minusSeconds(1),end.minusSeconds(1),start,start);
        assertThat(service.visits("12","ALL")).hasSize(8);
    }
    @Test void interruptedMobileHistoryDoesNotLookSubmittedOrOverrideACompletedReview() {
        var pools=mock(StorePoolService.class);
        var visits=mock(StoreVisitStore.class);
        var history=mock(SalesStoreHistory.class);
        var at=Instant.parse("2026-12-01T01:00:00Z");
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),
                Clock.fixed(at,java.time.ZoneOffset.UTC),mock(StoreVisitPolicyStore.class),mock(StoreRecordingPlaybackCheck.class),history);
        var scope=mock(StoreScope.class,RETURNS_DEEP_STUBS);
        when(pools.history(eq("12"),anyString(),any())).thenAnswer(call->
                call.<java.util.function.Function<StoreScope,?>>getArgument(2).apply(scope));
        when(scope.access().tenantId()).thenReturn("tenant");
        var capture=java.util.UUID.randomUUID().toString();
        when(history.history("tenant","12")).thenReturn(java.util.List.of(
                new StoreHistoryFact(null,capture,"78","销售甲",at,null,null,"PENDING_REVIEW",null,null)));
        assertThat(service.visits("12","MINE").getFirst().status()).isEqualTo("PENDING_REVIEW");
        when(history.history("tenant","12")).thenReturn(java.util.List.of(
                new StoreHistoryFact("34",capture,"78","销售甲",at,null,null,"PENDING_REVIEW",null,null)));
        for (var reason : java.util.List.of("PERMISSION_LOST","WORK_DAY_CUTOFF","IN_PROGRESS","MANUAL")) {
            String status=switch (reason) {
                case "IN_PROGRESS" -> "IN_PROGRESS";
                case "MANUAL" -> "EFFECTIVE";
                default -> "SUBMITTED";
            };
            var review=new Visit("34","12","56","78",status,at,null,null,null,reason,3L,1L,1L,1L,"INITIAL",capture,reason,null,status);
            when(visits.historyReviews(scope,"12",java.util.List.of("34"))).thenReturn(java.util.List.of(review));
            var row=service.visits("12","MINE").getFirst();
            assertThat(row.status()).isEqualTo("MANUAL".equals(reason) ? "EFFECTIVE" : "PENDING_REVIEW");
            assertThat(row.visitResult()).isEqualTo("MANUAL".equals(reason) ? "EFFECTIVE" : "INTERRUPTED");
            assertThat(row.reviewReason()).isEqualTo(reason);
            assertThat(service.visits("12","ALL").getFirst().status()).isEqualTo(status);
        }
    }

    @Test void storeHistoryReadsSalesAfterCheckingTheStoreAndKeepsItsReview() {
        var pools=mock(StorePoolService.class);var visits=mock(StoreVisitStore.class);
        var history=mock(SalesStoreHistory.class);
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),
                Clock.systemUTC(),mock(StoreVisitPolicyStore.class),mock(StoreRecordingPlaybackCheck.class),history);
        var scope=mock(StoreScope.class,RETURNS_DEEP_STUBS);
        when(pools.history(eq("12"),anyString(),any())).thenAnswer(call->
                call.<java.util.function.Function<StoreScope,?>>getArgument(2).apply(scope));
        when(scope.access().tenantId()).thenReturn("tenant");
        var at=Instant.parse("2026-12-01T01:00:00Z");var capture=java.util.UUID.randomUUID().toString();
        var review=new com.rigour.merchant.api.v1.model.StoreWorkModels.Visit("34","12","56","78","EFFECTIVE",at,at,at,
                "旧副本","MANUAL_APPROVAL",3L,1L,1L,1L,"INITIAL",capture,"MANUAL",null,"EFFECTIVE");
        var fact=new com.rigour.merchant.api.v1.model.StoreHistoryFact("34",capture,"78","销售甲",at,at,"销售结果","CHECKED_OUT",5L,2L);
        when(history.history("tenant","12")).thenReturn(java.util.List.of(fact));
        when(visits.historyReviews(scope,"12",java.util.List.of("34"))).thenReturn(java.util.List.of(review));
        var row=service.visits("12","ALL").getFirst();
        var order=inOrder(pools,history);
        order.verify(pools).history(eq("12"),eq("ALL"),any());
        order.verify(history).history("tenant","12");
        assertThat(row.resultSummary()).isEqualTo("销售结果");assertThat(row.storeVisitNo()).isEqualTo(5L);
        assertThat(row.visitType()).isEqualTo("REVISIT");assertThat(row.status()).isEqualTo("EFFECTIVE");
        assertThat(row.revision()).isEqualTo(3);assertThat(row.reviewReason()).isEqualTo("MANUAL_APPROVAL");
        for(String view:java.util.List.of("COOPERATED","PUBLIC")){
            var safe=service.visits("12",view).getFirst();
            assertThat(safe.status()).isEqualTo("EFFECTIVE");
            assertThat(safe).hasAllNullFieldsOrPropertiesExcept("status","visitedAt");
        }
        verify(pools,never()).detail(any(),any());
        when(pools.history(eq("13"),eq("MINE"),any())).thenThrow(new AuthorizationDeniedException("store-not-visible"));
        assertThatThrownBy(()->service.visits("13","MINE")).isInstanceOf(AuthorizationDeniedException.class);
        verify(history,never()).history(anyString(),eq("13"));
    }

    @Test void recordingRiskDecisionRequiresMatchingPlaybackAfterThisAppeal() {
        var pools=mock(StorePoolService.class); var visits=mock(StoreVisitStore.class);
        var check=mock(StoreRecordingPlaybackCheck.class); var scope=mock(StoreScope.class);
        when(scope.access()).thenReturn(mock(StoreAccessView.class));
        when(pools.scopeForStore("crm:store:visit-review","123")).thenReturn(scope);
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),Clock.systemUTC(),mock(StoreVisitPolicyStore.class),check,mock(com.rigour.merchant.application.port.out.SalesStoreHistory.class));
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
        var service=new StoreWorkService(pools,visits,cycles,lifecycle,Clock.systemUTC(),policies,mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class),mock(com.rigour.merchant.application.port.out.SalesStoreHistory.class));
        assertThatThrownBy(()->service.checkIn("123",new CheckIn("test_expired_request","456",BigDecimal.ONE,BigDecimal.ONE,"GCJ02",null)))
                .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CRM_STORE_OWNERSHIP_CHANGED));
        verifyNoInteractions(visits,policies);
    }
    @Test void invisibleStoreCannotTriggerRecoveryOrCreateVisit(){
        var pools=mock(StorePoolService.class);var visits=mock(StoreVisitStore.class);var cycles=mock(StoreLifecycleStore.class);var lifecycle=mock(StoreLifecycleService.class);
        when(pools.scopeForStore("crm:store:visit-write","123")).thenThrow(new AuthorizationDeniedException("store-area"));
        var service=new StoreWorkService(pools,visits,cycles,lifecycle,Clock.systemUTC(),mock(StoreVisitPolicyStore.class),mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class),mock(com.rigour.merchant.application.port.out.SalesStoreHistory.class));
        assertThatThrownBy(()->service.checkIn("123",new CheckIn("test_visibility_request","456",BigDecimal.ONE,BigDecimal.ONE,"GCJ02",null))).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(visits,cycles,lifecycle);
    }
    @Test void evidenceReadMustPassStoreScopeBeforeReadingCapture(){
        var pools=mock(StorePoolService.class);var visits=mock(StoreVisitStore.class);
        when(pools.evidence(eq("123"),any())).thenThrow(new AuthorizationDeniedException("store-area"));
        var service=new StoreWorkService(pools,visits,mock(StoreLifecycleStore.class),mock(StoreLifecycleService.class),Clock.systemUTC(),mock(StoreVisitPolicyStore.class),mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class),mock(com.rigour.merchant.application.port.out.SalesStoreHistory.class));
        assertThatThrownBy(()->service.evidenceAccess("123","456")).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(visits);
    }

}
