package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.integration.application.service.wecom.SnapshotJournal.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.integration.api.v1.model.WecomSnapshot;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.ObjectMapper;

class WecomSnapshotSyncTest {
    final ScopeConfig.Domain d=new ScopeConfig.Domain(UUID.randomUUID(),"xa","西安","Corp","1","10","20",null,true,null);
    final Request q=new Request(d.tenant(),"Corp","1","xa",d.identityScope(),"1","007A",2,1);
    final Staff staff=new Staff(q,"甲");
    final Run r=new Run(q,UUID.randomUUID(),1,0,"甲");
    final Set<String> domains=Set.of(r.domain());
    final SnapshotJournal db=mock(SnapshotJournal.class);
    final SnapshotSync.Session api=mock(SnapshotSync.Session.class);
    final SnapshotSync.Sink client=mock(SnapshotSync.Sink.class);
    final DeltaStore versions=mock(DeltaStore.class);
    final DeltaSync delta=mock(DeltaSync.class);
    final Listing one=new Listing("","",List.of("A"));
    final EventConfig config=new EventConfig();
    final SnapshotSync service=new SnapshotSync(db,versions,delta,(domain,user)->api,client,new ScopeConfig(),config,
            domains,domains,domains,domains,domains);
    @BeforeEach void prepare(){
        config.setRoutes(List.of(new EventConfig.Route("a".repeat(32),d.tenantId(),"Corp","1","A",null,null,"K")));
        when(delta.allowed(d,q)).thenReturn(true);
        when(db.start(d,staff,"MANUAL")).thenReturn(r);
        when(api.roster()).thenReturn("ok");
        when(client.send(any())).thenAnswer(inv->new Reply(hash(inv.getArgument(0)),"FETCHING",0,hash(r),List.of(),null));
    }
    void run(){service.sync(d,staff,"MANUAL");}
    @Test void cannotReuseSignatureAcrossRunOrCall(){
        String key=Base64.getEncoder().encodeToString(new byte[32]);
        var c=new Call(r,Step.BEGIN,null,null,0,100);
        var reply=new Reply(hash(c),"FETCHING",0,hash(r),List.of(),null);
        var signed=new Signed(reply,sign(reply,key));
        var json=new ObjectMapper();
        assertThat(WecomSnapshot.verify(c,json.readValue(json.writeValueAsBytes(signed),Signed.class),key)).isEqualTo(reply);
        assertThatThrownBy(()->WecomSnapshot.verify(new Call(r,Step.STATUS,null,null,0,100),signed,key))
                .hasMessage("INVALID_SNAPSHOT_RECEIPT");
        assertThatThrownBy(()->WecomSnapshot.verify(c,new Signed(reply,"wrong"),key)).hasMessage("INVALID_SNAPSHOT_RECEIPT");
    }
    @Test void listLoopNeverSeals(){
        when(api.page("")).thenReturn(new Listing("","c",List.of("A")));
        when(api.page("c")).thenReturn(new Listing("c","c",List.of("a")));
        assertThatThrownBy(this::run).hasMessage("CURSOR_LOOP");
        verify(db,never()).seal(any(),any());
    }
    @Test void emptyCannotHidePreviouslyActive(){
        when(api.page("")).thenReturn(new Listing("","",List.of()));
        when(client.send(any())).thenReturn(new Reply("","FETCHING",0,hash(r),List.of(new Prior("unknown",1)),null));
        assertThatThrownBy(this::run).hasMessage("MISSING_UNVERIFIED");
        verify(db,never()).seal(any(),any());
    }
    @Test void throttleDoesNotAdvance(){
        when(api.page("")).thenThrow(new ScopeModels.Failure("RATE_LIMIT"));
        assertThatThrownBy(this::run).hasMessage("RATE_LIMIT");
        verify(db).stop(r,"RATE_LIMIT");
        verify(db,never()).complete(any());
    }
    @Test void sameSecondDeletionOrMissingEvidenceNeverCloses(){
        var gap=new Gap("A","del_follow_user",10,1,"h",false);
        assertThatThrownBy(()->SnapshotSync.removal(gap,10,Instant.now())).hasMessage("MISSING_UNVERIFIED");
        assertThatThrownBy(()->SnapshotSync.removal(null,0,Instant.now())).hasMessage("MISSING_UNVERIFIED");
        assertThat(SnapshotSync.removal(gap,1,Instant.now()).deletedAt()).isEqualTo(10);
    }
    @Test void retryPageAndRecoverLostAcknowledgementsByStatus(){
        var fact=new CustomerFactV2("A","名字",null,Instant.ofEpochSecond(1),new Notes(null,null,null,List.of()));
        when(api.page("")).thenThrow(new ScopeModels.Failure("WECOM_UNAVAILABLE")).thenReturn(one);
        when(versions.before(d,"A")).thenReturn(new DeltaStore.Stamp("k","c",0,0));
        when(api.read("A")).thenReturn(fact);
        var page=new java.util.concurrent.atomic.AtomicReference<Page>();
        when(client.send(any())).thenAnswer(inv->{
            Call c=inv.getArgument(0);
            if(c.step()==Step.APPLY || c.step()==Step.COMPLETE)throw new IllegalStateException("lost");
            if(c.step()==Step.PAGE)page.set(c.page());
            String state=switch(c.step()){
                case SEAL -> "SEALED";
                case STATUS -> c.number()==0?"COMPLETE":"APPLYING";
                default -> "FETCHING";
            };
            var p=page.get();
            return new Reply(hash(c),state,p==null?0:1,p==null?hash(r):hash(p),List.of(),
                    p==null?null:new Proof(hash(r),p.item().identity(r),1,1,"UPDATED",hash(p)));
        });
        when(db.seal(eq(r),any())).thenAnswer(inv->new Seal(1,hash(page.get()),0,inv.getArgument(1)));
        when(db.load(r,1)).thenAnswer(inv->page.get());
        when(db.replay(eq(r),any())).thenReturn(true);
        run();
        verify(client,times(2)).send(argThat(c->c.step()==Step.STATUS));
        verify(db).complete(r);
    }
}
