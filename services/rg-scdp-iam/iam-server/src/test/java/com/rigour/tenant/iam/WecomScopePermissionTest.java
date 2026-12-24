package com.rigour.tenant.iam;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import com.rigour.tenant.iam.domain.model.settings.AppScopeRules;
class WecomScopePermissionTest {
    @Test void migratesActionsAsEmployeeScoped() {

        String url=System.getenv("WECOM_TEST_IAM");
        if (url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/wecom_scope_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only empty local test schemas");
        try (var mysql=new MySQLContainer("mysql:8.4")) {
            if (url==null) mysql.start();
            var ds=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var db=new JdbcTemplate(ds);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();

            var init=IamTestMigrations.configuration(ds).locations("classpath:db/bootstrap","classpath:db/migration").target("171").load();
            init.migrate();
            var migration=IamTestMigrations.configuration(ds).locations("classpath:db/bootstrap","classpath:db/migration").load();
            assertThat(migration.migrate().migrationsExecuted).isEqualTo(6);
            migration.validate();
            assertThat(migration.migrate().migrationsExecuted).isZero();
            var actions=db.queryForList("SELECT permission_code FROM iam_resource WHERE permission_code LIKE 'integration:wecom-scope:%'",String.class);
            var reads=db.queryForList("SELECT permission_code FROM iam_resource WHERE permission_code LIKE 'crm:store:wecom-%'",String.class);
            assertThat(reads).hasSize(5).allMatch(p->"CUSTOMER".equals(AppScopeRules.objectType(p)));
            var scene=db.queryForList("SELECT permission_code FROM iam_resource WHERE permission_code LIKE '%:wecom-scene:%'",String.class);
            assertThat(scene).hasSize(5).allMatch(p->"EMPLOYEE".equals(AppScopeRules.objectType(p)));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_resource WHERE permission_code='crm:match:read'",
                    Integer.class)).isOne();
            assertThat(AppScopeRules.objectType("crm:match:read")).isEqualTo("CUSTOMER");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_resource WHERE permission_code='crm:match:person-confirm'",Integer.class)).isOne();
            assertThat(AppScopeRules.objectType("crm:match:person-confirm")).isEqualTo("CUSTOMER");
            var events=db.queryForList("SELECT permission_code FROM iam_resource WHERE permission_code LIKE 'integration:wecom-events:%'",String.class);
            assertThat(events).hasSize(3).allMatch(p->"EMPLOYEE".equals(AppScopeRules.objectType(p)));
            assertThat(actions).hasSize(4).allMatch(p->"EMPLOYEE".equals(AppScopeRules.objectType(p)));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM iam_resource_ui WHERE route_key='supply.integration.wecom-scope'",Integer.class)).isOne();
            assertThat(db.queryForObject("""
                    SELECT COUNT(*) FROM iam_app_role_grant g JOIN iam_app_role r ON r.tenant_id=g.tenant_id AND r.id=g.role_id
                    JOIN iam_app_menu_node n ON n.tenant_id=g.tenant_id AND n.id=g.menu_node_id
                    JOIN iam_resource a ON a.id=n.resource_id
                    WHERE (a.permission_code IN ('crm:match:read','crm:match:person-confirm') OR a.permission_code LIKE 'integration:wecom-scope:%' OR a.permission_code LIKE 'integration:wecom-events:%' OR a.permission_code LIKE '%:wecom-scene:%' OR a.permission_code LIKE 'crm:store:wecom-%') AND NOT r.protected_role
                    """,Integer.class)).isZero();
        }
    }
}
