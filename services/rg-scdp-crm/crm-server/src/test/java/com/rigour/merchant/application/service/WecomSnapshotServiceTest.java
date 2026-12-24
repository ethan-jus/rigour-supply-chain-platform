package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class WecomSnapshotServiceTest {
    final UUID tenant=UUID.randomUUID();
    final Run r=new Run(new Request(tenant.toString(),"c","1","xa","scope","1","user",2,1),UUID.randomUUID(),1,0,"甲");
    final WecomSnapshotStore store=mock(WecomSnapshotStore.class);
    final WecomFence fence=mock(WecomFence.class);
    final WecomFence.Resolver grants=mock(WecomFence.Resolver.class);
    final WecomSnapshotService app=new WecomSnapshotService(store,fence,grants,Set.of(r.domain()),Set.of(),new MockEnvironment());
    final Call begin=new Call(r,Step.BEGIN,null,null,0,System.currentTimeMillis()+30000);
    CallerIdentity actor(UUID id,String permission){
        return new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes(("service:"+WecomDelivery.CLIENT).getBytes()),
                id,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(permission));
    }
    @Test void requireSameTenantAndDedicatedPermission(){
        try(var context=mockStatic(AuthorizationContext.class)){
            for(var user:List.of(actor(tenant,"crm:wecom:delta-write"),actor(UUID.randomUUID(),WRITE))){
                context.when(AuthorizationContext::requireCurrent).thenReturn(user);
                assertThatThrownBy(()->app.handle("begin",begin)).isInstanceOf(AuthorizationDeniedException.class);
            }
            context.when(AuthorizationContext::requireCurrent).thenReturn(actor(tenant,WRITE));
            var apply=new Call(r,Step.APPLY,null,null,1,begin.deadline());
            assertThatThrownBy(()->app.handle("apply",apply)).isInstanceOf(AuthorizationDeniedException.class);
            verifyNoInteractions(grants,store);
        }
    }
    @Test void lostResolverPausesDomain(){
        try(var context=mockStatic(AuthorizationContext.class)){
            context.when(AuthorizationContext::requireCurrent).thenReturn(actor(tenant,WRITE));
            when(grants.resolve(any())).thenThrow(new IllegalStateException());
            assertThatThrownBy(()->app.handle("begin",begin)).isInstanceOf(StateConflictException.class);
            org.mockito.Mockito.verify(fence).pause(new WecomDelivery.Notice(r.tenant(),r.scope(),2,true));
            verifyNoInteractions(store);
        }
    }
}
