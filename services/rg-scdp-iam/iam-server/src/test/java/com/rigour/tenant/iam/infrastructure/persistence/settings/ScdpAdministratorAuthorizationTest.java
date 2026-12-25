package com.rigour.tenant.iam.infrastructure.persistence.settings;

import static com.rigour.tenant.iam.infrastructure.persistence.settings.JdbcAppSettingsStore.bin;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.tenant.iam.application.port.out.AppEmployeeClient;
import com.rigour.tenant.iam.application.port.out.AppReferenceClient;
import com.rigour.tenant.iam.application.service.management.ManagementModels.Actor;
import java.util.UUID;
import com.rigour.tenant.iam.IamTestMigrations;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 真实 MySQL 验证动态管理员权限、数据库菜单配置及企业边界；不连接共享 DEV。 */
@Testcontainers
class ScdpAdministratorAuthorizationTest {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    static DriverManagerDataSource ds;
    JdbcTemplate jdbc;
    JdbcAppSettingsStore settings;
    JdbcAppAuthorizationStore authorization;
    Actor admin, ordinary;
    UUID app, role, page, button;
    String action;

    @BeforeAll static void migrate() {
        ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        IamTestMigrations.configuration(ds).load().migrate();
    }

    @BeforeEach void seed() {
        jdbc = new JdbcTemplate(ds);
        var employee = mock(AppEmployeeClient.class);
        settings = new JdbcAppSettingsStore(jdbc, new DataSourceTransactionManager(ds), employee);
        authorization = new JdbcAppAuthorizationStore(jdbc, settings, mock(JdbcAppRoleStore.class), employee, mock(AppReferenceClient.class));
        app = settings.applicationId();
        UUID tenant = tenant();
        admin = new Actor("TENANT", user(tenant, "admin", true), tenant);
        ordinary = new Actor("TENANT", user(tenant, "ordinary", false), tenant);
        role = settings.protectedAdministratorRole(admin, null);
        page = UUID.randomUUID();
        byte[] resource = jdbc.queryForObject("SELECT resource_id FROM iam_resource_ui WHERE route_key='supply.crm.customers.profiles'", byte[].class);
        jdbc.update("INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name) VALUES(?,?,?,?,'PAGE','自定义客户页面')",
                bin(tenant), bin(app), bin(page), resource);
        // 在管理员账号与角色创建后新增功能，完全不写 iam_app_role_grant / iam_app_scope_rule。
        button = UUID.randomUUID();
        action = "crm:customer:test-" + button.toString().substring(0, 8);
        jdbc.update("INSERT INTO iam_resource(id,application_id,parent_id,resource_code,resource_type,permission_code,display_name,status,created_at,updated_at) VALUES(?,?,?,?, 'BUTTON',?,'新增动作','ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                bin(button), bin(app), resource, "TEST." + button, action);
        jdbc.update("INSERT INTO iam_package_resource(package_version_id,resource_id,created_at) VALUES(UUID_TO_BIN('019facf3-0000-7000-8000-000000000002'),?,UTC_TIMESTAMP(6))", bin(button));
        jdbc.update("INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name) VALUES(?,?,?,?,?,'BUTTON','新增动作')",
                bin(tenant), bin(app), bin(button), bin(page), bin(button));
    }

    @Test
    void repairsLegacyTargetIconSoOtherMenusCanBeSaved() {
        jdbc.update("UPDATE iam_resource SET permission_code='supply:menu:update' WHERE id=?", bin(button));
        byte[] target = jdbc.queryForObject("SELECT id FROM iam_resource WHERE resource_code='SUPPLY_CHAIN.PAGE.HR_TARGET_SETTINGS'", byte[].class);
        jdbc.update("UPDATE iam_resource_ui SET icon_key='Aim' WHERE resource_id=?", target);
        jdbc.update("INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name,icon_key) VALUES(?,?,?,?,'PAGE','指标设置','Aim')",
                bin(admin.tenantId()), bin(app), target, target);
        UUID otherTenant = tenant();
        jdbc.update("INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name,icon_key) VALUES(?,?,?,?,'PAGE','指标设置','DataAnalysis')",
                bin(otherTenant), bin(app), target, target);
        var old = settings.rows(admin).stream().filter(n -> n.id().equals(page)).findFirst().orElseThrow();
        var command = new com.rigour.tenant.iam.application.service.settings.AppSettingsModels.MenuCommand(
                old.parentId(), old.type(), old.resourceId(), old.name(), "DataAnalysis",
                old.sortOrder(), old.visible(), old.status(), old.version(), null, null, null, null);
        assertThatThrownBy(() -> settings.saveMenu(admin, page, command)).hasMessageContaining("内置图标");
        var migration = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V140__iam_hr_target_settings_supported_icon.sql"));
        migration.execute(ds);
        assertThat(settings.saveMenu(admin, page, command).iconKey()).isEqualTo("DataAnalysis");
        assertThat(jdbc.queryForObject("SELECT icon_key FROM iam_app_menu_node WHERE tenant_id=? AND id=?", String.class,
                bin(admin.tenantId()), target)).isEqualTo("TrendCharts");
        assertThat(jdbc.queryForObject("SELECT icon_key FROM iam_resource_ui WHERE resource_id=?", String.class, target)).isEqualTo("TrendCharts");
        assertThat(jdbc.queryForObject("SELECT icon_key FROM iam_app_menu_node WHERE tenant_id=? AND id=?", String.class,
                bin(otherTenant), target)).isEqualTo("DataAnalysis");
        Long version = jdbc.queryForObject("SELECT version FROM iam_app_settings WHERE tenant_id=? AND application_id=?", Long.class, bin(admin.tenantId()), bin(app));
        migration.execute(ds);
        assertThat(jdbc.queryForObject("SELECT version FROM iam_app_settings WHERE tenant_id=? AND application_id=?", Long.class,
                bin(admin.tenantId()), bin(app))).isEqualTo(version);
    }

    @Test
    void fullIdentityValidationCompletesConcurrentlyWithOneConnection() throws Exception {
        try (var pool = new com.zaxxer.hikari.HikariDataSource()) {
            pool.setJdbcUrl(MYSQL.getJdbcUrl());
            pool.setUsername(MYSQL.getUsername());
            pool.setPassword(MYSQL.getPassword());
            pool.setMaximumPoolSize(1);
            pool.setMinimumIdle(1);
            pool.setConnectionTimeout(500);
            var pooledJdbc = new JdbcTemplate(pool);
            var pooledSettings = new JdbcAppSettingsStore(pooledJdbc,
                    new DataSourceTransactionManager(pool), mock(AppEmployeeClient.class));
            var reader = new com.rigour.tenant.iam.infrastructure.persistence.auth.JdbcIdentityAccessReader(
                    pooledJdbc, pooledSettings);
            var service = new com.rigour.tenant.iam.application.service.identity.IdentityAccessService(
                    reader, pooledSettings);
            var query = new com.rigour.tenant.iam.application.service.identity.IdentityAccessQuery(
                    "TENANT", admin.principalId(), admin.tenantId());
            try (var executor = java.util.concurrent.Executors.newFixedThreadPool(5)) {
                var tasks = java.util.stream.IntStream.range(0, 20)
                        .<java.util.concurrent.Callable<java.util.Set<String>>>mapToObj(i ->
                                () -> service.currentUser(query).permissions()).toList();
                for (var result : executor.invokeAll(tasks, 15, java.util.concurrent.TimeUnit.SECONDS)) {
                    assertThat(result.get()).contains(action);
                }
            }
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
        }
    }

    @Test void authorizationReadReusesQueriesButSeesRevocationOnNextCall() {
        var measured = spy(new JdbcTemplate(ds));
        var employee = mock(AppEmployeeClient.class);
        var manager = new DataSourceTransactionManager(ds);
        var uncached = new JdbcAppSettingsStore(measured, manager, employee) {
            @Override <T> T authorizationRead(java.util.function.Supplier<T> operation) {
                return operation.get();
            }
        };
        var cached = new JdbcAppSettingsStore(measured, manager, employee);
        var baseline = uncached.context(admin);
        long before = sqlReads(measured);
        clearInvocations(measured);
        assertThat(cached.context(admin)).isEqualTo(baseline);
        long after = sqlReads(measured);
        assertThat(after).isLessThan(before);
        System.out.println("IAM context JDBC read calls: " + before + " -> " + after);

        // Same worker thread must see a later menu revocation and a different user immediately.
        jdbc.update("UPDATE iam_app_menu_node SET status='DISABLED' WHERE tenant_id=? AND id=?",
                bin(admin.tenantId()), bin(button));
        assertThat(cached.context(admin).permissions()).doesNotContain(action);
        assertThat(cached.context(ordinary).permissions()).isEmpty();
    }

    private static long sqlReads(JdbcTemplate jdbc) {
        return mockingDetails(jdbc).getInvocations().stream()
                .filter(i -> i.getMethod().getName().startsWith("query"))
                .filter(i -> i.getArguments().length > 0 && i.getArguments()[0] instanceof String)
                .count();
    }

    UUID tenant() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO iam_tenant(id,tenant_code,company_name,status,created_at,updated_at) VALUES(?,?,?,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", bin(id), id.toString().substring(0, 12), "测试企业");
        jdbc.update("INSERT INTO iam_tenant_subscription(id,tenant_id,package_version_id,status,effective_from,effective_to,user_limit,created_at,updated_at) VALUES(?,?,UUID_TO_BIN('019facf3-0000-7000-8000-000000000002'),'ACTIVE',UTC_TIMESTAMP(6),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 1 YEAR),100,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", bin(UUID.randomUUID()), bin(id));
        jdbc.update("INSERT INTO iam_app_settings(tenant_id,application_id,authorization_mode) VALUES(?,?,'ACTIVE')", bin(id), bin(app));
        return id;
    }

    @Test
    void savingLinkedEmployeeSynchronizesLoginNameAndRejectsStaleUpdates() {
        jdbc.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name)
                SELECT ?,r.application_id,r.id,?,r.id,'BUTTON',r.display_name FROM iam_resource r
                WHERE r.application_id=? AND r.permission_code IN
                ('supply:user:update','supply:user:read','supply:user:assign-role','supply:role:read','supply:role:grant')
                """,bin(admin.tenantId()),bin(page),bin(app));
        var people = mock(AppEmployeeClient.class);
        var person = new AppEmployeeClient.Employee(1,"EMP-RENAME","张三","ACTIVE",6L,"总部",
                "P1","平台运营",java.util.List.of(6L),1,0,0,true,null);
        when(people.employee(admin.tenantId(),"EMP-RENAME")).thenReturn(person);
        var manager = new DataSourceTransactionManager(ds);
        var roleStore = new JdbcAppRoleStore(jdbc,settings,manager,mock(AppReferenceValidator.class),people);
        var store = new JdbcAppMemberStore(jdbc,settings,roleStore,people,
                mock(com.rigour.tenant.iam.application.port.out.PasswordHasher.class),manager);
        jdbc.update("UPDATE iam_app_member SET member_kind='BUSINESS' WHERE tenant_id=? AND user_id=?",
                bin(ordinary.tenantId()),bin(ordinary.principalId()));
        jdbc.update("INSERT INTO iam_app_employee_binding(tenant_id,application_id,user_id,employee_code,hr_revision,hr_access_version) VALUES(?,?,?,'EMP-RENAME',0,0)",
                bin(ordinary.tenantId()),bin(app),bin(ordinary.principalId()));
        var command = new com.rigour.tenant.iam.application.service.settings.AppMemberModels.Command(
                null,null,null,"EMP-RENAME","ACTIVE",null,0,store.assignments(admin,ordinary.principalId()),null);
        var saved = store.save(admin,ordinary.principalId(),command);
        var reader = new com.rigour.tenant.iam.infrastructure.persistence.auth.JdbcIdentityAccessReader(jdbc,settings);
        var query = new com.rigour.tenant.iam.application.service.identity.IdentityAccessQuery("TENANT",ordinary.principalId(),ordinary.tenantId());
        assertThat(saved.name()).isEqualTo("张三");
        assertThat(reader.readCurrentUser(query).displayName()).isEqualTo("张三");
        assertThat(reader.readCurrentUser(new com.rigour.tenant.iam.application.service.identity.IdentityAccessQuery("TENANT",admin.principalId(),admin.tenantId())).displayName()).isEqualTo("admin");
        assertThatThrownBy(() -> store.save(admin,ordinary.principalId(),command))
                .isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);
        assertThat(reader.readCurrentUser(query).displayName()).isEqualTo("张三");
    }

    UUID user(UUID tenant, String name, boolean protectedRole) {
        UUID user = UUID.randomUUID(), assignedRole = UUID.randomUUID();
        jdbc.update("INSERT INTO iam_user(id,tenant_id,username,display_name,status,created_at,updated_at) VALUES(?,?,?,?,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", bin(user), bin(tenant), name, name);
        jdbc.update("INSERT INTO iam_app_member(tenant_id,application_id,user_id,member_kind,status) VALUES(?,?,?,'PROTECTED','ACTIVE')", bin(tenant), bin(app), bin(user));
        jdbc.update("INSERT INTO iam_app_role(tenant_id,application_id,id,role_code,role_name,protected_role) VALUES(?,?,?,?,'管理员',?)", bin(tenant), bin(app), bin(assignedRole), name, protectedRole);
        jdbc.update("INSERT INTO iam_app_member_role(tenant_id,application_id,user_id,role_id) VALUES(?,?,?,?)", bin(tenant), bin(app), bin(user), bin(assignedRole));
        return user;
    }

    @Test void directoryNeedsExplicitGrantAndNeverInheritsAutomaticNationalScope() {
        var node=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name)
                SELECT ?,?,?,id,'PAGE','客户管理' FROM iam_resource WHERE permission_code='crm:person:read'
                """,bin(admin.tenantId()),bin(app),bin(node));
        assertThat(settings.permissions(admin)).doesNotContain("crm:person:read");
        assertThat(authorization.proposed(admin,"crm:person:read").functionAllowed()).isFalse();
        jdbc.update("INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id) VALUES(?,?,?,?)",
                bin(admin.tenantId()),bin(app),bin(role),bin(node));
        jdbc.update("UPDATE iam_app_settings SET version=version+1 WHERE tenant_id=?",bin(admin.tenantId()));
        var granted=authorization.proposed(admin,"crm:person:read");
        assertThat(granted.functionAllowed()).isTrue();
        assertThat(granted.clauses()).isEmpty(); // no explicit CUSTOMER clause in this role fixture
    }

    @Test void wecomNeedsExplicitGrantAndNeverInheritsAutomaticNationalScope() {
        var node=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name)
                SELECT ?,?,?,id,'PAGE','企微客户' FROM iam_resource WHERE permission_code='crm:wecom-customer:read'
                """,bin(admin.tenantId()),bin(app),bin(node));
        assertThat(settings.permissions(admin)).doesNotContain("crm:wecom-customer:read");
        assertThat(authorization.proposed(admin,"crm:wecom-customer:read").functionAllowed()).isFalse();
        jdbc.update("INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id) VALUES(?,?,?,?)",
                bin(admin.tenantId()),bin(app),bin(role),bin(node));
        jdbc.update("UPDATE iam_app_settings SET version=version+1 WHERE tenant_id=?",bin(admin.tenantId()));
        var granted=authorization.proposed(admin,"crm:wecom-customer:read");
        assertThat(granted.functionAllowed()).isTrue();
        assertThat(granted.clauses()).isEmpty(); // no explicit CUSTOMER clause in this role fixture
    }

    @Test void sourceNeedsExplicitGrantAndNeverInheritsAutomaticNationalScope() {
        var node=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name)
                SELECT ?,?,?,id,'BUTTON','查看门店来源' FROM iam_resource WHERE permission_code='crm:store:source-read'
                """,bin(admin.tenantId()),bin(app),bin(node));
        assertThat(settings.permissions(admin)).doesNotContain("crm:store:source-read");
        assertThat(authorization.proposed(admin,"crm:store:source-read").functionAllowed()).isFalse();
        jdbc.update("INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id) VALUES(?,?,?,?)",
                bin(admin.tenantId()),bin(app),bin(role),bin(node));
        jdbc.update("UPDATE iam_app_settings SET version=version+1 WHERE tenant_id=?",bin(admin.tenantId()));
        var granted=authorization.proposed(admin,"crm:store:source-read");
        assertThat(granted.functionAllowed()).isTrue();
        assertThat(granted.clauses()).isEmpty(); // no explicit CUSTOMER clause in this role fixture
    }

    @Test void newFunctionsAreAutomaticForBuiltInAdministratorOnly() {
        assertThat(settings.permissions(admin)).containsExactly(action);
        assertThat(settings.permissions(ordinary)).isEmpty();
        assertThat(settings.protectedAdministrator(ordinary)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM iam_app_role_grant WHERE tenant_id=?", Integer.class, bin(admin.tenantId()))).isZero();
        assertThat(settings.permissionsExcludingRole(admin, role)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"supply.bi.sales", "supply.bi.city-operating", "supply.bi.payment-risk"})
    void dashboardNeedsItsReadActionAndHonorsTheRolesSavedScope(String route) {
        var employee = mock(AppEmployeeClient.class);
        when(employee.employee(ordinary.tenantId(), "CITY-EMPLOYEE")).thenReturn(
                new AppEmployeeClient.Employee(1, "CITY-EMPLOYEE", "城市负责人", "ACTIVE",
                        6L, "测试城市", "CITY", "城市负责人", java.util.List.of(1L, 6L),
                        0, 0, 0, true, null));
        var manager = new DataSourceTransactionManager(ds);
        settings = new JdbcAppSettingsStore(jdbc, manager, employee);
        var roleStore = new JdbcAppRoleStore(jdbc, settings, manager,
                mock(AppReferenceValidator.class), employee);
        authorization = new JdbcAppAuthorizationStore(jdbc, settings, roleStore, employee, mock(AppReferenceClient.class));
        byte[] tenant = bin(ordinary.tenantId()), user = bin(ordinary.principalId());
        jdbc.update("UPDATE iam_app_member SET member_kind='BUSINESS' WHERE tenant_id=? AND user_id=?", tenant, user);
        jdbc.update("INSERT INTO iam_app_employee_binding(tenant_id,application_id,user_id,employee_code,hr_revision,hr_access_version) VALUES(?,?,?,'CITY-EMPLOYEE',0,0)", tenant, bin(app), user);
        byte[] assignedRole = jdbc.queryForObject("SELECT role_id FROM iam_app_member_role WHERE tenant_id=? AND user_id=?", byte[].class, tenant, user);
        jdbc.update("UPDATE iam_app_role SET data_scope_mode='DEPARTMENT' WHERE tenant_id=? AND id=?", tenant, assignedRole);
        jdbc.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name)
                SELECT ?,r.application_id,r.id,NULL,r.id,r.resource_type,r.display_name
                FROM iam_resource r WHERE r.id IN (
                    UUID_TO_BIN('019facf2-0000-7000-8000-000000000050'),
                    UUID_TO_BIN('019facf2-0000-7000-8000-000000000065'),
                    UUID_TO_BIN('019facf2-0000-7000-8000-000000000240'),
                    UUID_TO_BIN('019facf2-0000-7000-8000-000000000379'),
                    UUID_TO_BIN('019facf2-0000-7000-8000-000000000375'))
                """, tenant);
        jdbc.update("UPDATE iam_app_menu_node SET parent_id=UUID_TO_BIN('019facf2-0000-7000-8000-000000000065') WHERE tenant_id=? AND id IN (UUID_TO_BIN('019facf2-0000-7000-8000-000000000240'),UUID_TO_BIN('019facf2-0000-7000-8000-000000000379'),UUID_TO_BIN('019facf2-0000-7000-8000-000000000375'))", tenant);
        byte[] selectedPage = jdbc.queryForObject("SELECT resource_id FROM iam_resource_ui WHERE route_key=?", byte[].class, route);
        jdbc.update("INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id) VALUES(?,?,?,?)", tenant, bin(app), assignedRole, selectedPage);
        assertThat(settings.context(ordinary).permissions()).doesNotContain("analytics:dashboard:read");
        byte[] readAction = jdbc.queryForObject("SELECT id FROM iam_resource WHERE resource_code='SUPPLY_CHAIN.API.ANALYTICS_SUPPLY_DASHBOARD_READ'", byte[].class);
        jdbc.update("INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,visible) SELECT ?,application_id,id,parent_id,id,'BUTTON',display_name,0 FROM iam_resource WHERE id=?",
                tenant, readAction);
        jdbc.update("INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id) VALUES(?,?,?,?)", tenant, bin(app), assignedRole, readAction);
        settings.bump(ordinary);
        assertThat(settings.context(ordinary).permissions()).containsExactly("analytics:dashboard:read");
        assertThat(settings.navigation(ordinary)).singleElement().satisfies(group ->
                assertThat(group.children()).singleElement().satisfies(node ->
                        assertThat(node.routeKey()).isEqualTo(route)));
        var snapshot = authorization.proposed(ordinary, "analytics:dashboard:read");
        assertThat(snapshot.functionAllowed()).isTrue();
        assertThat(snapshot.clauses()).singleElement().satisfies(clause -> {
            assertThat(clause.scopeMode()).isEqualTo("DEPARTMENT");
            assertThat(clause.departments().references()).containsExactly("6");
            assertThat(clause.includeDescendants()).isFalse();
        });
        jdbc.update("UPDATE iam_app_role SET data_scope_mode='MANAGED' WHERE tenant_id=? AND id=?", tenant, assignedRole);
        settings.bump(ordinary);
        when(employee.employee(ordinary.tenantId(), "CITY-EMPLOYEE")).thenReturn(
                new AppEmployeeClient.Employee(1, "CITY-EMPLOYEE", "城市负责人", "ACTIVE",
                        6L, "测试城市", "CITY", "城市负责人", java.util.List.of(1L, 5L, 6L),
                        0, 1, 0, true, null, java.util.List.of(5L)));
        assertThat(authorization.proposed(ordinary, "analytics:dashboard:read").clauses())
                .singleElement().satisfies(clause -> {
                    assertThat(clause.departments().references()).containsExactly("5");
                    assertThat(clause.includeDescendants()).isTrue();
                });
        jdbc.update("UPDATE iam_app_role SET data_scope_mode='SELF' WHERE tenant_id=? AND id=?", tenant, assignedRole);
        settings.bump(ordinary);
        assertThat(authorization.proposed(ordinary, "analytics:dashboard:read").clauses())
                .singleElement().satisfies(clause -> {
                    assertThat(clause.scopeMode()).isEqualTo("SELF");
                    assertThat(clause.includeDescendants()).isFalse();
                });
        jdbc.update("UPDATE iam_app_role SET data_scope_mode='DEPARTMENT' WHERE tenant_id=? AND id=?", tenant, assignedRole);
        settings.bump(ordinary);
        // 本部门来自登录人当前 HR 部门，而不是固定城市或角色名。
        when(employee.employee(ordinary.tenantId(), "CITY-EMPLOYEE")).thenReturn(
                new AppEmployeeClient.Employee(1, "CITY-EMPLOYEE", "城市负责人", "ACTIVE",
                        20L, "杭州市", "CITY", "城市负责人", java.util.List.of(1L, 20L),
                        0, 0, 0, true, null));
        assertThat(authorization.proposed(ordinary, "analytics:dashboard:read").clauses())
                .singleElement().satisfies(clause ->
                        assertThat(clause.departments().references()).containsExactly("20"));
        jdbc.update("UPDATE iam_app_role SET data_scope_mode='ALL' WHERE tenant_id=? AND id=?", tenant, assignedRole);
        settings.bump(ordinary); // Simulate the same version publication as saveRole.
        assertThat(authorization.proposed(ordinary, "analytics:dashboard:read").clauses())
                .singleElement().satisfies(clause -> {
                    assertThat(clause.scopeMode()).isEqualTo("ALL");
                    assertThat(clause.departments().mode()).isEqualTo("ALL");
                });
        assertThat(authorization.proposed(ordinary, "analytics:refresh:write").functionAllowed()).isFalse();
        assertThat(authorization.proposed(ordinary, "analytics:city-cost:write").functionAllowed()).isFalse();
        assertThat(authorization.proposed(ordinary, "supply:user:read").functionAllowed()).isFalse();
        jdbc.update("UPDATE iam_app_member SET status='DISABLED' WHERE tenant_id=? AND user_id=?", tenant, user);
        assertThat(settings.permissions(ordinary)).isEmpty();
        jdbc.update("UPDATE iam_app_member SET status='ACTIVE' WHERE tenant_id=? AND user_id=?", tenant, user);
        jdbc.update("DELETE FROM iam_app_role_grant WHERE tenant_id=? AND role_id=?", tenant, assignedRole);
        settings.bump(ordinary);
        assertThat(settings.permissions(ordinary)).isEmpty();
        assertThat(settings.navigation(ordinary)).isEmpty();
    }

    @Test void navigationReadsSavedNamesHierarchyOrderAndVisibility() {
        UUID group = UUID.randomUUID();
        jdbc.update("INSERT INTO iam_app_menu_node(tenant_id,application_id,id,node_type,display_name,sort_order) VALUES(?,?,?,'MENU','华东业务',7)", bin(admin.tenantId()), bin(app), bin(group));
        jdbc.update("UPDATE iam_app_menu_node SET parent_id=?,display_name='杭州客户',sort_order=23,icon_key='User' WHERE tenant_id=? AND id=?", bin(group), bin(admin.tenantId()), bin(page));
        var tree = settings.navigation(admin);
        assertThat(tree).hasSize(1);
        assertThat(tree.getFirst().displayName()).isEqualTo("华东业务");
        var child = tree.getFirst().children().getFirst();
        assertThat(child.displayName()).isEqualTo("杭州客户");
        assertThat(child.sortOrder()).isEqualTo(23);
        assertThat(child.iconKey()).isEqualTo("User");
        assertThat(child.routePath()).isEqualTo("/supply-chain/crm/customers/profiles");
        jdbc.update("UPDATE iam_app_menu_node SET visible=0 WHERE tenant_id=? AND id=?", bin(admin.tenantId()), bin(group));
        assertThat(settings.navigation(admin).getFirst().children().getFirst().visible()).isFalse();
        assertThat(settings.permissions(admin)).contains(action); // 隐藏不等于禁用。
        assertThat(settings.navigation(ordinary)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"crm:customer,CUSTOMER", "erp:inventory,INVENTORY", "order:sales,ORDER", "hr:employee,EMPLOYEE", "analytics:dashboard,ANALYTICS"})
    void administratorDataScopeCoversCurrentTenantWithoutPerActionSeedRules(String prefix, String objectType) {
        action = prefix + ":test-" + button.toString().substring(0, 8);
        jdbc.update("UPDATE iam_resource SET permission_code=? WHERE id=?", action, bin(button));
        var snapshot = authorization.proposed(admin, action);
        assertThat(snapshot.tenantId()).isEqualTo(admin.tenantId());
        assertThat(snapshot.functionAllowed()).isTrue();
        assertThat(snapshot.clauses()).singleElement().satisfies(clause -> {
            assertThat(clause.roleId()).isEqualTo(role);
            assertThat(clause.objectType()).isEqualTo(objectType);
            assertThat(clause.scopeMode()).isEqualTo("ALL");
            assertThat(clause.departments().mode()).isEqualTo("ALL");
            assertThat(clause.regions().mode()).isEqualTo("ALL");
            assertThat(clause.warehouses().mode()).isEqualTo("ALL");
        });
        assertThat(snapshot.regionLimit().mode()).isEqualTo("ALL");
        assertThat(snapshot.warehouseLimit().mode()).isEqualTo("ALL");
        var unknown = authorization.proposed(admin, "crm:customer:unknown");
        assertThat(unknown.functionAllowed()).isFalse();
        assertThat(unknown.clauses()).isEmpty();
    }

    @Test void noOtherTenantOrUnsubscribedOrDisabledFunctionAccess() {
        UUID otherTenant = tenant();
        Actor wrongTenant = new Actor("TENANT", admin.principalId(), otherTenant);
        assertThat(settings.permissions(wrongTenant)).isEmpty();
        assertThatThrownBy(() -> settings.navigation(wrongTenant)).isInstanceOf(AccessDeniedException.class);
        jdbc.update("UPDATE iam_app_menu_node SET status='DISABLED' WHERE tenant_id=? AND id=?", bin(admin.tenantId()), bin(page));
        assertThat(settings.permissions(admin)).doesNotContain(action);
        jdbc.update("UPDATE iam_app_menu_node SET status='ACTIVE' WHERE tenant_id=? AND id=?", bin(admin.tenantId()), bin(page));
        jdbc.update("DELETE FROM iam_package_resource WHERE resource_id=?", bin(button));
        assertThat(settings.permissions(admin)).doesNotContain(action);
    }

    @ParameterizedTest @ValueSource(strings={"iam_user", "iam_app_member", "iam_app_role"})
    void disabledIdentityOrRoleImmediatelyLosesAdministratorAccess(String table) {
        String key = table.equals("iam_app_member") ? "user_id" : "id";
        UUID id = table.equals("iam_app_role") ? role : admin.principalId();
        jdbc.update("UPDATE " + table + " SET status='DISABLED' WHERE tenant_id=? AND " + key + "=?", bin(admin.tenantId()), bin(id));
        assertThat(settings.protectedAdministrator(admin)).isFalse();
        assertThat(settings.permissions(admin)).isEmpty();
        assertThatThrownBy(() -> authorization.proposed(admin, action)).isInstanceOf(AccessDeniedException.class);
    }
}
