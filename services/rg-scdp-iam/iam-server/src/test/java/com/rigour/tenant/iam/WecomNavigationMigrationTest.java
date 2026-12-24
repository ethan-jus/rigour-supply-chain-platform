package com.rigour.tenant.iam;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.SQLException;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WecomNavigationMigrationTest {
    private static final String SCRIPT = "db/migration/V180__restore_wecom_navigation.sql";
    private static final String ROOT = "SUPPLY_CHAIN.MENU.DINGHUOBAO";
    private static final String SECTION = "SUPPLY_CHAIN.SECTION.DINGHUOBAO.CONNECTIONS";
    private static final String SCOPE = "SUPPLY_CHAIN.PAGE.WECOM_SCOPE";
    JdbcTemplate db;

    @Test
    void repairsOnlyEligibleTenantsAndNeverRegrantsRevokedAccess() throws Exception {
        String url = System.getenv("WECOM_TEST_NAV");
        if (url != null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/wecom_scope_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only empty local test schemas");
        try (var mysql = new MySQLContainer("mysql:8.4")) {
            if (url == null) mysql.start();
            var source = url == null
                    ? new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    : new DriverManagerDataSource(url, "root", "");
            db = new JdbcTemplate(source);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();
            IamTestMigrations.configuration(source).locations("classpath:db/bootstrap", "classpath:db/migration")
                    .target("179").load().migrate();
            var path = """
                    SELECT COUNT(*) FROM iam_resource c JOIN iam_resource p ON c.parent_id=p.id
                    WHERE c.resource_code IN ('SUPPLY_CHAIN.PAGE.WECOM_SCOPE','SUPPLY_CHAIN.PAGE.WECOM_EVENT')
                      AND p.resource_code='SUPPLY_CHAIN.SECTION.DINGHUOBAO.CONNECTIONS'
                    """;
            assertThat(count(path)).isZero();
            var eligible = createTenant("nav-ok");
            var inactive = createTenant("nav-disabled");
            var expired = createTenant("nav-expired");
            var restricted = createTenant("nav-restricted");
            db.update("UPDATE iam_app_menu_node SET visible=0,status='DISABLED' WHERE tenant_id=? AND resource_id=?", inactive, resource(SECTION));
            db.update("UPDATE iam_tenant_subscription SET status='EXPIRED' WHERE tenant_id=?", expired);
            db.update("DELETE FROM iam_app_role_grant WHERE tenant_id=?", restricted);
            db.update("UPDATE iam_role_resource SET status='INACTIVE' WHERE tenant_id=?", restricted);
            db.update("""
                    INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name,status,visible)
                    SELECT ?,application_id,UUID_TO_BIN(UUID()),id,'PAGE','自定义停用','DISABLED',FALSE
                    FROM iam_resource WHERE resource_code=?
                    """, restricted, SCOPE);

            // Fail closed both before the first business change and after grants, before commit.
            db.update("UPDATE iam_resource_ui SET visible=0 WHERE resource_id=?", resource(SECTION));
            assertThatThrownBy(() -> replay(source)).hasStackTraceContaining("ck_wx180_catalog");
            db.update("UPDATE iam_resource_ui SET visible=1 WHERE resource_id=?", resource(SECTION));
            db.update("UPDATE iam_resource SET parent_id=? WHERE resource_code=?", resource(ROOT), SCOPE);
            assertThatThrownBy(() -> replay(source)).hasStackTraceContaining("ck_wx180_catalog");
            db.update("UPDATE iam_resource SET parent_id=NULL WHERE resource_code=?", SCOPE);
            db.execute("""
                    CREATE TRIGGER wx180_failure BEFORE UPDATE ON iam_tenant FOR EACH ROW
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='forced wx180 rollback'
                    """);
            assertThatThrownBy(() -> replay(source)).hasStackTraceContaining("forced wx180 rollback");
            db.execute("DROP TRIGGER wx180_failure");
            assertThat(count(path)).isZero();
            assertThat(nodes(eligible)).isZero();
            assertThat(menuVersion(eligible)).isEqualTo(7);
            assertThat(count("SELECT COUNT(*) FROM iam_package_resource WHERE resource_id=?", resource(SCOPE))).isZero();

            var upgrade = IamTestMigrations.configuration(source).locations("classpath:db/bootstrap", "classpath:db/migration").target("180").load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            upgrade.validate();
            assertThat(count(path)).isEqualTo(2);
            assertThat(count("""
                    SELECT COUNT(*) FROM iam_package_resource pr JOIN iam_resource r ON r.id=pr.resource_id
                    WHERE r.resource_code IN ('SUPPLY_CHAIN.PAGE.WECOM_SCOPE','SUPPLY_CHAIN.PAGE.WECOM_EVENT')
                        OR r.permission_code LIKE 'integration:wecom-%'
                    """)).isEqualTo(11);
            assertThat(nodes(eligible)).isEqualTo(11);
            assertThat(nodes(inactive)).isZero();
            assertThat(nodes(expired)).isZero();
            assertThat(nodes(restricted)).isEqualTo(6);
            assertThat(count("SELECT COUNT(*) FROM iam_app_menu_node WHERE tenant_id=? AND status='DISABLED' AND display_name='自定义停用'", restricted)).isOne();
            assertThat(menuVersion(eligible)).isEqualTo(8);
            assertThat(menuVersion(inactive)).isEqualTo(7);
            assertThat(menuVersion(expired)).isEqualTo(7);
            assertThat(count("""
                    SELECT COUNT(*) FROM iam_app_menu_node n JOIN iam_app_menu_node p
                      ON p.tenant_id=n.tenant_id AND p.application_id=n.application_id AND p.id=n.parent_id
                    JOIN iam_resource r ON r.id=n.resource_id AND r.parent_id=p.resource_id
                    WHERE n.tenant_id=? AND n.status='ACTIVE' AND
                      ((n.node_type='PAGE' AND n.visible=1) OR (n.node_type='BUTTON' AND n.visible=0))
                    """, eligible)).isEqualTo(11);
            var grants = """
                    SELECT COUNT(*) FROM iam_app_role_grant g
                    JOIN iam_app_menu_node n ON n.tenant_id=g.tenant_id AND n.application_id=g.application_id AND n.id=g.menu_node_id
                    JOIN iam_app_role a ON a.tenant_id=g.tenant_id AND a.application_id=g.application_id AND a.id=g.role_id
                    WHERE n.node_type<>'MENU'
                    """;
            assertThat(count(grants)).isEqualTo(9);
            assertThat(count(grants + " AND g.tenant_id=? AND a.protected_role=1", eligible)).isEqualTo(9);
            assertThat(count(grants + " AND n.display_name IN ('查看场景码运维','重试场景码回收')")).isZero();
            assertThat(count("SELECT COUNT(*) FROM iam_role_resource WHERE resource_id<>?", resource(ROOT))).isEqualTo(9);
            assertThat(count("SELECT COUNT(*) FROM iam_role_resource WHERE tenant_id=? AND resource_id<>?", eligible, resource(ROOT))).isEqualTo(9);

            db.update("DELETE FROM iam_app_role_grant WHERE tenant_id=?", eligible);
            db.update("UPDATE iam_role_resource SET status='INACTIVE' WHERE tenant_id=? AND resource_id=?", eligible, resource(SCOPE));
            var version = count("SELECT policy_version FROM iam_tenant WHERE id=?", eligible);
            replay(source);
            assertThat(count(grants)).isZero();
            assertThat(count("SELECT COUNT(*) FROM iam_role_resource WHERE tenant_id=? AND status='INACTIVE'", eligible)).isOne();
            assertThat(nodes(eligible)).isEqualTo(11);
            assertThat(menuVersion(eligible)).isEqualTo(8);
            assertThat(count("SELECT policy_version FROM iam_tenant WHERE id=?", eligible)).isEqualTo(version);
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
        }
    }

    private int count(String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }

    private int nodes(byte[] tenant) {
        return count("SELECT COUNT(*) FROM iam_app_menu_node WHERE tenant_id=? AND node_type<>'MENU' AND status='ACTIVE'", tenant);
    }

    private int menuVersion(byte[] tenant) {
        return count("SELECT version FROM iam_app_settings WHERE tenant_id=?", tenant);
    }

    private byte[] resource(String code) {
        return db.queryForObject("SELECT id FROM iam_resource WHERE resource_code=?", byte[].class, code);
    }

    private static void replay(DataSource source) throws SQLException {
        try (var connection = source.getConnection()) {
            try {
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(SCRIPT));
            } finally {
                // Same stop-on-error contract as the standalone DEV migration runner.
                try (var statement = connection.createStatement()) {
                    statement.execute("ROLLBACK");
                }
            }
        }
    }

    private byte[] createTenant(String code) {
        return createTenant(code, ROOT, SECTION);
    }

    byte[] createTenant(String code, String root, String section) {
        db.update("""
                INSERT INTO iam_tenant(id,tenant_code,company_name,status,created_at,updated_at)
                VALUES(UUID_TO_BIN(UUID()),?,?,'ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, code, code);
        var t = db.queryForObject("SELECT id FROM iam_tenant WHERE tenant_code=?", byte[].class, code);
        var app = db.queryForObject("SELECT id FROM iam_application WHERE app_code='SUPPLY_CHAIN'", byte[].class);
        db.update("""
                INSERT INTO iam_tenant_subscription(id,tenant_id,package_version_id,effective_from,effective_to,user_limit,status,created_at,updated_at)
                VALUES(UUID_TO_BIN(UUID()),?,UUID_TO_BIN('019facf3-0000-7000-8000-000000000002'),UTC_TIMESTAMP()-INTERVAL 1 DAY,
                  UTC_TIMESTAMP()+INTERVAL 1 YEAR,100,'ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, t);
        db.update("INSERT INTO iam_app_settings(tenant_id,application_id,authorization_mode,version) VALUES(?,?,'ACTIVE',7)", t, app);
        db.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,resource_id,node_type,display_name)
                VALUES(?,?,UUID_TO_BIN(UUID()),?,'MENU','同步')
                """, t, app, resource(root));
        db.update("""
                INSERT INTO iam_app_menu_node(tenant_id,application_id,id,parent_id,resource_id,node_type,display_name)
                SELECT ?,?,UUID_TO_BIN(UUID()),id,?,'MENU','业务接入' FROM iam_app_menu_node WHERE tenant_id=? AND resource_id=?
                """, t, app, resource(section), t, resource(root));
        db.update("""
                INSERT INTO iam_app_role(tenant_id,application_id,id,role_code,role_name,protected_role)
                VALUES(?,?,UUID_TO_BIN(UUID()),'SUPPLY_BOOTSTRAP_ADMIN','管理员',1),(?,?,UUID_TO_BIN(UUID()),'WORKER','普通',0)
                """, t, app, t, app);
        db.update("""
                INSERT INTO iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)
                SELECT r.tenant_id,r.application_id,r.id,n.id FROM iam_app_role r JOIN iam_app_menu_node n
                 ON n.tenant_id=r.tenant_id AND n.application_id=r.application_id WHERE r.tenant_id=? AND n.resource_id=?
                """, t, resource(root));
        db.update("""
                INSERT INTO iam_role(id,tenant_id,role_code,role_name,role_type,status,created_at,updated_at)
                VALUES(UUID_TO_BIN(UUID()),?,'TENANT_SUPER_ADMIN','管理员','SYSTEM','ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, t);
        db.update("""
                INSERT INTO iam_role_resource(tenant_id,role_id,resource_id,status,created_at,updated_at)
                SELECT tenant_id,id,?,'ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP() FROM iam_role WHERE tenant_id=?
                """, resource(root), t);
        return t;
    }
}
