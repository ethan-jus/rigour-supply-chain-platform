package com.rigour.tenant.iam.infrastructure.persistence.settings;

import static com.rigour.tenant.iam.infrastructure.persistence.settings.JdbcAppSettingsStore.bin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.shared.context.CallerIdentity;
import com.rigour.tenant.iam.application.port.out.AppEmployeeClient;
import com.rigour.tenant.iam.application.port.out.AppReferenceClient;
import com.rigour.tenant.iam.application.service.management.ManagementModels.Actor;
import com.rigour.tenant.iam.application.service.settings.AppAccessModels.*;
import com.rigour.tenant.iam.application.model.settings.AppAuthorizationRole;
import com.rigour.tenant.iam.application.service.settings.AppSettingsModels.Context;

import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;

import java.util.*;
import java.util.function.Supplier;

class BatchAppAuthorizationTest {
    final UUID app = UUID.randomUUID(), tenant = UUID.randomUUID(), user = UUID.randomUUID();
    final UUID expenseNode = UUID.randomUUID(), dashboardNode = UUID.randomUUID();
    final Actor actor = new Actor("TENANT", user, tenant);
    final String expense = "hr:expense:read",
            dashboard = "analytics:cost-dashboard:read",
            denied = "hr:payroll:read";
    JdbcTemplate jdbc;
    JdbcAppSettingsStore settings;
    JdbcAppRoleStore roles;
    JdbcAppAuthorizationStore store;
    Map<Actor, Context> contexts = new HashMap<>();
    Role self, department;

    @BeforeEach
    void setup() {
        jdbc =
                spy(
                        new JdbcTemplate(
                                new DriverManagerDataSource(
                                        "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                                        "sa",
                                        "")));
        jdbc.execute(
                "CREATE TABLE iam_app_employee_binding(tenant_id BINARY(16),application_id"
                    + " BINARY(16),user_id BINARY(16),employee_code VARCHAR(50))");
        jdbc.execute(
                "CREATE TABLE iam_app_member(tenant_id BINARY(16),application_id BINARY(16),user_id"
                    + " BINARY(16),security_version BIGINT)");
        settings = mock(JdbcAppSettingsStore.class);
        roles = mock(JdbcAppRoleStore.class);
        when(settings.authorizationRead(any()))
                .thenAnswer(i -> ((Supplier<?>) i.getArgument(0)).get());
        when(settings.count(anyString(), any(Object[].class))).thenReturn(1);
        when(settings.applicationId()).thenReturn(app);
        when(settings.initialized(any())).thenReturn(true);
        when(settings.eligible(any())).thenReturn(true);
        when(settings.context(any())).thenAnswer(i -> contexts.get(i.getArgument(0)));
        when(settings.enabledActionNodes(any(), eq(expense))).thenReturn(Set.of(expenseNode));
        when(settings.enabledActionNodes(any(), eq(dashboard))).thenReturn(Set.of(dashboardNode));
        self = role("SELF", Set.of(expenseNode));
        department = role("DEPARTMENT", Set.of(dashboardNode));
        addActor(actor, "E1", 42L);
        when(roles.authorizationRoles(actor)).thenReturn(List.of(definition(self), definition(department)));
        store =
                new JdbcAppAuthorizationStore(
                        jdbc, settings, roles, mock(AppEmployeeClient.class), mock(AppReferenceClient.class));
        clearInvocations(jdbc);
    }

    AppAuthorizationRole definition(Role role) { return new AppAuthorizationRole(role.id(), role.code(), role.status(), role.menuNodeIds(), role.dataScope()); }

    Role role(String scope, Set<UUID> nodes) {
        return new Role(
                UUID.randomUUID(),
                scope,
                scope,
                null,
                "ACTIVE",
                false,
                1,
                1,
                nodes,
                List.of(),
                new RoleDataScope(scope, List.of()));
    }

