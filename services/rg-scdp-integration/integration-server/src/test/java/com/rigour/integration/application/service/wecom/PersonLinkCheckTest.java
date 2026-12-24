package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.api.v1.model.WecomScope;
import com.rigour.shared.context.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class PersonLinkCheckTest {
    @Test void requiresFixedCallerFreshEmployeeAndStableBinding(){
        var tenant=UUID.randomUUID();
        var domain=new ScopeConfig.Domain(tenant,"xa","西安","Corp","1","10","20",null,true,null);
        var config=new ScopeConfig();
        config.setDomains(List.of(domain));
        config.setDownstreamEnabled(true);
        var staff=mock(ScopeStore.class);
        var events=mock(EventStore.class);
        var verifier=mock(EmployeeScopeService.class);
        var key=Base64.getEncoder().encodeToString(new byte[32]);
        var check=new PersonLinkCheck(config,staff,events,verifier,new MockEnvironment().withProperty(KEY,key));
        var scope=WecomDelivery.fenceKey("Corp","1","xa",domain.identityScope());
        var proof=new Check(domain.tenant(),scope,domain.identityScope(),3,"1",ScopeConfig.hash("u"),2,
                "a".repeat(64),UUID.randomUUID(),System.currentTimeMillis()+20000);
        var body=sign(CHECK,domain.tenant(),new ObjectMapper().writeValueAsBytes(proof),key);
        var crm=UUID.nameUUIDFromBytes(("service:"+WecomScope.CRM).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",UUID.randomUUID(),tenant,
                    null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(VERIFY)));
            assertThatThrownBy(()->check.verify(body)).isInstanceOf(AuthorizationDeniedException.class);
            auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",crm,tenant,
                    null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(VERIFY)));
            assertThatThrownBy(()->check.verify(sign(PATH,domain.tenant(),body.body(),key))).isInstanceOf(AuthorizationDeniedException.class);
            verifyNoInteractions(verifier);
            when(staff.bindings(domain)).thenReturn(Map.of("1",new ScopeModels.Binding("u",2)));
            var active=new EventStore.Binding("1",3,2,false);
            when(events.current(domain,"u")).thenReturn(active,active,active,new EventStore.Binding("1",4,2,true));
            when(events.confirmed(domain,3)).thenReturn(true);
            when(verifier.resolveCurrent(eq(domain),any())).thenReturn(new WecomScope.Decision(null,true,"OK",false,
                    UUID.randomUUID(),3,2,Instant.now(),Instant.now().plusSeconds(30)));
            var ack=check.verify(body);
            assertThat(ack.result()).isEqualTo("VERIFIED");
            assertThat(valid(CHECK,body,ack,key)).isTrue();
            assertThatThrownBy(()->check.verify(body)).isInstanceOf(AuthorizationDeniedException.class);
            verify(verifier,times(2)).resolveCurrent(eq(domain),any());
        }
    }
}
