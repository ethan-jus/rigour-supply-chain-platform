package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.PersonDirectory.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.PersonDirectoryController;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.port.out.PersonDirectoryStore.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.*;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;

class PersonDirectoryServiceTest {
    private final UUID t=UUID.randomUUID(),u=UUID.randomUUID();
    private final CallerIdentity actor=new CallerIdentity("TENANT",u,t,u,null,u,0,0,0,Set.of(),Set.of(READ));
    private final StorePoolService pools=mock(StorePoolService.class);
    private final PersonDirectoryStore store=mock(PersonDirectoryStore.class);
    private final Clock clock=mock(Clock.class);
    private final String mine="crm:pool:private-read";
    private final String key=Base64.getEncoder().encodeToString(new byte[32]);
    private final PersonDirectoryService service=new PersonDirectoryService(pools,store,mock(CrmEmployeeClient.class),clock,true,key);
    private String employee="2";
    private StoreScope scope(String action,long version){
        return new StoreScope(new StoreAccessView(t.toString(),u.toString(),action,version,employee,employee==null?null:"E2",null,"1",
                Set.of(READ,"crm:store:library-read",mine),List.of(new StoreAccessView.Grant("ALL",List.of(),false,true,List.of())),false,List.of()),
                new AdminDivisionCatalog("V","fixture","test",List.of()),Map.of());
    }
    private Query query(String term,String cursor) {
        return new Query("MINE",term,null,null,null,null,null,cursor,10);
    }
    private Result result(String rev){
        return new Result(List.of(),11,100L,90L,rev,Long.MAX_VALUE,Set.of(),"RESTRICTED",false,List.of(),List.of());
    }
    @Test void bindsCursorToQueryRevisionAndTimeAndChecksAccessTwice(){
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            when(pools.scope(READ)).thenReturn(scope(READ,1));
            when(pools.scope(mine)).thenReturn(scope(mine,1));
            when(clock.millis()).thenReturn(1000L);
            when(store.read(any(),any(),isNull(),any(),anyLong())).thenReturn(result("first"));
            var controller=new PersonDirectoryController(service);
            var q=query("合成姓名不记录",null);
            assertThat(q.toString()).doesNotContain(q.keyword());
            assertThat(controller.search(q).getHeaders().getCacheControl()).isEqualTo("no-store");
            verify(pools,times(2)).scope(READ);
            var token=service.read(q,null).nextCursor();
            assertThat(token).doesNotContain(q.keyword());
            assertThatThrownBy(()->service.read(query("另一条件",token),null)).isInstanceOf(StateConflictException.class);
            var next=query(q.keyword(),token);
            service.read(next,null);
            when(store.read(any(),any(),isNull(),any(),anyLong())).thenReturn(result("changed"));
            assertThatThrownBy(()->service.read(next,null)).isInstanceOf(StateConflictException.class);
            when(clock.millis()).thenReturn(181000L);
            assertThatThrownBy(()->service.read(next,null)).isInstanceOf(StateConflictException.class);
            when(pools.scope(READ)).thenReturn(scope(READ,1),scope(READ,2));
            assertThatThrownBy(()->service.read(q,null)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }
    @Test void oldActionAndDisabledFlagDoNotReadAnything(){
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            auth.when(()->AuthorizationContext.hasPermission("crm:customer:read")).thenReturn(true);
            assertThatThrownBy(()->service.read(query(null,null),null)).isInstanceOf(AuthorizationDeniedException.class);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            var off=new PersonDirectoryService(pools,store,null,clock,false,key);
            assertThatThrownBy(()->off.read(query(null,null),null)).isInstanceOf(AuthorizationDeniedException.class);
            verifyNoInteractions(store,pools);
        }
    }
    @Test void validatesFiltersAndSize(){
        assertThatThrownBy(()->PersonDirectoryService.normalize(query("  ",null))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->PersonDirectoryService.normalize(query("a".repeat(65),null))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->PersonDirectoryService.normalize(new Query("MINE",null,null,null,null,null,null,null,51)))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->PersonDirectoryService.normalize(new Query("ALL",null,null,null,null,null,null,null,20,"BAD",null,null)))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->PersonDirectoryService.normalize(new Query("ALL",null,null,null,null,null,null,null,20,null,"BAD",null)))
                .isInstanceOf(RequestValidationException.class);
        var normalized=PersonDirectoryService.normalize(new Query("ALL",null,null,null,null,null,null,null,20,"PUBLIC","COOPERATED",true));
        assertThat(normalized.ownershipState()).isEqualTo("PUBLIC");
        assertThat(normalized.cooperationStatus()).isEqualTo("COOPERATED");
        assertThat(normalized.primaryOnly()).isTrue();
    }
    @Test void companyCursorToleratesDataChangesButRevalidatesAccessWithoutEmployee(){
        employee=null;
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            when(pools.scope(anyString())).thenAnswer(i->scope(i.getArgument(0),1));
            when(clock.millis()).thenReturn(1000L);
            when(store.read(any(),any(),isNull(),any(),anyLong())).thenReturn(result("first"),result("changed"));
            var all=new Query("ALL",null,null,null,null,null,null,null,10);
            var token=service.read(all,null).nextCursor();
            var next=new Query("ALL",null,null,null,null,null,null,token,10);
            assertThat(service.read(next,null).total()).isEqualTo(11);
            verify(store,times(2)).recheck(eq(t.toString()),any());
            when(pools.scope(READ)).thenThrow(new AuthorizationDeniedException(READ));
            assertThatThrownBy(()->service.read(next,null)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }

    @Test void numberedListsSupportLargerPagesButCannotCombinePagingModes(){
        var q=PersonDirectoryService.normalize(new Query("ALL"," 筛选 ",null,null,null,null,null,null,200,298));
        assertThat(q.keyword()).isEqualTo("筛选");
        assertThat(q.size()).isEqualTo(200);
        assertThat(q.page()).isEqualTo(298);
        assertThat(DirectoryPaging.offset(Integer.MAX_VALUE,200)).isEqualTo(429496729200L);
        for(var invalid:List.of(
                new Query("ALL",null,null,null,null,null,null,null,20,0),
                new Query("ALL",null,null,null,null,null,null,null,201,1),
                new Query("ALL",null,null,null,null,null,null,"token",20,2))){
            assertThatThrownBy(()->PersonDirectoryService.normalize(invalid)).isInstanceOf(RequestValidationException.class);
        }
    }
}