    void addActor(Actor a, String code, long department) {
        jdbc.update(
                "INSERT INTO iam_app_employee_binding VALUES(?,?,?,?)",
                bin(a.tenantId()),
                bin(app),
                bin(a.principalId()),
                code);
        jdbc.update(
                "INSERT INTO iam_app_member VALUES(?,?,?,7)",
                bin(a.tenantId()),
                bin(app),
                bin(a.principalId()));
        contexts.put(a, new Context(true, false, "ACTIVE", 11, Set.of(expense, dashboard)));
        when(settings.authorizationEmployee(a, code))
                .thenReturn(
                        new AppEmployeeClient.Employee(
                                1,
                                code,
                                code,
                                "ACTIVE",
                                department,
                                "城市",
                                "STAFF",
                                "员工",
                                List.of(1L, department),
                                9,
                                5,
                                1,
                                true,
                                null));
    }

    CallerIdentity caller(Actor a) {
        return new CallerIdentity(
                "TENANT",
                a.principalId(),
                a.tenantId(),
                a.principalId(),
                null,
                UUID.randomUUID(),
                1,
                2,
                3,
                Set.of(),
                Set.of());
    }

    @Test
    void batchMatchesEverySingleActionAndLoadsCommonFactsOnce() {
        var c = caller(actor);
        var actions = List.of(expense, dashboard, denied);
        var expected = actions.stream().map(action -> store.authorization(c, action)).toList();
        clearInvocations(jdbc, settings, roles);
        var batch = store.authorizations(c, actions);
        assertThat(batch).isEqualTo(expected);
        verify(settings, times(1)).context(actor);
        verify(settings, times(1)).authorizationEmployee(actor, "E1");
        verify(settings, times(1)).count(anyString(), any(Object[].class));
        verify(roles, times(1)).authorizationRoles(actor);
        verify(roles, never()).all(any());
        assertThat(batch.get(0).clauses())
                .singleElement()
                .satisfies(
                        clause -> {
                            assertThat(clause.roleId()).isEqualTo(self.id());
                            assertThat(clause.scopeMode()).isEqualTo("SELF");
                        });
        assertThat(batch.get(1).clauses())
                .singleElement()
                .satisfies(
                        clause ->
                                assertThat(clause.departments().references())
                                        .containsExactly("42"));
        assertThat(batch.get(2).functionAllowed()).isFalse();
        assertThat(batch.get(2).clauses()).isEmpty();
    }

    @Test
    void salesMenusUnionOnlyTheRolesGrantingThatPage() {
        String fieldwork = "sales:fieldwork:read", visits = "sales:visit-record:read";
        UUID workPage = UUID.randomUUID(), visitPage = UUID.randomUUID();
        when(settings.enabledActionNodes(actor, fieldwork)).thenReturn(Set.of(workPage));
        when(settings.enabledActionNodes(actor, visits)).thenReturn(Set.of(visitPage));
        contexts.put(actor, new Context(true, false, "ACTIVE", 11, Set.of(fieldwork, visits)));
        var cityManager = role("DEPARTMENT", Set.of(workPage));
        var salesperson = role("SELF", Set.of(workPage, visitPage));
        var unrelated = role("ALL", Set.of(dashboardNode));
        when(roles.authorizationRoles(actor)).thenReturn(List.of(
                definition(cityManager), definition(salesperson), definition(unrelated)));

        var policies = store.authorizations(caller(actor), List.of(fieldwork, visits));
        assertThat(policies.getFirst().clauses()).extracting(c -> c.scopeMode())
                .containsExactlyInAnyOrder("SELF", "DEPARTMENT");
        assertThat(policies.getFirst().clauses()).filteredOn(c -> c.roleId().equals(cityManager.id()))
                .singleElement().satisfies(c -> {
                    assertThat(c.objectType()).isEqualTo("EMPLOYEE");
                    assertThat(c.departments().references()).containsExactly("42");
                    assertThat(c.includeDescendants()).isFalse();
                });
        assertThat(policies.getLast().clauses()).singleElement().satisfies(c -> {
            assertThat(c.roleId()).isEqualTo(salesperson.id());
            assertThat(c.objectType()).isEqualTo("EMPLOYEE");
            assertThat(c.scopeMode()).isEqualTo("SELF");
        });
    }

