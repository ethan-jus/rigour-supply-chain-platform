package com.rigour.merchant.application.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.merchant.api.v1.model.WecomModels.Snapshot;
import com.rigour.merchant.application.port.out.WecomFence;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WecomDeliveryServiceTest {
    private final WecomFence fence=mock(WecomFence.class);
    private final WecomFence.Resolver resolver=mock(WecomFence.Resolver.class);
    private final WecomService snapshots=mock(WecomService.class);
    private final UUID tenant=UUID.randomUUID();
    private final String key=fenceKey("Corp","1","xa","Org");
    private final CallerIdentity actor=new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes()),
            tenant,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(PERMISSION,"crm:wecom:source-write"));
    private WecomDeliveryService service(boolean allow){
        return new WecomDeliveryService(fence,resolver,snapshots,new ObjectMapper(),true,allow);
    }
    @Test void cutoverBlocksBothLegacyAndUnreleasedSnapshot(){
        assertThrows(StateConflictException.class,()->service(false).snapshot(null));
        assertThrows(StateConflictException.class,()->service(false).legacy(null));
        verifyNoInteractions(fence,resolver,snapshots);
    }
    @Test void scopeAndTenantMustMatchBeforeAccess(){
        var api=service(true);
        var q=new Request(tenant.toString(),"Corp","1","xa","Org","E","User",3,1);
        var notice=new Notice(q.tenantId(),key,3,true);
        var m=new Message(q,key,UUID.randomUUID(),1,Instant.now(),"SNAPSHOT",1,"a".repeat(64),false);
        try(var context=mockStatic(AuthorizationContext.class)){
            context.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            assertThrows(AuthorizationDeniedException.class,()->api.receive(new Notice(UUID.randomUUID().toString(),key,3,true)));
            verifyNoInteractions(fence);
            api.receive(notice);
            verify(fence).receive(notice);
            var wrong=new Snapshot(q.tenantId(),"Other","E","demo",1,Instant.now(),true,List.of());
            assertThrows(StateConflictException.class,()->api.snapshot(new WecomDeliveryService.Versioned(m,wrong)));
            verify(fence).pause(notice);
            verifyNoInteractions(resolver,snapshots);
        }
    }
}
