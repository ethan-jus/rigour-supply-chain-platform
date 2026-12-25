package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class StoreMatchServiceTest {
    private final UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
    private final AdminDivisionCatalog catalog=new AdminDivisionCatalog("V1","fixture","test",List.of(
            new AdminDivisionCatalog.Node("610100","西安市","PREFECTURE","610000",null),
            new AdminDivisionCatalog.Node("610102","新城区","COUNTY","610100",null)));
    private Batch batch(Ref... refs){return new Batch(tenant,id,SOURCE,"610100","V1",1,RULE,List.of(refs));}
    private Ref ref(long start,long end){return new Ref(id,1,"0".repeat(64),"610102",start,end,start,3,null,null);}
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"110000","120000","310000","500000","420000"})
    void municipalityDistrictsAreNotStandaloneCities(String province){
        boolean directCounty=province.equals("420000");
        String county=directCounty?"429004":province.substring(0,2)+"0101";
        var divisions=new AdminDivisionCatalog("V1","fixture","test",List.of(
                new AdminDivisionCatalog.Node(province,"省级地区","PROVINCE",null,null),
                new AdminDivisionCatalog.Node(county,"区县","COUNTY",province,null)));
        var refs=List.of(new Ref(id,1,"0".repeat(64),county,0,10,0,1,null,null));
        var valid=new Batch(tenant,id,SOURCE,directCounty?county:province,"V1",1,RULE,refs);
        StoreMatchService.validate(valid,divisions);
        var wrong=new Batch(tenant,id,SOURCE,directCounty?province:county,"V1",1,RULE,refs);
        assertThatThrownBy(()->StoreMatchService.validate(wrong,divisions)).isInstanceOf(RequestValidationException.class);
    }
    @Test void requireDisjointOrderedIntervalsAndKnownRegions(){
        StoreMatchService.validate(batch(ref(0,10),ref(10,20)),catalog);
        for(var b:List.of(batch(),batch(ref(0,0)),batch(ref(0,10),ref(9,20)),
                batch(new Ref(id,1,"0".repeat(64),"330105",0,1,0,1,null,null))))
            assertThatThrownBy(()->StoreMatchService.validate(b,catalog)).isInstanceOf(RequestValidationException.class);
    }
    @Test void readRevalidatesIdentityEmploymentAndVersionAcrossBothActions(){
        var store=mock(StoreMatchStore.class);
        var pools=mock(StorePoolService.class);
        var flags=new HashSet<String>();
        var service=new StoreMatchService(store,mock(StoreReferenceClient.class),pools,new MockEnvironment(),flags);
        String library="crm:store:library-read";
        var actor=new CallerIdentity("TENANT",id,tenant,id,null,id,0,0,0,Set.of(),Set.of(READ,library));
        when(pools.scope(READ)).thenReturn(scope(READ,1,"2"));
        when(pools.scope(library)).thenReturn(scope(library,2,"2"),scope(library,1,null),scope(library,1,"2"));
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            for(int i=0;i<2;i++)assertThatThrownBy(()->service.list("610100","ALL",1,20)).isInstanceOf(AuthorizationDeniedException.class);
            assertThat(service.list("610100","ALL",1,20).watermark()).isNull();
            verify(store,never()).read(any(),any(),any(),any(),anyInt(),anyInt());
            flags.add(tenant+"/610100/"+SOURCE+"/read");
            when(store.read(any(),any(),any(),any(),anyInt(),anyInt())).thenReturn(new Page(RULE,"23",0,List.of()));
            assertThat(service.list("610100","ALL",1,20).watermark()).isEqualTo("23");
        }
    }
    private StoreScope scope(String action,long version,String employee){
        return new StoreScope(new com.rigour.tenant.iam.api.v1.model.StoreAccessView(tenant.toString(),id.toString(),action,
                version,employee,"E2","测试","1",Set.of(action),List.of(new com.rigour.tenant.iam.api.v1.model.StoreAccessView.Grant("ALL",List.of(),false,true,List.of())),false,List.of()),catalog,Map.of());
    }
    @Test void requireExactServicePermissionSignatureTenantAndEnabledDomain(){
        var store=mock(StoreMatchStore.class);
        var client=mock(StoreReferenceClient.class);
        var flags=new HashSet<String>();
        var key=Base64.getEncoder().encodeToString(new byte[32]);
        var service=new StoreMatchService(store,client,mock(StorePoolService.class),
                new MockEnvironment().withProperty("CRM_MATCH_BATCH_KEY",key),flags);
        var b=batch(ref(0,1));
        var signed=sign(tenant,new ObjectMapper().writeValueAsBytes(b),key);
        var principal=UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8));
        var actor=new CallerIdentity("SERVICE",principal,tenant,null,null,id,0,0,0,Set.of(),Set.of(SUBMIT));
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            assertThatThrownBy(()->service.run(signed)).isInstanceOf(AuthorizationDeniedException.class);
            flags.add(tenant+"/610100/"+SOURCE+"/generate");
            assertThatThrownBy(()->service.list("610100","ALL",1,20)).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->service.run(sign(id,signed.manifest(),key))).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->service.run(new Submission(tenant,signed.manifest(),signed.digest(),"0".repeat(64))))
                    .isInstanceOf(AuthorizationDeniedException.class);
            for(var caller:List.of(new CallerIdentity("SERVICE",id,tenant,null,null,id,0,0,0,Set.of(),Set.of(SUBMIT)),
                    new CallerIdentity("SERVICE",principal,tenant,null,null,id,0,0,0,Set.of(),Set.of()))){
                auth.when(AuthorizationContext::requireCurrent).thenReturn(caller);
                assertThatThrownBy(()->service.run(signed)).isInstanceOf(AuthorizationDeniedException.class);
            }
            verifyNoInteractions(client);
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            when(client.divisions()).thenReturn(catalog);
            when(store.completed(b,signed.digest())).thenReturn(true);
            assertThat(service.run(signed)).isEqualTo(receipt(tenant,id,signed.digest(),1,key));
            verify(store,never()).index(any(),any());
            flags.clear();
            assertThatThrownBy(()->service.run(signed)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }
}
