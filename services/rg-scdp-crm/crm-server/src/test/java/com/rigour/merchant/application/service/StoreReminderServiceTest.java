package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.StoreReminders.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.application.port.out.StorePoolStore;
import com.rigour.merchant.application.port.out.StoreReminderStore;
import com.rigour.merchant.application.port.out.StoreReminderStore.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;

class StoreReminderServiceTest {
    static final String READ="crm:pool:private-read", WRITE="crm:store:visit-write";
    final StorePoolService scopes=mock(StorePoolService.class);
    final StorePoolStore policies=mock(StorePoolStore.class);
    final StoreReminderStore store=mock(StoreReminderStore.class);
    final Instant t=Instant.parse("2026-12-31T01:02:03.123456Z");
    final StoreReminderService service=new StoreReminderService(scopes,policies,store,Clock.fixed(t,ZoneOffset.UTC),3);
    final UUID user=UUID.randomUUID(),tenant=UUID.randomUUID();
    final String id=UUID.randomUUID().toString();

    StoreScope scope(String action,String employee){
        return new StoreScope(new StoreAccessView(tenant.toString(),user.toString(),action,1,employee,"E"+employee,
                "测试","10",Set.of(READ,WRITE),List.of(new StoreAccessView.Grant("SELF",List.of(),false,true,List.of())),
                false,List.of()),new AdminDivisionCatalog("version","test","test",List.of()),Map.of());
    }
    void login(Set<String> rights){
        TestAuthorizationContext.set(new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),0,0,0,Set.of(),rights));
    }
    @AfterEach void clear(){ TestAuthorizationContext.clear(); }
    @Test void invalidCommandsAndCursorsNeverReadOrWrite(){
        for(String kind : List.of(FIRST,OVERDUE,HISTORY,"ANY"))
            assertThatThrownBy(()->service.recordContact("2",new RecordContact(id,"3",kind,t,"PHONE","已沟通")))
                    .isInstanceOf(RequestValidationException.class);
        for(String channel : List.of("CALL","VISIT","CLICK",""))
            assertThatThrownBy(()->service.recordContact("2",new RecordContact(id,"3",REVISIT,t,channel,"已沟通")))
                    .isInstanceOf(RequestValidationException.class);
        for(String note : List.of(" ","a".repeat(501),"x\ty"))
            assertThatThrownBy(()->service.recordContact("2",new RecordContact(id,"3",NO_ORDER,t,"WECOM",note)))
                    .isInstanceOf(RequestValidationException.class);
        for(String cursor : List.of("x","REVISIT-1780000000-0-2","FIRST_VISIT-1780000000-1000000-1","FIRST_VISIT-1780000000-0-0"))
            assertThatThrownBy(()->service.page(FIRST,cursor,10)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.page(OVERDUE,"FIRST_VISIT-1780000000-0-2",10)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.page(FIRST,"OVERDUE-1780000000-0-2",10)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.page(REVISIT,null,51)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.page("ALL",null,10)).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(scopes,policies,store);
    }
    @Test void noRightsOrDifferentEmployeeCannotSubmit(){
        var c=new RecordContact(id,"2",REVISIT,t,"PHONE","库存充足");
        login(Set.of());
        assertThatThrownBy(service::summary).isInstanceOf(AuthorizationDeniedException.class);
        when(scopes.scope(READ)).thenReturn(scope(READ,"2"));
        login(Set.of(READ));
        assertThatThrownBy(()->service.recordContact("1",c)).isInstanceOf(AuthorizationDeniedException.class);
        login(Set.of(READ,WRITE));
        when(scopes.scope(WRITE)).thenReturn(scope(WRITE,"3"));
        assertThatThrownBy(()->service.recordContact("1",c)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
    }
    @Test void readOnlyCannotRecordAndUsesCurrentScopeAndCursorPrecisely(){
        login(Set.of(READ));
        var read=scope(READ,"2");
        when(scopes.scope(READ)).thenReturn(read);
        service.page(NO_ORDER,"NO_ORDER-1780000000-123-99",20);
        verify(store).page(read,null,new Rules(24,3,60,0),t,NO_ORDER,
                new Cursor(Instant.ofEpochSecond(1780000000L,123000),99L),20);
        verify(scopes,times(2)).scope(READ);
        verify(scopes,never()).scope(WRITE);
    }
    @Test void overdueOnlyNeedsReadEvenForWriters(){
        login(Set.of(READ,WRITE));
        var read=scope(READ,"2");
        when(scopes.scope(READ)).thenReturn(read);
        service.page(OVERDUE,"OVERDUE-1780000000-123-99",20);
        verify(store).page(read,null,new Rules(24,3,60,0),t,OVERDUE,
                new Cursor(Instant.ofEpochSecond(1780000000L,123000),99L),20);
        verify(scopes,times(2)).scope(READ);
        verify(scopes,never()).scope(WRITE);
    }
    @Test void changedIdentityDiscardsRead(){
        login(Set.of(READ));
        when(scopes.scope(READ)).thenReturn(scope(READ,"2"),scope(READ,"3"));
        assertThatThrownBy(service::summary).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void invalidCadenceFailsAtStartup(){
        assertThatThrownBy(()->new StoreReminderService(scopes,policies,store,Clock.systemUTC(),0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
