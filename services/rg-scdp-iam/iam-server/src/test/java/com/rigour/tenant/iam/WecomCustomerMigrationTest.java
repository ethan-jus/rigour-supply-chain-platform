package com.rigour.tenant.iam;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.mysql.MySQLContainer;
import javax.sql.DataSource;

class WecomCustomerMigrationTest {
    private static final String ROOT="SUPPLY_CHAIN.MENU.CRM", STORES="SUPPLY_CHAIN.SECTION.CRM.STORES";
    private static final String SCRIPT="db/migration/V182__crm_wecom_customers.sql";

    private static void replay(DataSource source) throws Exception {
        try (var c=source.getConnection()) {
            try { ScriptUtils.executeSqlScript(c,new ClassPathResource(SCRIPT)); }
            finally { try (var stmt=c.createStatement()) { stmt.execute("ROLLBACK"); } }
        }
    }

    @Test void explicitOnlyAndAtomic() throws Exception {
        String url=System.getenv("CUSTOMER_TEST_IAM");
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
                    .target("180").load().migrate();
            var ok=fixture.createTenant("person-ok",ROOT,STORES);
            var hidden=fixture.createTenant("person-hide",ROOT,STORES);
            var expired=fixture.createTenant("person-exp",ROOT,STORES);
            IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration")
                    .target("181").load().migrate();
            db.update("UPDATE iam_app_menu_node SET visible=0 WHERE tenant_id=? AND display_name='客户经营'",hidden);
            db.update("UPDATE iam_tenant_subscription SET status='EXPIRED' WHERE tenant_id=?",expired);
            db.update("UPDATE iam_resource_ui SET route_path='/supply-chain/crm/people/wecom' WHERE route_key='supply.crm.menu'");
            assertThatThrownBy(()->replay(source)).hasStackTraceContaining("ck_p182_catalog");
            db.update("UPDATE iam_resource_ui SET route_path=NULL WHERE route_key='supply.crm.menu'");
            db.execute("CREATE TRIGGER fail182 BEFORE UPDATE ON iam_tenant FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='forced182'");
            assertThatThrownBy(()->replay(source)).hasStackTraceContaining("forced182");
            db.execute("DROP TRIGGER fail182");
            var pages="SELECT COUNT(*) FROM iam_resource WHERE permission_code='crm:wecom-customer:read'";
            assertThat(db.queryForObject(pages,Integer.class)).isZero();
            var upgrade=IamTestMigrations.configuration(source).locations("classpath:db/bootstrap","classpath:db/migration").target("182").load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(db.queryForObject(pages,Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_app_menu_node WHERE display_name='企微客户'",Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_app_role_grant",Integer.class)).isEqualTo(6);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_role_resource",Integer.class)).isEqualTo(3);
            db.update("UPDATE iam_app_menu_node SET visible=0,display_name='保留' WHERE tenant_id=? AND display_name='企微客户'",ok);
            replay(source);
            assertThat(db.queryForObject("SELECT version FROM iam_app_settings WHERE tenant_id=?",Integer.class,ok)).isEqualTo(9);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_app_menu_node WHERE node_type='PAGE' AND visible=0 AND display_name='保留'",Integer.class)).isOne();
        }
    }
}
