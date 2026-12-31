package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.StoreModels.Row;
import com.rigour.merchant.api.v1.model.StoreModels.Location;
import com.rigour.merchant.api.v1.model.StoreModels.SearchMatch;
import java.math.BigDecimal;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.util.*;
import org.junit.jupiter.api.Test;

class StorePoolServiceTest {
    private final StoreReferenceClient refs=mock(StoreReferenceClient.class);
    private final StorePoolStore store=mock(StorePoolStore.class);
    private final StoreLifecycleService lifecycle=mock(StoreLifecycleService.class);
    private final StorePoolService pools=new StorePoolService(refs,null,store,null,lifecycle,null);
    private final Row original=mock(Row.class), latest=mock(Row.class);

    private void allow(String view,boolean privatePage){
        var action=StorePoolService.action(view);
        var permissions=new HashSet<>(Set.of(action));
        if(privatePage)permissions.add("crm:pool:private-read");
        when(refs.access(action)).thenReturn(new StoreAccessView("tenant","user",action,1,"2","E2",
                null,null,permissions,List.of(),false,List.of()));
        when(refs.divisions()).thenReturn(new AdminDivisionCatalog("v1","test","test",List.of()));
    }

    @Test void onlyAccessibleDirectoryEntriesCarryCoordinatesForOnDeviceDistances() {
        allow("PUBLIC",true);
        var location=new Location("110101",new BigDecimal("116.4"),new BigDecimal("39.9"),"GCJ02");
        var matches=List.of("PUBLIC","MINE","HELD","PENDING","UNAVAILABLE").stream()
                .map(state -> new SearchMatch("测试饭店","测试路","110101",state,"10",null,null,null,"MANUAL",location))
                .toList();
        when(store.companySearch(any(),eq("饭店"),eq(""),eq(1))).thenReturn(matches);
        var rows=pools.companySearch("饭店","",1,"PUBLIC");
        assertThat(rows).extracting(SearchMatch::location).containsExactly(location,location,null,null,null);
        var json=new tools.jackson.databind.ObjectMapper().valueToTree(rows);
        assertThat(json.get(0).path("location").path("longitude").asDouble()).isEqualTo(116.4);
        assertThat(json.get(2).has("location")).isFalse();
        assertThat(new SearchMatch("门店","路","110101","PUBLIC",null,null,null,null,null,location).location()).isNull();
    }
    @Test void contactMultiRoleRequiresBothExistingSettings(){
        allow("ALL",false);
        assertThat(pools.context("ALL").contactMultiRole()).isFalse();
        org.springframework.test.util.ReflectionTestUtils.setField(pools,"readRoles",true);
        assertThat(pools.context("ALL").contactMultiRole()).isFalse();
        org.springframework.test.util.ReflectionTestUtils.setField(pools,"writeRoles",true);
        assertThat(pools.context("ALL").contactMultiRole()).isTrue();
    }

    @Test void mineRereadsExactlyOnceAfterRefresh(){
        allow("MINE",true);
        when(store.detail(any(),eq("10"))).thenReturn(original,latest);
        when(lifecycle.refreshIfDue("tenant",original)).thenReturn(true);
        assertThat(pools.detail("10","MINE")).isSameAs(latest);
        var order=inOrder(store,lifecycle);
        order.verify(store).detail(any(),eq("10"));
        order.verify(lifecycle).refreshIfDue("tenant",original);
        order.verify(store).detail(any(),eq("10"));
        verifyNoMoreInteractions(store,lifecycle);
    }

    @Test void mineKeepsOriginalIfNotDue(){
        allow("MINE",true);
        when(store.detail(any(),eq("10"))).thenReturn(original);
        assertThat(pools.detail("10","MINE")).isSameAs(original);
        verify(store).detail(any(),eq("10"));
        verify(lifecycle).refreshIfDue("tenant",original);
    }

    @Test void otherViewsNeverRefreshAndTeamStillNeedsPrivatePage(){
        allow("TEAM",false);
        assertThatThrownBy(()->pools.detail("10","TEAM")).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
        when(store.detail(any(),eq("10"))).thenReturn(original);
        for(String view:List.of("TEAM","ALL","PUBLIC","COOPERATED")){
            allow(view,true);
            assertThat(pools.detail("10",view)).isSameAs(original);
        }
        verifyNoInteractions(lifecycle);
    }
}
