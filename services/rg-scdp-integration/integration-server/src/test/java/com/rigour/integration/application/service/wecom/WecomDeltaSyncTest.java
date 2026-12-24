package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.integration.api.v1.model.WecomDelta.*;
import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.api.v1.model.WecomScope.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.*;

class WecomDeltaSyncTest {
    final ScopeConfig.Domain d=new ScopeConfig.Domain(UUID.randomUUID(),"xa","西安","Corp","1","10","20",null,false,null);
    final Request q=new Request(d.tenant(),"Corp","1","xa",d.identityScope(),"1","007A",2,1);
    final String key=fenceKey(q.corpId(),q.agentId(),q.scopeId(),q.identityScope());
    final Message msg=new Message(q,key,UUID.randomUUID(),8,Instant.now(),"edit_external_contact",1,"a".repeat(64),true);
    final DeltaStore db=mock(DeltaStore.class);
    final EventStore events=mock(EventStore.class);
    final EmployeeScopeService access=mock(EmployeeScopeService.class);
    final DeltaSync.Source source=mock(DeltaSync.Source.class);
    final DeltaSync.Sink sink=mock(DeltaSync.Sink.class);
    final EventConfig config=new EventConfig();
    final DeltaSync service=new DeltaSync(db,events,null,access,source,sink,config,Set.of(d.tenant()+"/"+key));
    final CustomerFactV2 fact=new CustomerFactV2("Ext","昵称",null,Instant.ofEpochSecond(1),new Notes("备注",null,null,null));
    final UUID lease=UUID.randomUUID();
    @BeforeEach void setup(){
        config.setRoutes(List.of(new EventConfig.Route("a".repeat(32),d.tenantId(),"Corp","1","A",null,null,"K")));
        when(access.resolveCurrent(d,q)).thenReturn(new Decision(q,true,"OK",false,UUID.randomUUID(),2,1,Instant.now(),Instant.now().plusSeconds(30)));
        when(events.confirmed(d,2)).thenReturn(true);
        when(db.owns(eq(d),any())).thenReturn(true);
        when(source.read(d,"Ext","007A")).thenReturn(fact);
    }
    @Test void replayUsesOnlyFrozenResult(){
        var command=new Command(msg,msg.eventId(),UUID.randomUUID(),"员工",8,1,Instant.now(),fact.presence(),"FOLLOW_USER",fact);
        when(db.pending(eq(d),any())).thenReturn(command);
        when(sink.send(command)).thenReturn(null,new Ack(msg.eventId(),command.refreshId(),"APPLIED",1));
        assertThat(service.deliver(d,msg,"Ext",lease).committed()).isFalse();
        assertThat(service.deliver(d,msg,"Ext",lease).committed()).isTrue();
        verifyNoInteractions(source);
        verify(db).acknowledge(eq(d),any());
    }
    @Test void staleReadGetsIndependentRefresh(){
        assertThat(service.deliver(d,msg,"Ext",lease).error()).isEqualTo("REFRESH_REQUIRED");
        verify(db).freeze(eq(d),any(),any(),eq(fact),eq("K"));
        verifyNoInteractions(sink);
    }
    @Test void rateLimitAndRevocationDoNotCommit(){
        when(source.read(any(),any(),any())).thenThrow(new ScopeModels.Failure("RATE_LIMIT"));
        assertThat(service.deliver(d,msg,"Ext",lease).retryAfterSeconds()).isEqualTo(60);
        when(events.confirmed(d,2)).thenReturn(false);
        assertThat(service.deliver(d,msg,"Ext",lease).error()).isEqualTo("REVOKED");
        verifyNoInteractions(sink);
    }
    @Test void unconfiguredCityNeverFetches(){
        var hz=new ScopeConfig.Domain(d.tenantId(),"hz","杭州","Corp","1","11","21",null,false,null);
        assertThat(service.enabled(hz)).isFalse();
        assertThat(service.deliver(hz,msg,"Ext",lease).error()).isEqualTo("REVOKED");
        verifyNoInteractions(source,sink);
    }
}
