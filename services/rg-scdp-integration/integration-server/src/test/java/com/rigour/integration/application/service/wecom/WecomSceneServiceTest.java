package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.api.v1.model.WecomScope;
import com.rigour.integration.application.service.wecom.SceneStore.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class WecomSceneServiceTest {
    @Test void checksSalesPrincipalGateAndPostCreateRevocation(){
        var tenant=UUID.randomUUID();
        var d=new ScopeConfig.Domain(tenant,"xa","西安","Corp","1","10","20",null,true,null);
        var scopes=new ScopeConfig();
        scopes.setDomains(List.of(d));scopes.setDownstreamEnabled(true);
        var cfg=new EventConfig();
        cfg.setEnabled(true);cfg.setConsume(true);cfg.setNotifyCrm(true);
        cfg.setRoutes(List.of(new EventConfig.Route("a".repeat(32),tenant,"Corp","1","A",null,null,"K")));
        var store=mock(SceneStore.class);
        var source=mock(Provider.class);
        var staff=mock(ScopeStore.class);
        var events=mock(EventStore.class);
        var verifier=mock(EmployeeScopeService.class);
        var key=Base64.getEncoder().encodeToString(new byte[32]);
        var env=new MockEnvironment().withProperty("WECOM_SCENE_TRANSPORT_KEY",key);
        var prefix=tenant+"/"+WecomDelivery.fenceKey("Corp","1","xa",d.identityScope())+"/";
        var flags=new HashSet<String>();
        var service=new WecomSceneService(scopes,cfg,events,verifier,staff,store,source,env,flags,1);
        var visit=new Visit(d.tenant(),"actor","1","2","3","4",UUID.randomUUID(),System.currentTimeMillis()+25000);
        var c=new Call(visit,Action.CREATE,UUID.randomUUID(),null,null,null,null,visit.cutoff());
        var body=new Encrypted(RecordEnvelope.seal(key,PATH+tenant,new ObjectMapper().writeValueAsBytes(c)));
        var a=new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes(("service:"+SALES).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                tenant,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(PERMISSION));
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(a);
            assertThatThrownBy(()->service.handle(body)).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->service.report("xa")).isInstanceOf(AuthorizationDeniedException.class);
            verifyNoInteractions(store,source);
            flags.add(prefix+"show");flags.add(prefix+"create");
            when(staff.bindings(d)).thenReturn(Map.of("1",new ScopeModels.Binding("u",2)));
            when(events.current(d,"u")).thenReturn(new EventStore.Binding("1",3,2,false),new EventStore.Binding("1",4,2,true));
            when(events.confirmed(d,3)).thenReturn(true);
            when(verifier.resolveCurrent(eq(d),any())).thenReturn(new WecomScope.Decision(null,true,"OK",false,
                    UUID.randomUUID(),3,2,Instant.now(),Instant.now().plusSeconds(30)));
            var id=UUID.randomUUID();
            var r=new Receipt("id","url","stateHash","employeeHash");
            when(store.reserve(eq(c),any(),eq(1),anyLong())).thenReturn(new Slot(id,"CREATING",visit.cutoff(),"state",null));
            when(source.create(any(),eq("state"))).thenReturn(r);
            when(store.finish(any(),eq(id),eq(r),eq(false),anyLong())).thenReturn(new Slot(null,"EXPIRED",0,null,null));
            assertThatThrownBy(()->service.handle(body)).isInstanceOf(AuthorizationDeniedException.class);
            verify(store).finish(any(),eq(id),eq(r),eq(false),anyLong());
            verify(source).create(any(),eq("state"));
            verify(source,never()).image(any());
            auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",UUID.randomUUID(),tenant,
                    null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(PERMISSION)));
            assertThatThrownBy(()->service.handle(body)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }
}
