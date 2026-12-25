package com.rigour.tenant.iam;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.mysql.MySQLContainer;
import javax.sql.DataSource;

class StoreNavigationMigrationTest {
    private static final String ROOT="SUPPLY_CHAIN.MENU.CRM", STORES="SUPPLY_CHAIN.SECTION.CRM.STORES";
    private static final String SCRIPT="db/migration/V183__crm_store_navigation.sql";

    private static void replay(DataSource source,String script) throws Exception {
        try (var c=source.getConnection()) {
            try (var statement=c.createStatement()) {
                statement.execute("SET SESSION innodb_lock_wait_timeout=2");
                ScriptUtils.executeSqlScript(c,new ClassPathResource(script));
            }
            finally { try (var stmt=c.createStatement()) { stmt.execute("ROLLBACK"); } }
        }
    }

    @Test void fiveGroupsPreserveExistingPagesAndCustomTabs() throws Exception {
        String url=System.getenv("CRM_GROUPS_TEST_IAM");
        if(url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/people_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only disposable local schemas");
        try(var mysql=new MySQLContainer("mysql:8.4")){
            if(url==null)mysql.start();
            var source=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var fixture=new WecomNavigationMigrationTest();
            var db=fixture.db=new JdbcTemplate(source);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();
            IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration")
                    .target("184").load().migrate();
            var ok=fixture.createTenant("stock",ROOT,STORES);
            var edited=fixture.createTenant("edited",ROOT,STORES);
            for(var tenant:java.util.List.of(ok,edited)){
                db.update("""
                    UPDATE iam_app_menu_node n JOIN iam_resource r ON r.id=n.resource_id
                    SET n.display_name=r.display_name,n.sort_order=r.sort_order WHERE n.tenant_id=?
                    """,tenant);
                for(int i=0;i<3;i++)db.update("""
                    INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order)
                    SELECT n.tenant_id,n.application_id,UUID_TO_BIN(UUID()),n.id,r.id,r.resource_type,r.display_name,r.sort_order
                    FROM iam_app_menu_node n JOIN iam_resource r ON r.parent_id=n.resource_id
                    WHERE n.tenant_id=? AND r.resource_type IN ('MENU','PAGE')
                    AND NOT EXISTS(SELECT 1 FROM iam_app_menu_node x WHERE x.tenant_id=n.tenant_id AND x.resource_id=r.id)
                    """,tenant);
                db.update("UPDATE iam_app_menu_node SET version=2 WHERE tenant_id=? AND display_name='门店管理'",tenant);
                db.update("""
                    INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
                    SELECT r.tenant_id,r.application_id,r.id,n.id FROM iam_app_role r JOIN iam_app_menu_node n
                    ON n.tenant_id=r.tenant_id AND n.application_id=r.application_id
                    WHERE r.tenant_id=? AND n.node_type='PAGE' AND r.role_code='WORKER'
                    """,tenant);
            }
            db.update("""
                INSERT INTO iam_app_audit(id,tenant_id,application_id,actor_id,action_code,target_id,result,summary)
                SELECT UUID_TO_BIN(UUID()),tenant_id,application_id,UUID_TO_BIN(UUID()),'MENU_UPDATE',BIN_TO_UUID(id),'SUCCESS','changed'
                FROM iam_app_menu_node WHERE tenant_id=? AND display_name='门店管理'
                """,edited);
            db.update("UPDATE iam_app_menu_node SET visible=0 WHERE tenant_id=? AND display_name='合作门店'",edited);
            db.update("UPDATE iam_app_menu_node SET display_name='本地业务区域' WHERE tenant_id=? AND display_name='业务地区'",edited);
            db.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,node_type,display_name)
                SELECT tenant_id,application_id,UUID_TO_BIN(UUID()),id,'MENU','自定义' FROM iam_app_menu_node
                WHERE tenant_id=? AND display_name='订货客户'
                """,edited);
            String grants="SELECT CONCAT(HEX(tenant_id),HEX(role_id),HEX(menu_node_id)) FROM iam_app_role_grant ORDER BY 1";
            var before=db.queryForList(grants,String.class);
            var upgrade=IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration")
                    .target("185").load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            String groups="""
                SELECT CONCAT(g.display_name,'/',GROUP_CONCAT(n.display_name ORDER BY n.sort_order)) FROM iam_app_menu_node n
                JOIN iam_app_menu_node g ON g.tenant_id=n.tenant_id AND g.application_id=n.application_id AND g.id=n.parent_id
                WHERE n.tenant_id=? AND n.node_type='PAGE' AND g.visible=1 GROUP BY g.id,g.display_name,g.sort_order ORDER BY g.sort_order
                """;
            assertThat(db.queryForList(groups,String.class,ok)).containsExactly("客户经营/客户管理,企微客户",
                    "门店管理/全部门店,合作门店,公海门店,私海门店,门店提报","经营分析/门店覆盖","基础资料/客户类型",
                    "订货资料（过渡）/订货客户档案（旧）,收货地址,订货客户归属地区（旧）");
            String tabs="SELECT COUNT(*) FROM iam_app_menu_node WHERE tenant_id=? AND display_name IN ('门店名录','订货客户') AND visible=1";
            assertThat(db.queryForObject(tabs,Integer.class,ok)).isZero();
            assertThat(db.queryForObject(tabs,Integer.class,edited)).isEqualTo(2);
            assertThat(db.queryForList(groups,String.class,edited)).contains("门店名录/门店管理,合作门店");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_app_menu_node WHERE tenant_id=? AND display_name='本地业务区域'",Integer.class,edited)).isOne();
            var after=snapshot(db);
            replay(source,"db/migration/V185__crm_menu_groups.sql");
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat(snapshot(db)).isEqualTo(after);
            assertThat(db.queryForList(grants,String.class)).isEqualTo(before);
            for(var tenant:java.util.List.of(ok,edited)){
                assertThat(db.queryForObject("SELECT version FROM iam_app_settings WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(8);
                assertThat(db.queryForObject("SELECT policy_version FROM iam_tenant WHERE id=?",Integer.class,tenant)).isOne();
            }
        }
    }

    @Test void sourceButtonIsExplicitOnlyAndAtomic() throws Exception {
        String url=System.getenv("STORE_DETAIL_TEST_IAM");
        if(url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/people_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only disposable local schemas");
        try(var mysql=new MySQLContainer("mysql:8.4")){
            if(url==null)mysql.start();
            var source=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var fixture=new WecomNavigationMigrationTest();
            var db=fixture.db=new JdbcTemplate(source);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();
            IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration")
                    .target("183").load().migrate();
            var ok=install(fixture,"four");
            var hidden=install(fixture,"hidden");

            db.update("UPDATE iam_app_menu_node SET visible=0 WHERE tenant_id=? AND parent_id IS NULL",hidden);
            String script="db/migration/V184__crm_store_source_read.sql";
            var version="SELECT policy_version FROM iam_tenant WHERE id=?";
            long before=db.queryForObject(version,Long.class,ok);
            long other=db.queryForObject(version,Long.class,hidden);
            replay(source,script);
            assertThat(db.queryForObject(version,Long.class,ok)).isEqualTo(before+1);
            assertThat(db.queryForObject(version,Long.class,hidden)).isEqualTo(other);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_app_menu_node n JOIN iam_resource r ON n.resource_id=r.id WHERE r.permission_code='crm:store:source-read' AND n.node_type='BUTTON' AND n.visible=0",Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_app_role_grant g JOIN iam_app_menu_node n ON n.tenant_id=g.tenant_id AND n.id=g.menu_node_id JOIN iam_resource r ON r.id=n.resource_id WHERE r.permission_code='crm:store:source-read'",Integer.class)).isZero();
            var after=snapshot(db);
            replay(source,script);
            assertThat(snapshot(db)).isEqualTo(after);
            assertThat(db.queryForObject(version,Long.class,ok)).isEqualTo(before+1);
            db.update("UPDATE iam_app_menu_node SET parent_id=NULL WHERE tenant_id=? AND display_name='查看门店来源'",ok);
            db.update("DELETE p FROM iam_package_resource p JOIN iam_resource r ON r.id=p.resource_id WHERE r.permission_code='crm:store:source-read'");
            var conflict=snapshot(db);
            assertThatThrownBy(()->replay(source,script)).hasStackTraceContaining("ck_nav184");
            assertThat(snapshot(db)).isEqualTo(conflict);
            db.update("UPDATE iam_resource SET resource_type='PAGE' WHERE permission_code='crm:store:source-read'");
            assertThatThrownBy(()->replay(source,script)).hasStackTraceContaining("ck_nav184");
        }
    }

    @Test void renamesFactoryPagesOnlyAndInvalidatesEachTenantOnce() throws Exception {
        String url=System.getenv("STORE_NAV_TEST_IAM");
        if(url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/people_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only disposable local schemas");
        try(var mysql=new MySQLContainer("mysql:8.4")){
            if(url==null)mysql.start();
            var source=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var fixture=new WecomNavigationMigrationTest();
            var db=fixture.db=new JdbcTemplate(source);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();
            IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration")
                    .target("182").load().migrate();
            var ok=install(fixture,"four");
            var hidden=install(fixture,"hidden");
            var expired=install(fixture,"expired");
            var one=install(fixture,"single");
            var edited=install(fixture,"custom");
            var missing=install(fixture,"wrong");
            db.update("UPDATE iam_app_menu_node SET visible=0 WHERE tenant_id=? AND parent_id IS NULL",hidden);
            db.update("UPDATE iam_tenant_subscription SET status='EXPIRED' WHERE tenant_id=?",expired);
            db.update("UPDATE iam_app_menu_node SET visible=0 WHERE tenant_id=? AND node_type='PAGE' AND display_name<>'历史合作'",one);
            db.update("UPDATE iam_app_menu_node SET display_name='自定义' WHERE tenant_id=? AND display_name='全部门店'",edited);
            db.update("UPDATE iam_app_menu_node SET display_name='公海 ' WHERE tenant_id=? AND display_name='公海'",edited);
            db.update("UPDATE iam_app_menu_node SET status='DISABLED' WHERE tenant_id=? AND display_name='历史合作'",edited);
            db.update("""
                    INSERT INTO iam_app_audit(id,tenant_id,application_id,actor_id,action_code,target_id,result,summary)
                    SELECT UUID_TO_BIN(UUID()),tenant_id,application_id,UUID_TO_BIN(UUID()),'MENU_UPDATE',BIN_TO_UUID(id),'SUCCESS','modified'
                    FROM iam_app_menu_node WHERE tenant_id=? AND display_name='我的客户'
                    """,edited);
            db.update("UPDATE iam_app_menu_node SET parent_id=NULL WHERE tenant_id=? AND node_type='PAGE'",missing);
            db.update("DELETE FROM iam_app_role_grant WHERE tenant_id=?",one);
            var topology=snapshot(db);
            var policy="SELECT policy_version FROM iam_tenant WHERE id=?";
            long previous=db.queryForObject(policy,Long.class,ok);
            try (var writer=source.getConnection(); var lock=writer.prepareStatement(
                    "UPDATE iam_app_menu_node SET version=version+1 WHERE tenant_id=? AND display_name='全部门店'")) {
                writer.setAutoCommit(false);
                lock.setBytes(1,ok);
                assertThat(lock.executeUpdate()).isOne();
                assertThatThrownBy(()->replay(source,SCRIPT)).hasStackTraceContaining("Lock wait timeout");
                writer.rollback();
            }
            assertThat(db.queryForObject(policy,Long.class,ok)).isEqualTo(previous);
            db.update("UPDATE iam_resource_ui SET route_path='/supply-chain/crm/stores/public' WHERE route_key='supply.crm.menu'");
            assertThatThrownBy(()->replay(source,SCRIPT)).hasStackTraceContaining("ck_nav183");
            db.update("UPDATE iam_resource_ui SET route_path=NULL WHERE route_key='supply.crm.menu'");
            db.execute("CREATE TRIGGER fail183 BEFORE UPDATE ON iam_tenant FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='forced183'");
            assertThatThrownBy(()->replay(source,SCRIPT)).hasStackTraceContaining("forced183");
            db.execute("DROP TRIGGER fail183");
            String labels="SELECT display_name FROM iam_app_menu_node WHERE tenant_id=? AND node_type='PAGE'";
            assertThat(db.queryForList(labels,String.class,ok)).containsExactlyInAnyOrder("全部门店","历史合作","公海","我的客户");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_resource WHERE display_name='全部门店'",Integer.class)).isPositive();
            var upgrade=IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration").target("183").load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            replay(source,SCRIPT);
            assertThat(snapshot(db)).isEqualTo(topology);
            assertThat(db.queryForObject(policy,Long.class,ok)).isEqualTo(previous+1);
            assertThat(db.queryForObject(policy,Long.class,hidden)).isEqualTo(previous);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_resource WHERE resource_code LIKE 'SUPPLY_CHAIN.PAGE.CRM_STORE_%' AND display_name IN ('门店管理','合作门店','公海门店','私海门店')",Integer.class)).isEqualTo(4);
            assertThat(db.queryForList(labels,String.class,ok)).containsExactlyInAnyOrder("门店管理","合作门店","公海门店","私海门店");
            assertThat(db.queryForList(labels,String.class,one)).containsExactlyInAnyOrder("全部门店","合作门店","公海","我的客户");
            assertThat(db.queryForList(labels,String.class,edited)).containsExactlyInAnyOrder("自定义","历史合作","公海 ","我的客户");
            for(var t:java.util.List.of(ok,one,edited,hidden,expired,missing)){
                int changed=t==ok||t==one?1:0;
                assertThat(db.queryForObject("SELECT version FROM iam_app_settings WHERE tenant_id=?",Integer.class,t)).isEqualTo(7+changed);
                assertThat(db.queryForObject("SELECT version FROM iam_tenant WHERE id=?",Integer.class,t)).isEqualTo(changed);
                assertThat(db.queryForObject("SELECT SUM(version) FROM iam_app_menu_node WHERE tenant_id=?",Integer.class,t)).isEqualTo(t==ok?4:changed);
            }
        }
    }

    private static byte[] install(WecomNavigationMigrationTest fixture,String code){
        var tenant=fixture.createTenant(code,ROOT,STORES);
        for(int i=0;i<3;i++)
            fixture.db.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name,sort_order)
                SELECT n.tenant_id,n.application_id,UUID_TO_BIN(UUID()),n.id,r.id,r.resource_type,r.display_name,r.sort_order
                FROM iam_app_menu_node n JOIN iam_resource r ON r.parent_id=n.resource_id
                WHERE n.tenant_id=? AND r.resource_code IN ('SUPPLY_CHAIN.SECTION.CRM.OPERATIONS','SUPPLY_CHAIN.TABS.CRM.STORES',
                  'SUPPLY_CHAIN.PAGE.CRM_STORE_LIBRARY','SUPPLY_CHAIN.PAGE.CRM_STORE_COOPERATED',
                  'SUPPLY_CHAIN.PAGE.CRM_STORE_PUBLIC','SUPPLY_CHAIN.PAGE.CRM_STORE_MINE')
                AND NOT EXISTS(SELECT 1 FROM iam_app_menu_node x WHERE x.tenant_id=n.tenant_id AND x.resource_id=r.id)
                """,tenant);
        return tenant;
    }

    private static java.util.List<String> snapshot(JdbcTemplate db){
        return db.queryForList("""
                SELECT CONCAT_WS('/',HEX(tenant_id),HEX(id),HEX(parent_id),HEX(resource_id),sort_order,status,visible) FROM iam_app_menu_node
                UNION ALL SELECT CONCAT(HEX(tenant_id),HEX(role_id),HEX(menu_node_id)) FROM iam_app_role_grant
                UNION ALL SELECT CONCAT(HEX(tenant_id),HEX(role_id),HEX(resource_id)) FROM iam_role_resource
                UNION ALL SELECT CONCAT(HEX(package_version_id),HEX(resource_id)) FROM iam_package_resource
                UNION ALL SELECT CONCAT_WS('/',HEX(id),HEX(parent_id),resource_code,permission_code,sort_order,status) FROM iam_resource
                ORDER BY 1
                """,String.class);
    }
}
