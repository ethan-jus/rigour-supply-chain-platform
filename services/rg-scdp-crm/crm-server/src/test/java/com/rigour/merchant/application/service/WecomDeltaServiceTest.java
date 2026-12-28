package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.integration.api.v1.model.WecomDelta.*;
import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.context.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class WecomDeltaServiceTest {
    final UUID tenant=UUID.randomUUID();
    final String key=fenceKey("c","1","xa","scope");
    final WecomDeltaStore store=mock(WecomDeltaStore.class);
    final WecomFence fence=mock(WecomFence.class);
    final WecomFence.Resolver grants=mock(WecomFence.Resolver.class);
    final WecomDeltaService service=new WecomDeltaService(store,fence,grants,Set.of(tenant+"/"+key));
    final Request q=new Request(tenant.toString(),"c","1","xa","scope","1","user",2,1);
    final Message m=new Message(q,key,UUID.randomUUID(),7,Instant.now(),"edit_external_contact",1,"a".repeat(64),true);
    final CustomerFactV2 fact=new CustomerFactV2("00Ab","名称",null,Instant.ofEpochSecond(1),new Notes("备注",null,null,List.of()));
    final Command c=new Command(m,m.eventId(),UUID.randomUUID(),"员工",7,1,Instant.now(),fact.presence(),"FOLLOW_USER",fact);
    CallerIdentity actor(UUID id,String permission){
        return new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes()),id,null,null,UUID.randomUUID(),
                0,0,0,Set.of(),Set.of(permission));
    }
    @Test void tenantDedicatedPermissionAndDomainRequired(){
        try(var context=mockStatic(AuthorizationContext.class)){
            for(var user:List.of(actor(tenant,"crm:wecom:source-write"),actor(UUID.randomUUID(),WRITE))){
                context.when(AuthorizationContext::requireCurrent).thenReturn(user);
                assertThatThrownBy(()->service.accept(c)).isInstanceOf(AuthorizationDeniedException.class);
            }
            context.when(AuthorizationContext::requireCurrent).thenReturn(actor(tenant,WRITE));
            assertThatThrownBy(()->new WecomDeltaService(store,fence,grants,Set.of()).accept(c)).isInstanceOf(AuthorizationDeniedException.class);
            verifyNoInteractions(grants,store);
        }
    }
    @Test void resolveFailurePausesAndQuarantines(){
        try(var context=mockStatic(AuthorizationContext.class)){
            context.when(AuthorizationContext::requireCurrent).thenReturn(actor(tenant,WRITE));
            assertThat(service.accept(c).result()).isEqualTo("BLOCKED");
            verify(fence).pause(new Notice(tenant.toString(),key,2,true));
            verify(store).reject(eq(c),any(),eq("RECHECK"));
            verify(store,never()).apply(any(),any(),any());
        }
    }

    @Test void crmAcceptsOnlyTheSameSixtySecondWindowAsTheReader(){
        for(int offset:List.of(60,61)){
            var f=new CustomerFactV2("00Ab","名称",null,Instant.ofEpochSecond(c.observedAt().getEpochSecond()+offset),
                    new Notes(null,null,null,null,201));
            var cmd=new Command(m,m.eventId(),c.refreshId(),"员工",7,1,c.observedAt(),f.presence(),"FOLLOW_USER",f);
            if(offset==60)WecomDeltaService.validate(cmd);
            else assertThatThrownBy(()->WecomDeltaService.validate(cmd))
                    .isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);
        }
    }
}
