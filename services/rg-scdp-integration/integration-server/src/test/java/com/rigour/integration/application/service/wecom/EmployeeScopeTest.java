package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import static com.rigour.integration.application.service.wecom.ScopeConfig.*;
import static com.rigour.hr.api.v1.model.WecomStaff.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.*;
import com.rigour.shared.context.*;
import static com.rigour.integration.api.v1.model.WecomScope.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class EmployeeScopeTest {
    final Domain d=new Domain(UUID.randomUUID(),"xa","西安","Corp","17","10","20",null,false,null);
    final ScopeSources sources=mock(ScopeSources.class);
    final ScopeSources.Directory dir=mock(ScopeSources.Directory.class);
    final ScopeAudit audit=new ScopeAudit(sources);
    final UUID run=UUID.randomUUID();
    Staff staff(int n){return new Staff(""+n,"E"+n,"员工"+n,"10","西安",2,true);}
    void directory(List<Staff> people,Set<String> users){
        when(sources.staff(d,"0",null)).thenReturn(new Page(1,people,null,true));
        when(sources.directory(d)).thenReturn(dir);
        when(dir.roster()).thenReturn(new Roster(true,users,users,users));
    }

    @Test void eightKnownStaffAndOneExtraWithoutReadingAnyPhones(){
        List<Staff> people=new ArrayList<>();
        Map<String,Binding> bindings=new HashMap<>();
        Set<String> users=new HashSet<>(Set.of("extra"));
        for(int i=1;i<=8;i++){
            var p=staff(i);
            people.add(p);
            String uid="00A"+i;
            users.add(uid);
            bindings.put(p.employeeId(),new Binding(uid,1));
            when(dir.user(uid)).thenReturn(new User(uid,"区域 "+p.name(),true,true));
        }
        directory(people,users);
        var rows=audit.scan(d,run,bindings).rows();
        assertThat(rows).filteredOn(m->m.reason().equals("ALIGNED")).hasSize(8);
        assertThat(rows.getLast().reason()).isEqualTo("EXTRA");
        verify(sources,never()).numbers(any(),any());
        verify(dir,never()).lookup(any());
    }

    @Test void oneMobileOnlyForUnmappedAndRequiresConfirmation(){
        directory(List.of(staff(1),staff(2)),Set.of("A","a"));
        when(sources.numbers(eq(d),any())).thenReturn(new Numbers(Map.of("2","13800000000")));
        when(dir.lookup("13800000000")).thenReturn("a");
        when(dir.user("A")).thenReturn(new User("A","员工1",true,true));
        when(dir.user("a")).thenReturn(new User("a","员工2",true,true));
        var bindings=Map.of("1",new Binding("A",2));
        assertThat(audit.scan(d,run,bindings).rows()).extracting(Member::reason).containsExactly("ALIGNED","CANDIDATE");
        verify(sources).numbers(eq(d),argThat(v->v.runId().equals(run) && v.revisions().equals(Map.of("2",2L))));
        when(dir.lookup("13800000000")).thenReturn("A");
        assertThat(audit.scan(d,run,bindings).rows()).filteredOn(m->"CONFLICT".equals(m.reason())).hasSize(2);
    }

    @Test void sourceDriftCursorLoopsAndEmptyListsAreNeverSuccess(){
        directory(List.of(staff(1)),Set.of("a"));
        when(dir.user("a")).thenReturn(new User("a","员工1",true,true));
        var bindings=Map.of("1",new Binding("a",2));
        when(dir.roster()).thenReturn(new Roster(true,Set.of("a"),Set.of("a"),Set.of("a")),
                new Roster(true,Set.of("b"),Set.of("b"),Set.of("b")));
        assertThatThrownBy(()->audit.scan(d,run,bindings)).hasMessage("SOURCE_DRIFT");
        when(sources.staff(d,"0",null)).thenReturn(new Page(1,List.of(staff(1)),"1",false));
        when(sources.staff(d,"1",1L)).thenReturn(new Page(2,List.of(staff(2)),null,true));
        assertThatThrownBy(()->audit.staff(d)).hasMessage("HR_DRIFT");
        when(sources.staff(d,"1",1L)).thenReturn(new Page(1,List.of(staff(2)),"1",false));
        assertThatThrownBy(()->audit.staff(d)).hasMessage("HR_PAGE");
        when(sources.staff(d,"0",null)).thenReturn(new Page(1,List.of(),null,true));
        assertThatThrownBy(()->audit.staff(d)).hasMessage("HR_EMPTY");
    }

    @Test void departmentNameStatusContactAndVisibilityAllMatter(){
        directory(List.of(staff(1),staff(2),staff(3),staff(4)),Set.of("A","B","C","D"));
        when(dir.roster()).thenReturn(new Roster(true,Set.of("A","B","C","D"),Set.of("A","B","C"),Set.of("A","B")));
        when(dir.user("A")).thenReturn(new User("A","员工1",true,false));
        when(dir.user("B")).thenReturn(new User("B","员工2",false,true));
        when(dir.user("C")).thenReturn(new User("C","员工3",true,true));
        var ev=audit.scan(d,run,Map.of("1",new Binding("A",1),"2",new Binding("B",1),
                "3",new Binding("C",1),"4",new Binding("D",1)));
        assertThat(ev.rows()).extracting(Member::reason).containsExactly("CONFLICT","INACTIVE","NO_CONTACT","NOT_VISIBLE");
        assertThat(ScopeAudit.matches(staff(1),new User("A","另一个人",true,true))).isFalse();
        assertThatThrownBy(()->audit.recheck(d,new Confirm(run,"xa",run,"3",2,1,"C","依据"))).hasMessage("REVOKED");
    }

    @Test void disabledByDefaultAndNoDuplicateLegacyIdentity(){
        var config=new ScopeConfig();
        assertThat(config.isChecksEnabled() || config.isBindingsEnabled() || config.isDownstreamEnabled()).isFalse();
        assertThat(d.identityScope()).startsWith("wecom:v1:").hasSize(73);
        assertThatThrownBy(()->config.setDomains(List.of(d,new Domain(d.tenantId(),"hz","杭州","Other","1",
                "12","22",null,false,d.identityScope())))).isInstanceOf(IllegalArgumentException.class);
        assertThat(identifier(" a")).isFalse();
        assertThat(identifier("a ")).isFalse();
        assertThat(identifier("a\n")).isFalse();
        assertThat(identifier("0".repeat(193))).isFalse();
    }

    @Test void permissionClausesStayDepartmentBound(){
        var all=new Limit("ALL",List.of());
        var specified=new Limit("SPECIFIED",List.of("10"));
        var clause=new Clause(run,"EMPLOYEE","DEPARTMENT",specified,all,all,false);
        assertThat(EmployeeScopeService.covers(clause,"10")).isTrue();
        assertThat(EmployeeScopeService.covers(clause,"11")).isFalse();
        assertThat(EmployeeScopeService.covers(new Clause(run,"EMPLOYEE","SELF",all,all,all,false),"10")).isFalse();
        assertThat(EmployeeScopeService.covers(new Clause(run,"CUSTOMER","ALL",all,all,all,false),"10")).isFalse();
    }
    @Test void employerAndVersionCheckedAgainBeforeGrant() {
        var config=new ScopeConfig();
        config.setDomains(List.of(d));
        var store=mock(ScopeStore.class);
        var service=new EmployeeScopeService(config,store,audit);
        var request=new Request(d.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),"1","u",2,1);
        var now=java.time.Instant.now();
        var decision=new Decision(request,true,"ALLOWED",false,run,2,1,now,now.plusSeconds(30));
        var principal=UUID.nameUUIDFromBytes(("service:"+CRM).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (var ctx=mockStatic(AuthorizationContext.class)){
            ctx.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",principal,
                    d.tenantId(),null,null,run,0,0,0,Set.of(),Set.of(PERMISSION)));
            assertThat(service.resolve(request).allowed()).isFalse();
            verifyNoInteractions(store);
            config.setDownstreamEnabled(true);
            when(store.resolve(d,request)).thenReturn(decision);
            directory(List.of(staff(1)),Set.of("u"));
            assertThat(service.resolve(request).allowed()).isTrue();
            verify(store,times(2)).resolve(d,request);
            verify(store).verifyStaff(d,run,"1",2,1);
            directory(List.of(staff(2)),Set.of("u"));
            assertThat(service.resolve(request).allowed()).isFalse();
            verify(store).pause(d,run);
            ctx.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",principal,
                    UUID.randomUUID(),null,null,run,0,0,0,Set.of(),Set.of(PERMISSION)));
            assertThatThrownBy(()->service.resolve(request)).isInstanceOf(AuthorizationDeniedException.class);
        }
    }
    @Test void extrasExcludeKnownEmployeesOfOtherDepartments(){
        directory(List.of(staff(1)),Set.of("A","other","extra"));
        when(dir.user("A")).thenReturn(new User("A","员工1",true,true));
        var rows=audit.scan(d,run,Map.of("1",new Binding("A",1),"99",new Binding("other",1))).rows();
        assertThat(rows).extracting(Member::userid).containsExactly("A","extra");
        assertThat(EmployeeScopeService.evidence("已核对 138 0000 0000")).isFalse();
        assertThat(EmployeeScopeService.evidence("已与本人核实")).isTrue();
    }
}