    @Test
    void fieldworkAndAudioUseEveryManagedRootAndDescendantsOnlyForGrantedActions() {
        String read="sales:fieldwork:read", visit="sales:visit-record:read", audio="sales:recording:sensitive:play", review="crm:lead:review";
        contexts.put(actor,new Context(true,false,"ACTIVE",11,Set.of(read,visit,audio,review)));
        for (String action : List.of(read,visit,audio,review)) when(settings.enabledActionNodes(actor,action)).thenReturn(Set.of(dashboardNode));
        when(settings.authorizationEmployee(actor,"E1")).thenReturn(new AppEmployeeClient.Employee(1,"E1","负责人","ACTIVE",
                42L,"办公室","STAFF","员工",List.of(1L,42L),9,5,1,true,null,List.of(77L,88L)));
        when(roles.authorizationRoles(actor)).thenReturn(List.of(definition(role("MANAGED",Set.of(dashboardNode)))));
        var policies=store.authorizations(caller(actor),List.of(read,visit,audio,review));
        assertThat(policies).allSatisfy(policy -> assertThat(policy.clauses()).singleElement().satisfies(clause -> {
            assertThat(clause.departments().references()).containsExactly("77","88");
            assertThat(clause.includeDescendants()).isTrue();
        }));
    }
    @Test
    void globalBusinessScopeDoesNotGrantCentralReviewWithoutAnExplicitGrantOnTheSameRole() {
        String review = "crm:lead:review", central = "crm:lead:review-all";
        contexts.put(actor, new Context(true, false, "ACTIVE", 11, Set.of(review, central)));
        when(settings.enabledActionNodes(actor, review)).thenReturn(Set.of(dashboardNode));
        when(settings.enabledActionNodes(actor, central)).thenReturn(Set.of(expenseNode));
        when(roles.authorizationRoles(actor)).thenReturn(List.of(definition(role("ALL", Set.of(dashboardNode))),
                definition(role("ALL", Set.of(expenseNode)))));
        assertThat(store.authorization(caller(actor), review).clauses()).isEmpty();
        when(roles.authorizationRoles(actor)).thenReturn(List.of(definition(role("ALL", Set.of(dashboardNode, expenseNode)))));
        assertThat(store.authorization(caller(actor), review).clauses()).singleElement()
                .satisfies(c -> assertThat(c.scopeMode()).isEqualTo("ALL"));
    }

    @Test
    void cityManagerWithNoCurrentLeadershipDoesNotInheritTheHomeOfficesPeers() {
        String action = "sales:recording:sensitive:play";
        contexts.put(actor, new Context(true, false, "ACTIVE", 11, Set.of(action)));
        when(settings.enabledActionNodes(actor, action)).thenReturn(Set.of(dashboardNode));
        var city = new AppAuthorizationRole(department.id(), "CITY_MANGER", "ACTIVE", Set.of(dashboardNode), new RoleDataScope("MANAGED",List.of()));
        when(roles.authorizationRoles(actor)).thenReturn(List.of(city));
        assertThat(store.authorization(caller(actor), action).clauses()).isEmpty();
    }

