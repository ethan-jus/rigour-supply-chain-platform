package com.rigour.merchant.application.service;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.WecomModels.*;
import com.rigour.merchant.application.port.out.WecomStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;

class WecomServiceTest {
    final String tenant=UUID.randomUUID().toString(); final Instant now=Instant.parse("2026-11-17T08:00:00Z");
    final WecomStore store=mock(WecomStore.class); final StorePoolService pools=mock(StorePoolService.class);
    final WecomService service=new WecomService(pools,store,Clock.fixed(now,ZoneOffset.UTC));
    @Test void personalContactWindowIsClosedInShanghaiAndCannotRequestAnotherSeller(){
        StoreScope rights=mock(StoreScope.class,RETURNS_DEEP_STUBS);
        when(rights.access().employeeId()).thenReturn("seller");
        when(pools.scope("crm:pool:private-read")).thenReturn(rights);
        var selected=new WecomStore.Period(LocalDate.of(2026,1,1),LocalDate.of(2026,11,17));
        assertThat(selected.start()).isEqualTo(Instant.parse("2025-12-31T16:00:00Z"));
        assertThat(selected.until()).isEqualTo(Instant.parse("2026-11-17T16:00:00Z"));
        service.summary("MINE","2026-01-01","2026-11-17");
        verify(store).summary(rights,true,Instant.parse("2026-10-31T16:00:00Z"),now,selected);
        for(var filter:List.of("ALL","LINKED","PENDING","ADDED")){
            service.query(new ContactQuery(filter," 店长 ","2026-01-01","2026-11-17","9",20));
            verify(store).list(rights,true,new WecomStore.Search(filter,"店长",selected),"9",20);
        }
        for(String[] pair:List.of(new String[]{"2025-12-31","2026-01-01"},new String[]{"2026-01-01","2026-11-18"},
                new String[]{"2026-03-01","2026-02-28"},new String[]{"2026-02-29","2026-05-01"},new String[]{null,"2026-05-01"})){
            assertThatThrownBy(()->service.summary("MINE",pair[0],pair[1])).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(()->service.query(new ContactQuery("ADDED","",pair[0],pair[1],null,20))).isInstanceOf(RuntimeException.class);
        }
        for(var input:List.of(new ContactQuery("OTHER","","2026-01-01","2026-11-17",null,20),
                new ContactQuery("ALL","x".repeat(101),"2026-01-01","2026-11-17",null,20),
                new ContactQuery("ALL","","2026-01-01","2026-11-17","xxx",10),
                new ContactQuery("ALL","","2026-01-01","2026-11-17",null,101)))
            assertThatThrownBy(()->service.query(input)).isInstanceOf(RequestValidationException.class);
        verifyNoMoreInteractions(store);
    }
    Snapshot snapshot(boolean complete){return new Snapshot(tenant,"corp:app","2","销售",1,now,complete,List.of(new CustomerFact("external","客户",now,"BASELINE")));}
    void caller(String scope,String callerTenant,Set<String> permissions)throws Exception{
        var setter=AuthorizationContext.class.getDeclaredMethod("set",CallerIdentity.class);setter.setAccessible(true);var principal=UUID.randomUUID();
        setter.invoke(null,new CallerIdentity(scope,principal,UUID.fromString(callerTenant),"TENANT".equals(scope)?principal:null,null,UUID.randomUUID(),1,1,"TENANT".equals(scope)?1:0,Set.of(),permissions));
    }
    @AfterEach void clear()throws Exception{var method=AuthorizationContext.class.getDeclaredMethod("clear");method.setAccessible(true);method.invoke(null);}
    @Test void manuallyGrantedSourcePermissionNeverLetsASalesUserForgeWecom()throws Exception{
        caller("TENANT",tenant,Set.of("crm:wecom:source-write"));assertThatThrownBy(()->service.accept(snapshot(true))).isInstanceOf(AuthorizationDeniedException.class);
        caller("SERVICE",UUID.randomUUID().toString(),Set.of("crm:wecom:source-write"));assertThatThrownBy(()->service.accept(snapshot(true))).isInstanceOf(AuthorizationDeniedException.class);
        caller("SERVICE",tenant,Set.of());assertThatThrownBy(()->service.accept(snapshot(true))).isInstanceOf(AuthorizationDeniedException.class);verifyNoInteractions(store);
    }
    @Test void partialSnapshotsCannotDeleteMissingCustomers()throws Exception{
        caller("SERVICE",tenant,Set.of("crm:wecom:source-write"));assertThatThrownBy(()->service.accept(snapshot(false))).isInstanceOf(RequestValidationException.class);verifyNoInteractions(store);
        service.accept(snapshot(true));verify(store).accept(snapshot(true),now);
    }
}
