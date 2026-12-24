package com.rigour.hr.api;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import com.rigour.hr.infrastructure.persistence.repository.WecomStaffQuery;
import static com.rigour.hr.api.v1.model.WecomStaff.*;
import com.rigour.shared.context.*;
import java.time.Instant;
class WecomStaffTest {
    @Test void ordinaryIdentityCannotReadNumbers(){
        assertThatThrownBy(()->WecomStaffController.tenant(VERIFY)).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void exactServiceAndIndependentPermissionRequired(){
        var tenant=UUID.randomUUID();
        var integration=UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (var context=org.mockito.Mockito.mockStatic(AuthorizationContext.class)){
            for (var mode:List.of("TENANT","OTHER","READ","VERIFY")){
                var actor=new CallerIdentity(mode.equals("TENANT")?"TENANT":"SERVICE",
                        mode.equals("OTHER")?UUID.randomUUID():integration,tenant,mode.equals("TENANT")?integration:null,null,UUID.randomUUID(),
                        0,0,0,Set.of(),Set.of(mode.equals("READ")?READ:VERIFY));
                context.when(AuthorizationContext::requireCurrent).thenReturn(actor);
                if (mode.equals("VERIFY")) assertThat(WecomStaffController.tenant(VERIFY)).isEqualTo(tenant.toString());
                else assertThatThrownBy(()->WecomStaffController.tenant(VERIFY)).isInstanceOf(AuthorizationDeniedException.class);
            }
        }
    }

    @Test void verifiesOnlyRequestedActiveAssignments() throws Exception {

        String url=System.getenv("WECOM_TEST_HR");
        if (url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/wecom_scope_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only empty local test schemas");
        try (var mysql=new MySQLContainer("mysql:8.4")) {
            if (url==null) mysql.start();
            var ds=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var db=new JdbcTemplate(ds);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();

            Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration").load().migrate();
            db.update("INSERT INTO hr_organization_state(tenant_id,version) VALUES('t',1)");
            db.update("INSERT INTO hr_department(id,tenant_id,department_code,department_name) VALUES(10,'t','S','销售部')");
            db.update("INSERT INTO hr_position(tenant_id,position_code,position_name) VALUES('t','P','销售')");
            db.update("INSERT INTO hr_employee(id,tenant_id,employee_code,employee_name,department_id,mobile,primary_position_code) VALUES(101,'t','E','甲',10,'13800000000','P')");
            db.update("""
                    INSERT INTO hr_employee_assignment(tenant_id,employee_code,department_id,department_name_snapshot,
                        position_code,position_name_snapshot,effective_from,actor_id)
                    VALUES('t','E',10,'销售部','P','销售',UTC_TIMESTAMP(6),'admin')
                    """);
            var q=new WecomStaffQuery(db);
            var page=q.staff("t","10",0,null);
            assertThat(page.items()).hasSize(1);
            assertThat(page.items().getFirst().assigned()).isTrue();
            assertThat(page.toString()).doesNotContain("13800000000");
            var cmd=new Verify(UUID.randomUUID(),"10",1,Instant.now().plusSeconds(20),Map.of("101",1L));
            assertThat(q.numbers("t",cmd).values()).containsEntry("101","13800000000");
            assertThat(q.numbers("t",cmd).toString()).doesNotContain("13800000000");
            assertThatThrownBy(()->q.numbers("other",cmd)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(()->q.staff("t","10",0,2L)).isInstanceOf(RuntimeException.class);
            // The actual schema rejects two open assignments. Shadow only this connection with
            // unconstrained synthetic data to verify paging even if an upstream import duplicates rows.
            String copy="INSERT INTO hr_employee_assignment(tenant_id,employee_code,department_id,"
                    +"department_name_snapshot,position_code,position_name_snapshot,effective_from,actor_id) "
                    +"VALUES('t','E',10,'销售部','P','销售',UTC_TIMESTAMP(6),'admin')";
            assertThatThrownBy(()->db.update(copy)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
            try (var isolated=new org.springframework.jdbc.datasource.SingleConnectionDataSource(ds.getConnection(),true)) {
                var fixture=new JdbcTemplate(isolated);
                fixture.execute("CREATE TEMPORARY TABLE hr_employee_assignment AS "
                        +"SELECT tenant_id,employee_code,department_id,department_name_snapshot,position_code,"
                        +"position_name_snapshot,effective_from,effective_to,actor_id FROM hr_employee_assignment");
                fixture.update(copy);
                assertThat(fixture.queryForObject("SELECT COUNT(*) FROM hr_employee_assignment",Integer.class)).isEqualTo(2);
                var reader=new WecomStaffQuery(fixture);
                var once=reader.staff("t","10",0,null);
                assertThat(once.complete()).isTrue();
                assertThat(once.items()).containsExactly(page.items().getFirst());
                assertThat(once.items().getFirst().assigned()).isTrue();
                assertThat(reader.numbers("t",cmd).values()).containsOnlyKeys("101");
            }
            db.update("UPDATE hr_employee SET leave_date=UTC_TIMESTAMP(6) WHERE id=101");
            assertThat(q.staff("t","10",0,null).items()).isEmpty();
            assertThatThrownBy(()->q.numbers("t",cmd)).isInstanceOf(RuntimeException.class);
        }
    }
}
