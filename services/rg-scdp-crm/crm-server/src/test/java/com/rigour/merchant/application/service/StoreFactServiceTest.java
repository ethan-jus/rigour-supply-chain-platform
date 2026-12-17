package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.StoreOrderResult;
import com.rigour.merchant.application.port.out.StoreFactStore;
import com.rigour.shared.context.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;

class StoreFactServiceTest {
    final String tenant=UUID.randomUUID().toString();
    final Instant now=Instant.parse("2026-11-06T02:00:00Z");
    final StoreFactStore store=mock(StoreFactStore.class);
    final StoreFactService service=new StoreFactService(store,Clock.fixed(now,ZoneOffset.UTC));
    StoreOrderResult result(){return new StoreOrderResult(tenant,"10","20","30","40","request",1,"COMPLETED","SUBMITTED",false,BigDecimal.TEN,now,null,now);}
    void caller(String scope,String callerTenant,Set<String> permissions)throws Exception{
        var setter=AuthorizationContext.class.getDeclaredMethod("set",CallerIdentity.class);setter.setAccessible(true);
        UUID principal=UUID.randomUUID();
        setter.invoke(null,new CallerIdentity(scope,principal,UUID.fromString(callerTenant),"TENANT".equals(scope)?principal:null,null,UUID.randomUUID(),1,1,"TENANT".equals(scope)?1:0,Set.of(),permissions));
    }
    @Test void acceptsLegacyOfflineCancellationButNotOtherContradictoryInterruptions() throws Exception {
        caller("SERVICE",tenant,Set.of("crm:store:visit-source-write"));
        var event=mock(com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence.class);
        when(event.tenantId()).thenReturn(tenant);
        when(event.storeId()).thenReturn("1"); when(event.ownershipId()).thenReturn("2"); when(event.visitId()).thenReturn("3");
        when(event.captureRef()).thenReturn("capture"); when(event.employeeCode()).thenReturn("emp");
        when(event.policyId()).thenReturn("policy"); when(event.revision()).thenReturn(28L);
        when(event.checkedInAt()).thenReturn(now.minusSeconds(120)); when(event.checkedAt()).thenReturn(now);
        when(event.checkedOutAt()).thenReturn(now.minusSeconds(60)); when(event.cancelledAt()).thenReturn(now);
        when(event.cancellationReason()).thenReturn("用户取消拜访"); when(event.interruptionReason()).thenReturn("OFFLINE_CHECKOUT");
        service.evidence(event);
        verify(store).acceptEvidence(event,now);
        when(event.interruptionReason()).thenReturn("PERMISSION_LOST");
        assertThatThrownBy(()->service.evidence(event)).hasMessageContaining("作业截止");
        when(event.interruptionReason()).thenReturn("OFFLINE_CHECKOUT"); when(event.submittedAt()).thenReturn(now);
        assertThatThrownBy(()->service.evidence(event)).hasMessageContaining("取消拜访");
    }
    @AfterEach void clear()throws Exception{var method=AuthorizationContext.class.getDeclaredMethod("clear");method.setAccessible(true);method.invoke(null);}
    @Test void sourcePermissionCannotBeUsedByTenantOrAcrossTenants()throws Exception{
        caller("TENANT",tenant,Set.of("crm:store:order-source-write"));
        assertThatThrownBy(()->service.order(result())).isInstanceOf(AuthorizationDeniedException.class);
        caller("SERVICE",UUID.randomUUID().toString(),Set.of("crm:store:order-source-write"));
        assertThatThrownBy(()->service.order(result())).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
    }
    @Test void visitSourceCannotWriteOrderFacts()throws Exception{
        caller("SERVICE",tenant,Set.of("crm:store:visit-source-write"));
        assertThatThrownBy(()->service.order(result())).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
    }
    @Test void authorizedSourceWritesOnlyItsTenant()throws Exception{
        caller("SERVICE",tenant,Set.of("crm:store:order-source-write"));
        service.order(result());verify(store).acceptOrder(result(),now);
    }
}
