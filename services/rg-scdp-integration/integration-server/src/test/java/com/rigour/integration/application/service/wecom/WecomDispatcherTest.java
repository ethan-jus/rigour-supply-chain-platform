package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import com.rigour.integration.api.v1.model.WecomScope.*;
import com.rigour.shared.context.AuthorizationDeniedException;

class WecomDispatcherTest {
    final EventConfig config=new EventConfig();
    final ScopeConfig scopes=new ScopeConfig();
    final ScopeConfig.Domain d=new ScopeConfig.Domain(UUID.randomUUID(),"xa","西安","Corp","1","10","20",null,false,null);
    final EventStore store=mock(EventStore.class);
    final EmployeeScopeService access=mock(EmployeeScopeService.class);
    final EventEnvelope keys=mock(EventEnvelope.class);
    final EventDispatcher.Consumer consumer=mock(EventDispatcher.Consumer.class);
    final EventStore.Lease lease=new EventStore.Lease(UUID.randomUUID(),UUID.randomUUID(),d.key(),1,2,1,1,"edit_external_contact",
            "hash","V1",new byte[0],1,true);
    EventDispatcher worker(boolean ready){
        scopes.setDomains(List.of(d));scopes.setDownstreamEnabled(true);
        config.setNotifyCrm(true);config.setConsume(true);
        if(ready)when(consumer.enabled(d)).thenReturn(true);
        when(keys.open(any(),any(),any())).thenReturn(new EventEnvelope.Content("1","007A","ext"));
        when(store.owns(d,lease)).thenReturn(true);
        when(store.claim(d,true)).thenReturn(lease);
        when(store.confirmed(eq(d),anyLong())).thenReturn(true);
        when(store.current(d,"007A")).thenReturn(new EventStore.Binding("1",1,2,false));
        when(access.resolveCurrent(eq(d),any())).thenAnswer(call->{
            Request q=call.getArgument(1);
            return new Decision(q,true,"OK",false,UUID.randomUUID(),q.generation(),2,Instant.now(),Instant.now().plusSeconds(29));
        });
        return new EventDispatcher(config,scopes,access,store,keys,n->false,ready?Optional.of(consumer):Optional.empty());
    }
    @Test void absentAdapterNeverClaims(){
        worker(false).dispatch();
        verify(store,never()).claim(any(),anyBoolean());
        verifyNoInteractions(keys,consumer);
    }
    @Test void currentGenerationDriftQueuesSeparateRefreshOnly(){
        var worker=worker(true);
        when(store.current(d,"007A")).thenReturn(new EventStore.Binding("1",3,2,false));
        worker.dispatch();
        verify(store).finish(eq(d),eq(lease),eq("REFRESH_REQUIRED"),anyInt(),eq(3L));
        verify(consumer,never()).deliver(any(),any(),any(),any());
    }
    @Test void changedIdentityOrRevisionIsNotReassigned(){
        var worker=worker(true);
        when(store.current(d,"007A")).thenReturn(new EventStore.Binding("2",3,3,false));
        worker.dispatch();
        verify(store).finish(eq(d),eq(lease),eq("REVOKED"),anyInt(),anyLong());
        verify(consumer,never()).deliver(any(),any(),any(),any());
    }
    @Test void onlyAcknowledgedCommitCompletesAndDelayIsHonored(){
        var worker=worker(true);
        when(consumer.deliver(eq(d),any(),eq("ext"),eq(lease.token()))).thenReturn(new EventDispatcher.Receipt(lease.id(),false,120),
                new EventDispatcher.Receipt(lease.id(),true,0));
        worker.dispatch();
        verify(store).finish(d,lease,"THROTTLED",120,1);
        worker.dispatch();
        verify(store).finish(eq(d),eq(lease),eq("APPLIED"),anyInt(),eq(1L));
    }
    @Test void expiredDuringLookupNeverCallsAdapter(){
        var worker=worker(true);
        when(store.owns(d,lease)).thenReturn(false);
        worker.dispatch();
        verify(consumer,never()).deliver(any(),any(),any(),any());
        verify(store,never()).finish(any(),any(),any(),anyInt(),anyLong());
    }
    @Test void untrustedOperationsDenied(){
        worker(false);
        config.setRetry(true);
        var admin=new EventAdmin(store,scopes,config);
        for(boolean dismiss:new boolean[]{false,true}){
            assertThatThrownBy(()->admin.operate(lease.id(),new EventStore.Action("xa",UUID.randomUUID(),1,"reason","ticket",true),dismiss))
                    .isInstanceOf(AuthorizationDeniedException.class);
        }
        verify(store,never()).command(any(),any(),any(),any(),anyBoolean());
    }
}
