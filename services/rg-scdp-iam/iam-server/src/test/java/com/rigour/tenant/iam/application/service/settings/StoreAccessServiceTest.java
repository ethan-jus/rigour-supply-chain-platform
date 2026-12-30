package com.rigour.tenant.iam.application.service.settings;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.tenant.iam.application.model.settings.StoreAccessSnapshot.Area;
import com.rigour.tenant.iam.application.model.settings.AppAuthorizationSnapshot;
import com.rigour.tenant.iam.application.model.settings.AppAuthorizationSnapshot.*;
import com.rigour.tenant.iam.application.port.out.*;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StoreAccessServiceTest {
    @org.junit.jupiter.api.Test void reviewSeatRequiresEveryPermissionAndRespectsPersonalCityLimit(){
        var authorization=mock(AppAuthorizationService.class);
        var employees=mock(AppEmployeeClient.class);
        var territories=mock(StoreTerritoryStore.class);
        var service=new StoreAccessService(authorization,employees,territories,mock(AppReferenceClient.class));
        UUID t=UUID.randomUUID(),u=UUID.randomUUID();
        var all=new Limit("ALL",List.of());
        var clause=new Clause(UUID.randomUUID(),"CUSTOMER","ALL",all,all,all,false);
        when(authorization.reviewSeat(eq(t),eq("E"),anyList())).thenAnswer(call->
                call.<List<String>>getArgument(2).stream().map(k->new AppAuthorizationSnapshot("ACTIVE",t,u,"E",
                    2,1,1,1,Set.of(k),k,true,List.of(clause),all,all)).toList());
        when(employees.employee(t,"E")).thenReturn(new AppEmployeeClient.Employee(2,"E","测试","ACTIVE",2L,"部门",
                "P","职位",List.of(),1,1,1,true,null));
        when(territories.personal(t.toString(),u.toString())).thenReturn(new StoreTerritoryStore.Ceiling(true,List.of(new Area("V","610100"))));
        assertThat(service.reviewSeat(new StoreAccessService.SeatQuery(t,"E","E","V",List.of("610100"),true))).isEqualTo("2");
        assertThat(service.reviewSeat(new StoreAccessService.SeatQuery(t,"E","E","V",List.of("330100"),true))).isEmpty();
        when(authorization.reviewSeat(eq(t),eq("E"),anyList())).thenReturn(List.of());
        assertThat(service.reviewSeat(new StoreAccessService.SeatQuery(t,"E","E","V",List.of("610100"),true))).isEmpty();
    }
    @org.junit.jupiter.api.Test void sourceRequiresExactRegisteredActionAndCustomerScope(){
        var auth=mock(AppAuthorizationService.class);
        var territories=mock(StoreTerritoryStore.class);
        var service=new StoreAccessService(auth,null,territories,null);
        String source="crm:store:source-read";
        UUID tenant=UUID.randomUUID(),user=UUID.randomUUID();
        var all=new Limit("ALL",List.of());
        when(territories.personal(anyString(),anyString())).thenReturn(new StoreTerritoryStore.Ceiling(false,List.of()));
        for(String action:List.of("crm:store:unregistered","crm:store:sorce-read",source))
            assertThatThrownBy(()->service.access(null,action)).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        for(var actions:List.of(Set.of("crm:store:library-read"),Set.of(source))){
            var invalid=new Clause(UUID.randomUUID(),"EMPLOYEE","ALL",all,all,all,false);
            when(auth.authorization(null,source)).thenReturn(new AppAuthorizationSnapshot("ACTIVE",tenant,user,null,1,1,1,1,
                    actions,source,true,List.of(invalid),all,all));
            assertThatThrownBy(()->service.access(null,source)).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"crm:store:source","crm:store:sources-read","crm:store:source-read-all","crm:store:source:read","crm:store:source-write","crm:wecom-customer:read-all","crm:wecom-customer:write","crm:person:read-all","crm:person:write","crm:person:read:extra"})
    void rejectsLookalikes(String action) {
        var service = new StoreAccessService(null,null,null,null);
        assertThatThrownBy(() -> service.access(null,action))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings={"crm:store:source-read","crm:wecom-customer:read","crm:wecom-customer:transfer","crm:wecom-customer:broadcast","crm:wecom-customer:group","crm:person:read","crm:match:correct-preview","crm:match:correct","crm:match:correct-replay","crm:match:case-read","crm:match:case-decide","crm:match:batch-preview","crm:match:batch-decide","crm:match:case-export","crm:match:person-confirm","crm:match:read","crm:pool:team-read","crm:store:status-write","crm:lead:review"})
    void includesChildDepartmentTerritoriesOnlyWhenExplicitlyAuthorized(String action) {
        var authorization = mock(AppAuthorizationService.class);
        var employees = mock(AppEmployeeClient.class);
        var territories = mock(StoreTerritoryStore.class);
        var references = mock(AppReferenceClient.class);
        var caller = mock(CallerIdentity.class);
        UUID tenant = UUID.randomUUID(), user = UUID.randomUUID();
        var clauses = List.of(
                new Clause(UUID.randomUUID(), "CUSTOMER", "DEPARTMENT", new Limit("SPECIFIED", List.of("1")), new Limit("ALL", List.of()), new Limit("ALL", List.of()), true),
                new Clause(UUID.randomUUID(), "CUSTOMER", "DEPARTMENT", new Limit("SPECIFIED", List.of("2")), new Limit("ALL", List.of()), new Limit("ALL", List.of()), false));
        when(authorization.authorization(caller, action)).thenReturn(new AppAuthorizationSnapshot("ACTIVE", tenant, user, null, 2, 1, 1, 1, Set.of(action), action, true, clauses, new Limit("ALL", List.of()), new Limit("ALL", List.of())));
        when(references.references(tenant, "DEPARTMENT")).thenReturn(List.of(
                new AppReferenceClient.Reference("1", "销售部", null, "ACTIVE", 1),
                new AppReferenceClient.Reference("2", "杭州", "1", "ACTIVE", 1),
                new AppReferenceClient.Reference("3", "南京", "1", "ACTIVE", 1),
                new AppReferenceClient.Reference("4", "兰州", null, "ACTIVE", 1),
                new AppReferenceClient.Reference("5", "停用", "1", "INACTIVE", 1)));
        when(territories.departments(tenant.toString(), List.of("1", "2", "3"))).thenReturn(List.of(new Area("V1", "330100"), new Area("V1", "320100")));
        when(territories.departments(tenant.toString(), List.of("2"))).thenReturn(List.of(new Area("V1", "330100")));
        when(territories.personal(tenant.toString(), user.toString())).thenReturn(new StoreTerritoryStore.Ceiling(false, List.of()));
        var result = new StoreAccessService(authorization, employees, territories, references).access(caller, action);
        if ("crm:lead:review".equals(action)) {
            assertThat(result.grants().getFirst().departmentIds()).containsExactly("1", "2", "3");
            assertThat(result.grants().getFirst().descendants()).isFalse();
        } else assertThat(result.grants().getFirst().departmentIds()).containsExactly("1");
        assertThat(result.grants().getFirst().areas()).extracting(Area::code).containsExactly("330100", "320100");
        assertThat(result.grants().get(1).areas()).extracting(Area::code).containsExactly("330100");
        verify(territories, times(2)).departments(eq(tenant.toString()), anyList());
        verify(references).references(tenant, "DEPARTMENT");
    }
}
