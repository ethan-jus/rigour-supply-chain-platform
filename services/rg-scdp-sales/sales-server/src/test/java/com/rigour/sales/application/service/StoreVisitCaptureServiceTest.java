package com.rigour.sales.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Context;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationEvidence;
import com.rigour.sales.application.port.out.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;

class StoreVisitCaptureServiceTest {
    final UUID tenant=UUID.randomUUID(), user=UUID.randomUUID(), profile=UUID.randomUUID(), day=UUID.randomUUID();
    final Instant now=Instant.parse("2026-10-28T05:00:00Z");
    final SalesWorkContextService context=mock(SalesWorkContextService.class);
    final SalesWorkAttendanceRepository days=mock(SalesWorkAttendanceRepository.class);
    final SalesWorkVisitRepository visits=mock(SalesWorkVisitRepository.class);
    final StoreVisitCaptureStore store=mock(StoreVisitCaptureStore.class);
    final CrmStoreVisitClient crm=mock(CrmStoreVisitClient.class);
    final WorkbenchAdmission admission=mock(WorkbenchAdmission.class);
    final StoreVisitCaptureService service=new StoreVisitCaptureService(context,days,store,crm,Clock.fixed(now,ZoneOffset.UTC),visits,admission);
    final LocationEvidence location=new LocationEvidence(new BigDecimal("120.1"),new BigDecimal("30.1"),BigDecimal.ONE,"GPS");
    final StoreVisitCaptureService.Command command=new StoreVisitCaptureService.Command("capture_request_12345","100","200",day,location,null);

