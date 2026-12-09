package com.rigour.sales.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.sales.api.v1.model.SalesFieldworkEvidenceModels.*;
import com.rigour.sales.application.port.out.*;
import com.rigour.shared.context.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;

class SalesFieldworkEvidenceServiceTest {
    final UUID tenant=UUID.randomUUID(),profile=UUID.randomUUID(),day=UUID.randomUUID();
    final SalesFieldworkEvidenceRepository repository=mock(SalesFieldworkEvidenceRepository.class);
    final SalesWorkAttendanceRepository days=mock(SalesWorkAttendanceRepository.class);
    final SalesFieldworkService access=mock(SalesFieldworkService.class);
    final SalesFieldworkRepository profiles=mock(SalesFieldworkRepository.class);
    final FieldworkDirectory directory=mock(FieldworkDirectory.class);
    final SalesManagementDirectory people=mock(SalesManagementDirectory.class);
    final SalesFieldworkEvidenceService service=new SalesFieldworkEvidenceService(repository,days,access,profiles,directory,
            people,mock(PunchDeviceRegistry.class));
    @BeforeEach void caller() throws Exception {
        when(profiles.profileEmployeeCode(tenant,profile)).thenReturn(Optional.of("sales-1"));
        UUID user=UUID.randomUUID();var set=AuthorizationContext.class.getDeclaredMethod("set",CallerIdentity.class);set.setAccessible(true);
        set.invoke(null,new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),1,1,1,Set.of(),Set.of("sales:risk:read")));
        when(days.findWorkDay(tenant,profile,day)).thenReturn(Optional.of(mock(SalesWorkAttendanceRepository.WorkDaySnapshot.class)));
    }
    @AfterEach void clear() throws Exception {var clear=AuthorizationContext.class.getDeclaredMethod("clear");clear.setAccessible(true);clear.invoke(null);}
    DeviceEvent event(String reference){return new DeviceEvent(UUID.randomUUID(),"CHECK_IN",Instant.now(),Instant.now(),reference,Instant.now(),"VALID",null,null,false);}
    @Test void installationEqualityNeverBecomesTrustedDeviceProof(){
        when(repository.devices(tenant,profile,day)).thenReturn(List.of(event("a"),event("a")));
        var result=service.devices(profile,day);assertThat(result.installationComparison()).isEqualTo("SAME");
        assertThat(result.proofStatus()).isEqualTo("NOT_OBTAINED");assertThat(result.registrationStatus()).isEqualTo("OBSERVING");
        when(repository.devices(tenant,profile,day)).thenReturn(List.of(event(null),event("a")));
        assertThat(service.devices(profile,day).installationComparison()).isEqualTo("UNKNOWN");
        when(repository.devices(tenant,profile,day)).thenReturn(List.of(event("b"),event("a")));
        assertThat(service.devices(profile,day).installationComparison()).isEqualTo("DIFFERENT");
    }
    @Test void denialAndWrongOwnerStopEvidenceLookup(){
        doThrow(new AuthorizationDeniedException("sales:risk:read")).when(access).requireProfile(profile,"sales:risk:read");
        assertThatThrownBy(()->service.devices(profile,day)).isInstanceOf(AuthorizationDeniedException.class);verifyNoInteractions(repository);
    }
    @Test void otherDayCannotBeSubstituted(){
        when(days.findWorkDay(tenant,profile,day)).thenReturn(Optional.empty());
        assertThatThrownBy(()->service.devices(profile,day)).hasMessageContaining("当日作业不存在");verifyNoInteractions(repository);
    }
    @Test void deviceComparisonRevealsOnlyPeopleInsideBothScopesAndIndependentlyProtectsPhotos() {
        UUID id=UUID.randomUUID(), peer=UUID.randomUUID(), other=UUID.randomUUID();
        var at=Instant.now();
        var subject=new SalesFieldworkEvidenceRepository.PunchRecord(profile,id,"Z","CHECK_IN","D-002",at,at,true,
                java.math.BigDecimal.ONE,java.math.BigDecimal.TEN,peer);
        var related=new SalesFieldworkEvidenceRepository.PunchRecord(other,peer,"L","CHECK_IN","D-002",at,at,true,
                java.math.BigDecimal.ONE,java.math.BigDecimal.TEN,null);
        when(repository.punch(tenant,id)).thenReturn(Optional.of(subject));
        when(repository.punch(tenant,peer)).thenReturn(Optional.of(related));
        when(access.access(SalesManagementScope.FIELDWORK_READ)).thenReturn(new SalesManagementDirectory.Access(true,Set.of()));
        when(access.access("sales:risk:read")).thenReturn(new SalesManagementDirectory.Access(false,Set.of("Z")));
        var hidden=service.compare(profile,id);
        assertThat(hidden.relatedRestricted()).isTrue();
        assertThat(hidden.related()).isNull();
        assertThat(hidden.subject().photoAvailable()).isFalse();
        verify(people).identities(any(),eq(List.of("Z")));
        when(access.access("sales:risk:read")).thenReturn(new SalesManagementDirectory.Access(true,Set.of()));
        var li=mock(com.rigour.hr.api.v1.model.HrEmployeeIdentityView.class);
        when(li.employeeCode()).thenReturn("L");when(li.employeeName()).thenReturn("李四");
        when(people.identities(any(),eq(List.of("Z","L")))).thenReturn(List.of(li));
        var permitted=service.compare(profile,id);
        assertThat(permitted.related().employeeName()).isEqualTo("李四");
        assertThat(permitted.related().longitude()).isNull();
        assertThat(permitted.related().photoAvailable()).isFalse();
        assertThatThrownBy(()->service.compare(other,id)).hasMessageContaining("不存在");
    }

    @Test void loginHistoryIsVisibleBeforeTheFirstPunchAndIamFailureDoesNotHidePunches() {
        var date=LocalDate.of(2026,12,9);
        var login=new com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.LoginEvent(Instant.now(),"D-001");
        when(directory.deviceLogins(eq(tenant),any())).thenReturn(List.of(login));
        assertThat(service.devicesOnDate(profile,date).logins()).extracting(DeviceLogin::deviceNumber).containsExactly("D-001");
        when(directory.deviceLogins(eq(tenant),any())).thenThrow(new org.springframework.web.client.ResourceAccessException("timeout"));
        when(repository.devices(tenant,profile,day)).thenReturn(List.of(event("D-002")));
        var evidence=service.devices(profile,day);
        assertThat(evidence.events()).hasSize(1);
        assertThat(evidence.loginHistoryAvailable()).isFalse();
    }

    @Test void historyUsesIndependentRiskScope(){
        UUID visit=UUID.randomUUID();var capture=new Capture(visit,profile,day,LocalDate.now(),12L,14L,"门店",Instant.now(),null,"CHECKED_IN",null,null,null);
        var scope=new SalesManagementDirectory.Access(false,Set.of("visible"));
        when(access.access("sales:risk:read")).thenReturn(new SalesManagementDirectory.Access(false,Set.of("visible","risk-only")));
        when(access.access("sales:visit-record:read")).thenReturn(new SalesManagementDirectory.Access(false,Set.of("visible","ledger-only")));
        when(repository.capture(tenant,visit)).thenReturn(Optional.of(capture));service.history(visit,2,10,true,false);
        verify(access).requireVisibleVisit(tenant,visit,scope,"sales:visit-record:read");verify(repository).history(tenant,capture,scope,2,10,true);
    }
}
