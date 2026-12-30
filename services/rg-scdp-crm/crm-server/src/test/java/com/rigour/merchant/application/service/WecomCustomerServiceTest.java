package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomCustomer.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.WecomCustomerController;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.port.out.WecomCustomerStore.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.*;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;

class WecomCustomerServiceTest {
    private final UUID t=UUID.randomUUID(),u=UUID.randomUUID();
    private final CallerIdentity actor=new CallerIdentity("TENANT",u,t,u,null,u,0,0,0,Set.of(),Set.of(READ));
    private final StorePoolService pools=mock(StorePoolService.class);
    private final WecomCustomerStore store=mock(WecomCustomerStore.class);
    private final Clock clock=mock(Clock.class);
    private final String mine="crm:pool:private-read";
    private final String key=Base64.getEncoder().encodeToString(new byte[32]);
    private final WecomCustomerService service=new WecomCustomerService(pools,store,clock,true,key);
    private String employee="2";
    private StoreScope scope(String action,long version){
        return new StoreScope(new StoreAccessView(t.toString(),u.toString(),action,version,employee,employee==null?null:"E2",null,"1",
                Set.of(READ,"crm:store:library-read",mine,"crm:store:wecom-status","crm:store:wecom-identity"),List.of(new StoreAccessView.Grant("ALL",List.of(),false,true,List.of())),false,List.of()),
                new AdminDivisionCatalog("V","fixture","test",List.of()),Map.of());
    }
    private Query query(String term,String cursor){
        return new Query("MINE",term,null,null,null,null,null,cursor,10);
    }
    private Result result(String revision){
        return new Result(List.of(),11L,"123-45",revision,"READY",1L,30000L,Map.of(),null,11L,null,List.of());
    }
    @Test void checksEveryActionAndRevalidates(){
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            assertThatThrownBy(()->service.read(query(null,null),null)).isInstanceOf(AuthorizationDeniedException.class);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            when(pools.scope(anyString())).thenAnswer(i->scope(i.getArgument(0),1));
            var disabled=new WecomCustomerService(pools,store,clock,false,key);
            assertThatThrownBy(()->disabled.read(query(null,null),null)).isInstanceOf(AuthorizationDeniedException.class);
            var query=query("合成客户测试不入日志",null);
            assertThat(query.toString()).doesNotContain(query.keyword());
            when(clock.millis()).thenReturn(1000L);
            when(store.read(any(),any(),isNull(),any(),anyLong())).thenReturn(result("first"));
            assertThat(new WecomCustomerController(service).search(query).getHeaders().getCacheControl()).isEqualTo("no-store");
            verify(pools,times(2)).scope("crm:store:wecom-identity");
            var cursor=service.read(query,null).nextCursor();
            assertThat(cursor).doesNotContain(query.keyword());
            var next=query(query.keyword(),cursor);
            service.read(next,null);
            assertThatThrownBy(()->service.read(query("换条件",cursor),null)).isInstanceOf(StateConflictException.class);
            when(store.read(any(),any(),isNull(),any(),anyLong())).thenReturn(result("diff"));
            assertThatThrownBy(()->service.read(next,null)).isInstanceOf(StateConflictException.class);
            when(clock.millis()).thenReturn(30001L);
            assertThatThrownBy(()->service.read(next,null)).isInstanceOf(StateConflictException.class);
            when(pools.scope(READ)).thenReturn(scope(READ,1),scope(READ,2));
            assertThatThrownBy(()->service.read(query,null)).isInstanceOf(AuthorizationDeniedException.class);
            when(pools.scope(READ)).thenReturn(scope(READ,1));
            when(pools.scope("crm:store:wecom-identity")).thenThrow(new AuthorizationDeniedException(READ));
            assertThatThrownBy(()->service.read(query,null)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }
    @Test void validates(){
        for(var q:List.of(query(" ",null),query("a".repeat(65),null),query(null,"x".repeat(513)),
            new Query("TEAM",null,null,null,null,null,null,null,20),
            new Query("ALL",null,null,null,null,"2026-12-01","2026-11-01",null,20),
            new Query("MINE",null,null,null,"bad",null,null,null,20),
            new Query("MINE",null,null,null,null,null,null,null,51),
            new Query("MINE",null,null,null,null,null,null,null,20,0),
            new Query("MINE",null,null,null,null,null,null,"token",20,2),
            new Query("MINE",null,null,null,null,null,null,null,201,1),
            new Query("ALL",null,null,null,null,null,null,null,20,null,999,null),
            new Query("ALL",null,null,null,null,null,null,null,20," ",null,null),
            new Query("ALL",null,null,null,null,null,null,null,20,null,null,"a".repeat(65))))
            assertThatThrownBy(()->WecomCustomerService.normalize(q)).isInstanceOf(RequestValidationException.class);
        var valid=WecomCustomerService.normalize(new Query("ALL",null,null,null,null,null,null,null,20,"西安一区",1,"重点门店"));
        assertThat(valid.team()).isEqualTo("西安一区");
        assertThat(valid.addWay()).isEqualTo(1);
        assertThat(valid.tag()).isEqualTo("重点门店");
    }
    @Test void directPageRequestsPreserveFiltersAndRecheckAccess(){
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            when(pools.scope(anyString())).thenAnswer(i->scope(i.getArgument(0),1));
            when(clock.millis()).thenReturn(1000L);
            when(store.read(any(),any(),isNull(),isNull(),anyLong())).thenReturn(result("first"));
            var query=new Query("ALL"," 客户 ",null,"ACTIVE",null,null,null,null,200,"总部",null,null,"8",null,30);
            var controller=new WecomCustomerController(service);
            assertThat(controller.search(query).getBody().data().nextCursor()).isNull();
            verify(store).read(any(),eq(new Query("ALL","客户",null,"ACTIVE",null,null,null,null,200,"总部",null,null,"8",null,30)),
                    isNull(),isNull(),eq(1000L));
            when(store.read(any(),any(),isNull(),isNull(),anyLong())).thenReturn(
                    new Result(List.of(),null,"123-45","first","PARTIAL",1L,30000L,Map.of(),null,null,null,List.of()));
            assertThat(controller.list("MINE",null,null,298).getBody().data().nextCursor()).isNotBlank();
            verify(store).read(any(),eq(new Query("MINE",null,null,"ACTIVE",null,null,null,null,20,298)),
                    isNull(),isNull(),eq(1000L));
            verify(store,times(2)).recheck(eq(t.toString()),any());
            verify(pools,times(4)).scope(READ);
            assertThatThrownBy(()->service.read(query,"1")).isInstanceOf(RequestValidationException.class);
        }
    }
    @Test void rejectsTagAndChannelFilterWithoutNotesPermission(){
        try(var auth=mockStatic(AuthorizationContext.class)){
            auth.when(AuthorizationContext::requireCurrent).thenReturn(actor);
            auth.when(()->AuthorizationContext.hasPermission(READ)).thenReturn(true);
            when(pools.scope(anyString())).thenAnswer(i->scope(i.getArgument(0),1));
            assertThatThrownBy(()->service.read(new Query("MINE",null,null,null,null,null,null,null,20,null,1,null),null))
                    .isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->service.read(new Query("MINE",null,null,null,null,null,null,null,20,null,null,"VIP"),null))
                    .isInstanceOf(AuthorizationDeniedException.class);
        }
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
            assertThat(service.read(next,null).total()).isEqualTo(11L);
            verify(store,times(2)).recheck(eq(t.toString()),any());
            when(pools.scope(READ)).thenThrow(new AuthorizationDeniedException(READ));
            assertThatThrownBy(()->service.read(next,null)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }
}