    @BeforeEach void setup() throws Exception {
        var setter=AuthorizationContext.class.getDeclaredMethod("set",CallerIdentity.class);setter.setAccessible(true);
        setter.invoke(null,new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),1,1,1,Set.of(),Set.of("sales:visit:own:write")));
        when(context.resolveIdentity(any(),any())).thenReturn(new SalesWorkContextService.SalesIdentity(
                new SalesWorkQueryRepository.IdentityProjection(user,null,"ACTIVE"),
                new SalesWorkQueryRepository.SalesProfile(profile,null,"E232",null,"ACTIVE",232L,"E232")));
        var workDay=mock(SalesWorkAttendanceRepository.WorkDaySnapshot.class);when(workDay.status()).thenReturn("ACTIVE");
        when(workDay.businessDate()).thenReturn(LocalDate.of(2026,10,28));
        when(workDay.timezoneId()).thenReturn("Asia/Shanghai");
        var policyId=UUID.randomUUID();when(workDay.fieldPolicyVersionId()).thenReturn(policyId);
        var policy=mock(SalesWorkQueryRepository.FieldPolicy.class);
        when(policy.businessDayCutoff()).thenReturn(LocalTime.of(6,0));
        when(context.resolvePolicyVersion(tenant,policyId)).thenReturn(policy);
        when(days.findWorkDay(tenant,profile,day)).thenReturn(Optional.of(workDay));
        var visit=mock(Visit.class);when(visit.id()).thenReturn("300");
        when(crm.checkIn(eq("100"),any())).thenReturn(visit);
        when(crm.context("100","300")).thenAnswer(invocation -> {
            var request=ArgumentCaptor.forClass(CheckIn.class);verify(crm,atLeastOnce()).checkIn(eq("100"),request.capture());
            return new Context("300","100","200","E232",request.getValue().captureRef(),UUID.randomUUID().toString(),now,"测试店","地址",location.longitude(),location.latitude(),"GCJ02",BigDecimal.ZERO,1,"IN_PROGRESS");
        });
    }
    @AfterEach void clear() throws Exception {var clear=AuthorizationContext.class.getDeclaredMethod("clear");clear.setAccessible(true);clear.invoke(null);}
    @Test void repeatedCreationUsesSameCaptureAndOriginalCrmTime() {
        var first=service.create(command);var retry=service.create(command);
        assertThat(retry.captureId()).isEqualTo(first.captureId());assertThat(first.visitId()).isEqualTo("300");
        verify(store,times(2)).create(eq(tenant),eq(profile),eq(day),eq(first.captureId()),argThat(c->c.checkedInAt().equals(now)&&c.storeId().equals("100")),eq(location),isNull());
    }
    @Test void missingVoiceLeavesCrmAndVisitCaptureUntouched() {
        doThrow(new StateConflictException("先登记")).when(admission).checkAction(eq(tenant),argThat(employee -> employee.id().equals(profile)));
        assertThatThrownBy(()->service.create(command)).hasMessageContaining("先登记");
        verifyNoInteractions(crm);
        verify(store,never()).create(any(),any(),any(),any(),any(),any(),any());
    }
    @Test void existingActiveVisitRejectsBeforeCreatingCrmFact() {
        var active=mock(SalesWorkVisitRepository.VisitSnapshot.class);when(active.id()).thenReturn(UUID.randomUUID());
        when(visits.findActiveVisit(tenant,profile)).thenReturn(Optional.of(active));
        assertThatThrownBy(()->service.create(command)).isInstanceOf(StateConflictException.class);
        verifyNoInteractions(crm,store);
    }
    @Test void followupMustBeAfterTodayInShanghaiButAnAcceptedRetryStillSucceeds() {
        var capture=UUID.randomUUID();
        var midnight=Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"),ZoneOffset.UTC);
        var captureService=new StoreVisitCaptureService(context,days,store,crm,midnight,visits,admission);
        var evidence=mock(SalesWorkManagementRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(captureService,"evidence",evidence);
        when(store.link(tenant,capture)).thenReturn(new StoreVisitCaptureStore.Link("100","300","200",null));
        var draft=mock(Draft.class);
        for(var invalid:List.of(LocalDate.of(2026,12,31),LocalDate.of(2027,1,1))) {
            when(draft.nextContactDate()).thenReturn(invalid);
            assertThatThrownBy(()->captureService.saveFieldwork(tenant,capture,draft)).hasMessageContaining("最早可选明天");
        }
        verifyNoInteractions(evidence);
        var facts=mock(SalesWorkManagementRepository.VisitAssessmentRow.class);
        when(facts.verifiedStorefrontPhotoCount()).thenReturn(1L);
        when(evidence.findVisitAssessment(tenant,capture)).thenReturn(Optional.of(facts));
        when(draft.nextContactDate()).thenReturn(LocalDate.of(2027,1,2));
        var accepted=new Accepted(draft,user.toString(),null,Map.of(),List.of());
        when(crm.validateFieldwork("100","300",draft)).thenReturn(accepted);
        assertThat(captureService.saveFieldwork(tenant,capture,draft)).isTrue();
        when(store.fieldwork(tenant,capture,true)).thenReturn(accepted);
        var nextDay=new StoreVisitCaptureService(context,days,store,crm,Clock.offset(midnight,Duration.ofDays(1)),visits,admission);
        assertThat(nextDay.saveFieldwork(tenant,capture,draft)).isFalse();
        verify(store).fieldwork(tenant,capture,accepted);
    }
    @Test void expiredBusinessDayRejectsBeforeCreatingCrmFact() {
        var expired=new StoreVisitCaptureService(context,days,store,crm,
                Clock.fixed(Instant.parse("2026-10-28T22:00:00Z"),ZoneOffset.UTC),visits,admission);
        assertThatThrownBy(()->expired.create(command)).isInstanceOf(StateConflictException.class)
                .hasMessageContaining("上一作业日已截止");
        verifyNoInteractions(crm,store);
    }
    @Test void concurrentCaptureConflictCancelsOnlyUnsubmittedCrmFact() {
        doThrow(new StateConflictException("并发签到")).when(store).create(any(),any(),any(),any(),any(),any(),any());
        assertThatThrownBy(()->service.create(command)).hasMessageContaining("并发签到");
        verify(crm).cancel(eq("100"),eq("300"),argThat(c->c.revision()==1&&c.reason().contains("冲突")));
    }
    @Test void cancelledCrmCheckinCannotRecreateAnOrphanCapture(){
        var snapshot=mock(Context.class);
        when(snapshot.employeeCode()).thenReturn("E232");when(snapshot.coordinateSystem()).thenReturn("GCJ02");when(snapshot.status()).thenReturn("INVALID");
        when(snapshot.captureRef()).thenReturn(UUID.nameUUIDFromBytes((tenant+":crm-capture:"+command.requestId()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        doReturn(snapshot).when(crm).context("100","300");
        assertThatThrownBy(()->service.create(command)).hasMessageContaining("重新发起");
        verify(store,never()).create(any(),any(),any(),any(),any(),any(),any());
    }


    @Test void manualReceptionRequiresAnOfflineCheckout() {
        var capture=UUID.randomUUID();
        when(store.link(tenant,capture)).thenReturn(new StoreVisitCaptureStore.Link("100","300","200",null));
        var draft=mock(Draft.class);
        when(draft.offlineReceptionName()).thenReturn("前台小李");
        var service=new StoreVisitCaptureService(context,days,store,crm,Clock.systemUTC(),visits,admission);
        assertThatThrownBy(()->service.saveFieldwork(tenant,capture,draft)).hasMessageContaining("在线拜访请选择接待人");
    }
    @Test void offlineFollowupUsesTheLocalCompletionDayEvenWhenReplayedAfterMidnight() {
        var capture=UUID.randomUUID();
        var midnight=Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"),ZoneOffset.UTC);
        var service=new StoreVisitCaptureService(context,days,store,crm,midnight,visits,admission);
        var evidence=mock(SalesWorkManagementRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"evidence",evidence);
        when(store.link(tenant,capture)).thenReturn(new StoreVisitCaptureStore.Link("100","300","200",midnight.instant().minusSeconds(60)));
        var draft=mock(Draft.class);
        when(draft.offlineReceptionName()).thenReturn("前台小李");
        when(draft.nextContactDate()).thenReturn(LocalDate.of(2027,1,1));
        var facts=mock(SalesWorkManagementRepository.VisitAssessmentRow.class);
        when(facts.verifiedStorefrontPhotoCount()).thenReturn(1L);
        when(evidence.findVisitAssessment(tenant,capture)).thenReturn(Optional.of(facts));
        when(crm.validateFieldwork("100","300",draft)).thenReturn(new Accepted(draft,user.toString(),null,Map.of(),List.of()));
        assertThat(service.saveFieldwork(tenant,capture,draft)).isTrue();
    }
}
