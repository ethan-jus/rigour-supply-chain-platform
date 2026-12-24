package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.service.ContactRoles;
import java.sql.Connection;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.MySQLContainer;

class StoreContactRoleMigrationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false,true})
    void upgradeAndRerunWithoutChangingLegacyData(boolean bootstrap) throws Exception {
        // The local override must designate a new, empty, loopback-only test schema.
        String url = System.getenv(bootstrap ? "CRM_ROLES_BOOTSTRAP_URL" : "CRM_ROLES_UPGRADE_URL");
        if (url != null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/crm_map_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only isolated local test schemas are allowed");
        try (var mysql = new MySQLContainer<>("mysql:8.4")) {
            if (url == null) mysql.start();
            var ds = url == null ? new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    : new DriverManagerDataSource(url,System.getenv("CRM_STORE_TEST_DB_USER"),System.getenv("CRM_STORE_TEST_DB_PASSWORD"));
            var db = new JdbcTemplate(ds);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();
            String[] locations = bootstrap ? new String[]{"classpath:db/migration","classpath:db/bootstrap"}
                    : new String[]{"classpath:db/migration"};
            if (!bootstrap) {
                Flyway.configure().dataSource(ds).locations(locations).target("37").load().migrate();
                seed(db);
            }
            var flyway = Flyway.configure().dataSource(ds).locations(locations).target("54").load();
            flyway.migrate();
            flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            if (bootstrap) seed(db);
            emailUpgrade(ds,db,locations,bootstrap);
            var before = db.queryForMap("SELECT * FROM crm_store_contact");
            assertThat(db.queryForList("SELECT * FROM crm_store_contact_role")).isEmpty();
            try (var conn = ds.getConnection()) {
                batch(conn, false);
                batch(conn, false);
                assertThat(db.queryForObject("SELECT role_code FROM crm_store_contact_role",String.class))
                        .isEqualTo(ContactRoles.text("老板、采购").code());
                assertThat(db.queryForMap("SELECT * FROM crm_store_contact")).isEqualTo(before);
                db.update("UPDATE crm_store_contact SET role_name='店长'");
                batch(conn, false);
                assertThat(db.queryForObject("SELECT role_name FROM crm_store_contact_role",String.class)).isEqualTo("老板、采购");
                batch(conn, true);
                assertThat(db.queryForObject("SELECT role_name FROM crm_store_contact_role",String.class)).isEqualTo("店长");
                db.update("INSERT INTO crm_store_contact_role VALUES ('t',1,2,'D_OWNER','老板',1,NOW(),NOW(),'editor','editor')");
                db.update("UPDATE crm_store_contact SET role_name='冲突'");
                batch(conn,true);
                assertThat(db.queryForList("SELECT role_name FROM crm_store_contact_role ORDER BY sort_order",String.class))
                        .containsExactly("店长","老板");
                db.update("UPDATE crm_store_contact SET role_name='店长'");
                ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/maintenance/contact_roles_check.sql"));
            }
            for (var value : List.of("'wrong',1,2,'D_NEW','新',2", "'t',1,2,'D_NEW','新',1",
                    "'t',1,2,'d_owner','重复',2", "'t',1,2,'D_BAD','负值',-1")) {
                assertThatThrownBy(() -> db.update("INSERT INTO crm_store_contact_role VALUES ("+value+",NOW(),NOW(),'x','x')"))
                        .isInstanceOf(org.springframework.dao.DataAccessException.class);
            }
        }
    }

    private static void emailUpgrade(DriverManagerDataSource ds,JdbcTemplate db,String[] locations,boolean bootstrap) throws Exception {
        var script = new ClassPathResource("db/migration/V55__contact_email.sql");
        String type = " CHECK (method_type IN ('PHONE','WECHAT_HINT'))";
        String alter = "ALTER TABLE crm_contact_method ";
        if (bootstrap) {
            db.execute(alter+"ADD CONSTRAINT extra_type"+type);
            try (var conn = ds.getConnection()) {
                assertThatThrownBy(() -> ScriptUtils.executeSqlScript(conn,script)).hasMessageContaining("PREPARE");
            }
            db.execute(alter+"DROP CHECK crm_contact_method_chk_1, DROP CHECK extra_type");
            try (var conn = ds.getConnection()) {
                assertThatThrownBy(() -> ScriptUtils.executeSqlScript(conn,script)).hasMessageContaining("PREPARE");
            }
            db.execute(alter+"ADD CONSTRAINT legacy_method_type"+type);
        } else {
            try (var blocker = ds.getConnection(); var migration = ds.getConnection()) {
                blocker.setAutoCommit(false);
                blocker.createStatement().execute("SELECT id FROM crm_contact_method LIMIT 1");
                migration.createStatement().execute("SET SESSION lock_wait_timeout=1");
                assertThatThrownBy(() -> ScriptUtils.executeSqlScript(migration,script)).hasMessageContaining("EXECUTE");
                blocker.rollback();
            }
        }
        String insert = """
                INSERT INTO crm_contact_method(id,tenant_id,contact_id,method_type,method_value,created_at,updated_at,created_by,updated_by)
                VALUES(?,'t',?,'EMAIL','Test@example.com',NOW(),NOW(),'a','a')
                """;
        assertThatThrownBy(() -> db.update(insert,3,2)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        var upgrade = Flyway.configure().dataSource(ds).locations(locations).target("55").load();
        upgrade.migrate();
        upgrade.validate();
        assertThat(upgrade.migrate().migrationsExecuted).isZero();
        assertThat(db.update(insert,3,2)).isOne();
        assertThatThrownBy(() -> db.update(insert,4,2)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> db.update(insert,5,99)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        for (String change : List.of("status_code='VERIFIED'","status_code='OTHER'","method_type='OTHER'"))
            assertThatThrownBy(() -> db.update("UPDATE crm_contact_method SET "+change))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(db.queryForObject("SELECT status_code FROM crm_contact_method",String.class)).isEqualTo("PENDING");
    }

    private static void batch(Connection conn, boolean repair) throws Exception {
        try (var stmt = conn.createStatement()) {
            stmt.execute("SET @tenant='t', @after_store=0, @after_contact=0, @repair_seed="+(repair?1:0));
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/maintenance/contact_roles_batch.sql"));
        }
    }

    private static void seed(JdbcTemplate db) {
        db.update("""
            INSERT INTO crm_store_master(id,tenant_id,created_at,updated_at,created_by,updated_by,name,address,
            admin_area_code,admin_area_version,area_resolution)
            VALUES(1,'t',NOW(),NOW(),'a','a','甲店','地址','330105','TEST','COUNTY')
            """);
        db.update("INSERT INTO crm_contact_person(id,tenant_id,name,created_at,updated_at,created_by,updated_by) VALUES(2,'t','甲',NOW(),NOW(),'a','a')");
        db.update("""
            INSERT INTO crm_store_contact(tenant_id,store_id,contact_id,role_name,created_at,updated_at,created_by,updated_by)
            VALUES('t',1,2,'老板、采购',NOW(),NOW(),'a','a')
            """);
    }
}
