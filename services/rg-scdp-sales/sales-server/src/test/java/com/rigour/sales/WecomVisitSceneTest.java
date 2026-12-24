package com.rigour.sales;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.sales.application.port.out.VisitSceneStore.Staff;
import com.rigour.sales.infrastructure.persistence.JdbcVisitSceneStore;
import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.encode;
import java.util.*;
import java.time.Clock;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mysql.MySQLContainer;

class WecomVisitSceneTest {
    @Test void migrationSelectionReplayAndClosure(){
        String url=System.getenv("WECOM_TEST_SALES");
        if(url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/wecom_scope_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Isolated MySQL only");
        try(var mysql=new MySQLContainer("mysql:8.4")){
            if(url==null)mysql.start();
            var source=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            Flyway.configure().dataSource(source).locations("classpath:db/migration").target("59").load().migrate();
            var migrations=Flyway.configure().dataSource(source).locations("classpath:db/migration").load();
            assertThat(migrations.migrate().migrationsExecuted).isOne();
            migrations.validate();
            assertThat(migrations.migrate().migrationsExecuted).isZero();
            try(var session=new SingleConnectionDataSource(source.getConnection(),true)){
                var db=new JdbcTemplate(session);
                var tx=new TransactionTemplate(new DataSourceTransactionManager(session));
                var store=new JdbcVisitSceneStore(db,Clock.systemUTC());
                UUID tenant=UUID.randomUUID(),capture=UUID.randomUUID(),profile=UUID.randomUUID();
                var staff=new Staff(tenant.toString(),UUID.randomUUID().toString(),"2",profile,"E");
                db.update("""
                        CREATE TEMPORARY TABLE sales_visit AS SELECT ? tenant_id,? id,? sales_profile_id,1 work_day_id,
                        1 crm_store_id,2 crm_ownership_id,3 crm_visit_id,'E' crm_employee_code,'CHECKED_IN' status,
                        0 offline_checkout,NULL checked_out_at
                        """,encode(tenant),encode(capture),encode(profile));
                db.update("""
                        CREATE TEMPORARY TABLE sales_work_day AS SELECT ? tenant_id,1 id,? sales_profile_id,
                        1 field_policy_version_id,'ACTIVE' status,UTC_DATE() business_date,'UTC' timezone_id
                        """,encode(tenant),encode(profile));
                db.update("CREATE TEMPORARY TABLE sales_field_policy_version AS SELECT ? tenant_id,1 id,TIME('22:00:00') business_day_cutoff",encode(tenant));
                var v=tx.execute(t->store.current(staff,capture,true));
                var call=new Call(v,Action.SELECT,UUID.randomUUID(),null,null,"20",null,v.cutoff());
                var grant=new Grant("a".repeat(64),1,1,"user",v.cutoff());
                var row=new Candidate(null,"20","FRIENDS","客户",0,"b".repeat(64));
                assertThatThrownBy(()->store.select(staff,call,grant,row,0)).hasMessageContaining("核实");
                tx.executeWithoutResult(t->{store.select(staff,call,grant,row,v.cutoff());t.setRollbackOnly();});
                assertThat(db.queryForList("SELECT * FROM sales_visit_wecom_outbox")).isEmpty();
                var first=tx.execute(t->store.select(staff,call,grant,row,v.cutoff()));
                assertThat(store.select(staff,call,grant,row,v.cutoff())).isEqualTo(first);
                assertThatThrownBy(()->store.select(staff,call,grant,new Candidate(null,"21","FRIENDS","乙",0,"c".repeat(64)),v.cutoff()))
                        .hasMessageContaining("核实");
                assertThat(db.queryForList("SELECT * FROM sales_visit_wecom_outbox WHERE state='PENDING'")).hasSize(1);
                assertThat(store.ended()).isEmpty();
                db.update("UPDATE sales_visit SET status='CANCELLED'");
                assertThatThrownBy(()->store.select(staff,call,grant,row,v.cutoff())).hasMessageContaining("核实");
                store.acknowledged(store.ended().getFirst());
                assertThat(store.ended()).isEmpty();
            }catch(java.sql.SQLException ex){throw new IllegalStateException(ex);}
        }
    }
}
