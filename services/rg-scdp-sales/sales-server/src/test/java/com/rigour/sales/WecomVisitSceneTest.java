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

import com.rigour.sales.application.service.PersonLinkDelivery;
import com.rigour.sales.infrastructure.persistence.JdbcPersonLinkOutbox;
import com.rigour.merchant.api.v1.model.PersonLink;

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
            migrations.migrate();
            migrations.validate();
            // 从离线签退升级，逐项核对企微场景、投递、回执和打卡地址迁移，允许后续版本继续追加。
            assertThat(migrations.info().pending()).isEmpty();
            assertThat(new JdbcTemplate(source).queryForList("""
                    SELECT script FROM flyway_schema_history
                     WHERE success=1 AND version IN ('60','61','62','63') ORDER BY installed_rank
                    """,String.class)).containsExactly("V60__wecom_visit_selection.sql","V61__person_link_delivery.sql",
                            "V62__match_effect_inbox.sql","V63__punch_address_history.sql");
            assertThat(migrations.migrate().migrationsExecuted).isZero();
            try(var session=new SingleConnectionDataSource(source.getConnection(),true)){
                var db=new JdbcTemplate(session);
                var tx=new TransactionTemplate(new DataSourceTransactionManager(session));
                var store=new JdbcVisitSceneStore(db,Clock.systemUTC());
                checkEffects(db,tx);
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
                var outbox=new JdbcPersonLinkOutbox(db);
                var key=Base64.getEncoder().encodeToString(new byte[32]);
                var env=new org.springframework.mock.env.MockEnvironment().withProperty(PersonLink.KEY,key);
                var attempts=new java.util.concurrent.atomic.AtomicInteger();
                var delivery=new PersonLinkDelivery(outbox,body->{
                    assertThat(PersonLink.valid(PersonLink.PATH,body,key)).isTrue();
                    return switch(attempts.incrementAndGet()){
                        case 1->throw new IllegalStateException("模拟断链");
                        case 2->PersonLink.receipt(PersonLink.CHECK,body,"RECEIVED",0,key);
                        case 3->PersonLink.receipt(PersonLink.PATH,body,"GAP",0,key);
                        default->PersonLink.receipt(PersonLink.PATH,body,"RECEIVED",0,key);
                    };
                },env,Set.of(tenant));
                assertThat(outbox.claim(UUID.randomUUID())).isEmpty();
                for(int attempt=1;attempt<=4;attempt++){
                    assertThat(db.update("UPDATE sales_visit_wecom_outbox SET next_attempt=UTC_TIMESTAMP(6) WHERE state='PENDING'")).isOne();
                    delivery.deliver();
                    assertThat(attempts.get()).isEqualTo(attempt);
                }
                delivery.deliver();
                assertThat(attempts.get()).isEqualTo(4);
                assertThat(db.queryForList("SELECT * FROM sales_visit_wecom_outbox WHERE state='RECEIVED' AND attempts=4 AND receipt_hash IS NOT NULL")).hasSize(1);
                assertThat(store.ended()).isEmpty();
                db.update("UPDATE sales_visit SET status='CANCELLED'");
                assertThatThrownBy(()->store.select(staff,call,grant,row,v.cutoff())).hasMessageContaining("核实");
                store.acknowledged(store.ended().getFirst());
                assertThat(store.ended()).isEmpty();
            }catch(java.sql.SQLException ex){throw new IllegalStateException(ex);}
        }
    }

    private void checkEffects(JdbcTemplate db,TransactionTemplate tx){
        var store=new com.rigour.sales.infrastructure.persistence.JdbcMatchEffectInbox(db);
        var t=UUID.randomUUID().toString();
        var stream="a".repeat(64);
        java.util.function.LongFunction<com.rigour.merchant.api.v1.model.MatchCorrection.Effect> make=version->
                new com.rigour.merchant.api.v1.model.MatchCorrection.Effect(t,stream,UUID.randomUUID(),version,
                    "SALES","FRIENDS","1","2","3","3",1000,2000,"b".repeat(64),0,0,0);
        var first=make.apply(1);var next=make.apply(2);
        assertThatThrownBy(()->tx.executeWithoutResult(s->store.apply(next))).isInstanceOf(IllegalStateException.class);
        tx.executeWithoutResult(s->{store.apply(first);store.apply(first);});
        assertThatThrownBy(()->tx.executeWithoutResult(s->store.apply(make.apply(1)))).isInstanceOf(IllegalStateException.class);
        tx.executeWithoutResult(s->store.apply(next));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM sales_match_effect_inbox WHERE tenant_id=?",Integer.class,t)).isEqualTo(2);
    }
}
