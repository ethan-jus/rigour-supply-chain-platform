package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class PersonLinkServiceTest {
    private final UUID tenant=UUID.randomUUID(),actor=UUID.randomUUID();
    private final PersonLinkStore store=mock(PersonLinkStore.class);
    private final StorePoolService pools=mock(StorePoolService.class);
    private final PersonLinkStore.Verifier live=mock(PersonLinkStore.Verifier.class);
    private final String key=Base64.getEncoder().encodeToString(new byte[32]);
    private final PersonLinkService service=new PersonLinkService(store,pools,live,mock(StoreMatchStore.class),
            new MockEnvironment().withProperty(KEY,key));
    private StoreScope scope(String action,long version){
        return new StoreScope(new com.rigour.tenant.iam.api.v1.model.StoreAccessView(tenant.toString(),actor.toString(),
                action,version,"2","E2","测试","1",Set.of(action),List.of(),false,List.of()),
                new AdminDivisionCatalog("V1","fixture","test",List.of()),Map.of());
    }
    @Test void noEmployeeCanReadWithoutAnyWriteGrantAndForeignTenantIsRejected(){
        var cases=mock(ReviewCaseStore.class);
        var audits=mock(StoreMatchStore.class);
        var reviews=new ReviewCaseService(cases,audits,service,pools,Set.of());
        var corrections=mock(CorrectionStore.class);
        var correction=new CorrectionService(corrections,service,audits);
        var flags=new HashSet<String>();
        var matches=new StoreMatchService(audits,null,pools,new MockEnvironment(),flags);
        var permissions=Set.of("crm:match:read","crm:match:case-read","crm:store:library-read","crm:pool:private-read",
                "crm:store:wecom-status","crm:store:wecom-identity","crm:match:correct-preview");
        when(pools.scope(anyString())).thenAnswer(call->{
            String action=call.getArgument(0);
            if(!permissions.contains(action))throw new AuthorizationDeniedException(action);
            var grant=new com.rigour.tenant.iam.api.v1.model.StoreAccessView.Grant("ALL",List.of(),false,true,List.of());
            return new StoreScope(new com.rigour.tenant.iam.api.v1.model.StoreAccessView(tenant.toString(),actor.toString(),
                    action,1,null,null,null,null,permissions,List.of(grant),false,List.of()),
                    new AdminDivisionCatalog("V1","fixture","test",List.of(
                            new AdminDivisionCatalog.Node("610100","西安市","PREFECTURE","610000",null))),Map.of());
        });
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("TENANT",actor,tenant,actor,null,
                    actor,0,0,0,Set.of(),permissions));
            auth.when(()->AuthorizationContext.hasPermission(anyString())).thenAnswer(c->permissions.contains(c.getArgument(0)));
            assertThat(service.list("1","ALL","FRIENDS",null,null).message()).contains("未绑定业务员工");
            service.list("1","ALL","VISITS",null,null);
            verify(store).options(argThat(r->r.readOnly()),eq("VISITS"),isNull(),isNull());
            reviews.list("ALL",null,null,"ALL",1,20);
            verify(cases).list(argThat(r->r.readOnly()),isNull(),isNull(),eq("ALL"),eq(1),eq(20),eq(false));
            assertThat(reviews.list("MINE",null,null,"ALL",1,20).items()).isEmpty();
            assertThat(reviews.list("SOURCE",null,"610100","ALL",1,20).status()).isEqualTo("DISABLED");
            assertThat(matches.list("610100","ALL",1,20).status()).isEqualTo("DISABLED");
            assertThatThrownBy(()->matches.list("330100","ALL",1,20)).isInstanceOf(AuthorizationDeniedException.class);
            correction.list("1");
            verify(corrections).list(argThat(r->r.readOnly()));
            assertThatThrownBy(()->service.rights("1","ALL")).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->reviews.export("ALL",null,null,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
            auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("TENANT",actor,UUID.randomUUID(),actor,null,
                    actor,0,0,0,Set.of(),permissions));
            assertThatThrownBy(()->correction.list("1")).isInstanceOf(AuthorizationDeniedException.class);
        }
    }

    @Test void secondIamCheckAfterLiveVerificationAndNoLeaseOnlyFallback(){
        var cmd=new Command(UUID.randomUUID().toString(),"7","MINE","12",null,"a".repeat(64),null,null,null,"姓名","经理","本人已核实");
        var proof=new Check(tenant.toString(),"s","d",1,"2","h",1,"cmd",UUID.randomUUID(),System.currentTimeMillis()+20000);
        when(store.prepare(any(),eq(cmd))).thenReturn(proof);
        when(pools.scope(anyString())).thenAnswer(call->scope(call.getArgument(0),1));
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("TENANT",actor,tenant,actor,null,
                    actor,0,0,0,Set.of(),Set.of(CONFIRM)));
            auth.when(()->AuthorizationContext.hasPermission(CONFIRM)).thenReturn(true);
            when(live.send(any())).thenAnswer(call->receipt(PATH,call.getArgument(0),"VERIFIED",proof.deadline(),key));
            assertThatThrownBy(()->service.confirm(cmd)).isInstanceOf(AuthorizationDeniedException.class);
            doAnswer(call->{
                when(pools.scope(CONFIRM)).thenReturn(scope(CONFIRM,2));
                return receipt(CHECK,call.getArgument(0),"VERIFIED",proof.deadline(),key);
            }).when(live).send(any());
            assertThatThrownBy(()->service.confirm(cmd)).isInstanceOf(AuthorizationDeniedException.class);
            verify(store,never()).confirm(any(),any(),any(),anyLong());
            verify(live,times(2)).send(any());
        }
    }
    @Test void serviceIdentityAndTenantMustMatchAndAckBindsToOriginalBody(){
        var v=new WecomScene.Visit(tenant.toString(),actor.toString(),"2","3","4","5",actor,1);
        var s=new Selection(actor,1,v,"scope",1,1,"hash","6","FRIENDS",null,1,"a".repeat(64));
        var body=sign(PATH,v.tenant(),new ObjectMapper().writeValueAsBytes(s),key);
        var id=UUID.nameUUIDFromBytes(("service:"+WecomScene.SALES).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(store.receive(eq(s),anyString())).thenReturn("RECEIVED");
        try(var auth=mockStatic(AuthorizationContext.class)){
            for(var caller:List.of(actor,id)){
                auth.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",caller,tenant,null,null,
                        actor,0,0,0,Set.of(),Set.of(ACCEPT)));
                if(caller.equals(actor))assertThatThrownBy(()->service.receive(body)).isInstanceOf(AuthorizationDeniedException.class);
                else{
                    var foreign=sign(PATH,actor.toString(),body.body(),key);
                    assertThatThrownBy(()->service.receive(foreign)).isInstanceOf(AuthorizationDeniedException.class);
                    var ack=service.receive(body);
                    assertThat(valid(PATH,body,ack,key)).isTrue();
                    assertThat(valid(PATH,foreign,ack,key)).isFalse();
                }
            }
            verify(store).receive(eq(s),anyString());
        }
    }
}