    @Test
    void oneRoleResolvesEachMembersRootsAndRevokesImmediatelyAcrossBusinessActions() {
        var other = new Actor("TENANT", UUID.randomUUID(), tenant);
        addActor(other, "E2", 99L);
        var actions = List.of("analytics:dashboard:read", "order:register-orders:read", "order:register-payments:read",
                "order:export", "order:delete", "sales:dashboard:read", "sales:visit-plan:read", "sales:visit-plan:write", "crm:customer:read", "hr:employee:read");
        var role = definition(role("MANAGED", Set.of(dashboardNode)));
        for (var person : List.of(actor, other)) {
            contexts.put(person,new Context(true,false,"ACTIVE",11,Set.copyOf(actions)));
            when(roles.authorizationRoles(person)).thenReturn(List.of(role));
            for (var action : actions) when(settings.enabledActionNodes(person,action)).thenReturn(Set.of(dashboardNode));
        }
        when(settings.authorizationEmployee(actor,"E1")).thenReturn(new AppEmployeeClient.Employee(1,"E1","甲","ACTIVE",
                42L,"分部","STAFF","员工",List.of(1L,77L,42L),9,5,1,true,null,List.of(77L,88L)));
        when(settings.authorizationEmployee(other,"E2")).thenReturn(new AppEmployeeClient.Employee(2,"E2","乙","ACTIVE",
                99L,"另一部门","STAFF","员工",List.of(1L,99L),9,5,1,true,null,List.of(99L)));
        assertThat(store.authorizations(caller(actor), actions)).allSatisfy(p ->
                assertThat(p.clauses()).singleElement().satisfies(c -> {
                    assertThat(c.departments().references()).containsExactly("77","88");
                    assertThat(c.includeDescendants()).isTrue();
                }));
        assertThat(store.authorizations(caller(other), actions)).allSatisfy(p ->
                assertThat(p.clauses().getFirst().departments().references()).containsExactly("99"));
        for (String mode : List.of("DEPARTMENT", "DEPARTMENT_TREE")) {
            when(roles.authorizationRoles(actor)).thenReturn(List.of(definition(role(mode, Set.of(dashboardNode)))));
            assertThat(store.authorizations(caller(actor), actions)).allSatisfy(p ->
                    assertThat(p.clauses()).singleElement().satisfies(c -> {
                        assertThat(c.departments().references()).containsExactly("42");
                        assertThat(c.includeDescendants()).isEqualTo(mode.equals("DEPARTMENT_TREE"));
                    }));
        }
        when(roles.authorizationRoles(actor)).thenReturn(List.of(role));
        when(settings.authorizationEmployee(actor,"E1")).thenReturn(new AppEmployeeClient.Employee(1,"E1","甲","ACTIVE",
                42L,"分部","STAFF","员工",List.of(1L,77L,42L),9,6,1,true,null,List.of()));
        assertThat(store.authorizations(caller(actor), actions)).allSatisfy(p -> assertThat(p.clauses()).isEmpty());
    }

    @Test
    void anotherTenantOrUserNeverBorrowsAssignedRolesOrEmployee() {
        var other = new Actor("TENANT", UUID.randomUUID(), UUID.randomUUID());
        addActor(other, "E2", 99L);
        var only = role("DEPARTMENT", Set.of(expenseNode));
        when(roles.authorizationRoles(other)).thenReturn(List.of(definition(only)));
        var first = store.authorizations(caller(actor), List.of(expense)).getFirst();
        var second = store.authorizations(caller(other), List.of(expense)).getFirst();
        assertThat(first.tenantId()).isEqualTo(tenant);
        assertThat(first.userId()).isEqualTo(user);
        assertThat(second.tenantId()).isEqualTo(other.tenantId());
        assertThat(second.userId()).isEqualTo(other.principalId());
        assertThat(second.employeeCode()).isEqualTo("E2");
        assertThat(second.clauses())
                .singleElement()
                .satisfies(
                        clause -> {
                            assertThat(clause.roleId()).isEqualTo(only.id());
                            assertThat(clause.departments().references()).containsExactly("99");
                        });
    }

    @Test
    void nextRequestSeesPermissionRevocationAndSessionRevocation() {
        var c = caller(actor);
        assertThat(store.authorizations(c, List.of(expense)).getFirst().functionAllowed()).isTrue();
        contexts.put(actor, new Context(true, false, "ACTIVE", 12, Set.of(dashboard)));
        var revoked = store.authorizations(c, List.of(expense)).getFirst();
        assertThat(revoked.functionAllowed()).isFalse();
        assertThat(revoked.applicationVersion()).isEqualTo(12);
        assertThat(revoked.clauses()).isEmpty();
        when(settings.count(anyString(), any(Object[].class))).thenReturn(0);
        assertThatThrownBy(() -> store.authorizations(c, List.of(expense)))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void malformedOrOversizedRequestsFailBeforeReadingIdentity() {
        assertThatThrownBy(() -> store.authorizations(caller(actor), Collections.emptyList()))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(
                        () -> store.authorizations(caller(actor), Collections.nCopies(33, expense)))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> store.authorizations(caller(actor), List.of("invalid")))
                .isInstanceOf(RuntimeException.class);
        verifyNoInteractions(roles);
        assertThat(store.authorizations(caller(actor), List.of(expense, expense))).hasSize(1);
    }

    @Test
    void missingSignedCallerNeverReadsPolicies() {
        assertThatThrownBy(() -> store.authorizations(null, List.of(expense)))
                .isInstanceOf(AccessDeniedException.class);
        verify(settings, never()).context(any());
        verifyNoInteractions(roles);
    }
}
