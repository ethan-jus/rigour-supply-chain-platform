package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import com.rigour.integration.infrastructure.persistence.migration.IntegrationV34MigrationResources;

import java.util.*;
import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import com.rigour.integration.infrastructure.persistence.repository.*;
import com.rigour.shared.core.exception.StateConflictException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
class WecomInboxTest {
    @Test void upgradeAndReplay() throws Exception {
        String url=System.getenv("WECOM_TEST_INBOX");
        if (url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/wecom_scope_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only empty local test schemas");
        try (var mysql=new MySQLContainer("mysql:8.4")) {
            if (url==null) mysql.start();
            var ds=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var db=new JdbcTemplate(ds);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();

            var cfg=Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration");
            IntegrationV34MigrationResources.configure(cfg);

            cfg.target("39").load().migrate();
            var upgrade=Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration");
            IntegrationV34MigrationResources.configure(upgrade);
            var flyway=upgrade.load();
            flyway.migrate();flyway.validate();
            assertThat(flyway.info().current().getVersion().toString()).isEqualTo("40");
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            var tenant=UUID.randomUUID();var actor=UUID.randomUUID();
            var d=new ScopeConfig.Domain(tenant,"xa","西安","Corp","1","10","20",null,false,null);
            var route=new EventConfig.Route("a".repeat(32),tenant,"Corp","1","A",null,null,"K");
            var env=new MockEnvironment().withProperty("WECOM_EVENT_KEK_K",Base64.getEncoder().encodeToString(new byte[32]));
            var cipher=new EventEnvelope(env);
            var store=new JdbcEventStore(db,cipher);
            var staff=new JdbcWecomScopeStore(db);
            var check=new Check(UUID.randomUUID(),"xa",null,null);
            var run=tx.execute(t->staff.begin(d,actor,check)).result().runId();
            var row=new Member("1","E1","甲","10","西安",1,"007A",0,true,true,true,"CANDIDATE");
            tx.executeWithoutResult(t->staff.complete(d,run,new Evidence(1,"h",List.of(row)),check));
            tx.executeWithoutResult(t->staff.bind(d,actor,new Confirm(UUID.randomUUID(),"xa",run,"1",1,0,"007A","核实")));
            var again=new Check(UUID.randomUUID(),"xa",null,null);
            var run2=tx.execute(t->staff.begin(d,actor,again)).result().runId();
            var active=new Member("1","E1","甲","10","西安",1,"007A",1,true,true,true,"ALIGNED");
            tx.executeWithoutResult(t->staff.complete(d,run2,new Evidence(1,"h",List.of(active)),again));
            assertThat(store.current(d,"007a")).isNull();
            var b=store.current(d,"007A");
            assertThat(b.paused()).isFalse();
            assertThat(store.confirmed(d,b.generation())).isFalse();
            for(int i=0;i<3;i++){
                var notice=tx.execute(t->store.notice(d));
                assertThat(notice).isNotNull();
                if(i==0){
                    store.notified(notice,false);
                    assertThat(store.notice(d)).isNull();
                    db.update("UPDATE wecom_scope_notice SET next_attempt_at=UTC_TIMESTAMP(6)");
                    assertThat(store.notice(d)).isEqualTo(notice);
                }
                store.notified(notice,true);
            }
            assertThat(store.confirmed(d,b.generation())).isTrue();
            java.util.function.Consumer<WecomCallback.Event> ingest=e->tx.executeWithoutResult(t->
                    store.receive(route,List.of(d),e,System.currentTimeMillis()+2500));
            var first=event("a","abc");
            assertThatThrownBy(()->tx.executeWithoutResult(t->{store.receive(route,List.of(d),first,System.currentTimeMillis()+2000);
                throw new IllegalStateException("rollback");})).hasMessage("rollback");
            assertThat(store.report(d,1,20,true,false,false).total()).isZero();
            try(var pool=java.util.concurrent.Executors.newFixedThreadPool(4)){
                var jobs=new ArrayList<java.util.concurrent.Future<?>>();
                for(int i=0;i<4;i++)jobs.add(pool.submit(()->ingest.accept(first)));
                for(var job:jobs)job.get();
            }
            ingest.accept(event("b","abc"));
            ingest.accept(event("c","ABC"));
            var report=store.report(d,1,20,false,false,false);
            assertThat(report.total()).isEqualTo(3);
            assertThat(report.duplicates()).isEqualTo(3);
            assertThat(report.unresolved()).isEqualTo(-1);
            assertThat(report.toString()).doesNotContain("007A","externalId=abc");
            assertThat(store.claim(d,false)).isNull();
            var a=tx.execute(t->store.claim(d,true));
            assertThat(a.sequence()).isOne();
            var content=cipher.open(a.keyVersion(),d.tenant()+a.id()+a.digest(),a.ciphertext());
            assertThat(content.externalId()).isEqualTo("abc");
            assertThatThrownBy(()->cipher.open("K","different",a.ciphertext())).hasMessage("KEY_UNAVAILABLE");
            var c=tx.execute(t->store.claim(d,true));
            assertThat(c.sequence()).isEqualTo(3);
            assertThat(store.claim(d,true)).isNull();
            tx.executeWithoutResult(t->store.finish(d,c,"APPLIED",0,3));
            db.update("UPDATE wecom_event_inbox SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE stream_seq=1");
            assertThat(store.owns(d,a)).isFalse();
            var recovered=tx.execute(t->store.claim(d,true));
            assertThat(recovered.id()).isEqualTo(a.id());
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.finish(d,a,"APPLIED",0,3))).isInstanceOf(StateConflictException.class);
            tx.executeWithoutResult(t->store.finish(d,recovered,"TEMPORARY",60,3));
            var issue=store.report(d,1,20,true,true,false).items().stream().filter(i->i.eventId().equals(a.id())).findFirst().orElseThrow();
            var cmd=new EventStore.Action("xa",UUID.randomUUID(),issue.revision(),"已核实",null,false);
            tx.executeWithoutResult(t->store.command(d,actor,a.id(),cmd,false));
            tx.executeWithoutResult(t->store.command(d,actor,a.id(),cmd,false));
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.command(d,UUID.randomUUID(),a.id(),cmd,false)))
                    .isInstanceOf(StateConflictException.class);
            var retried=tx.execute(t->store.claim(d,true));
            tx.executeWithoutResult(t->store.finish(d,retried,"APPLIED",0,3));
            assertThat(db.queryForObject("SELECT watermark FROM wecom_event_stream",Long.class)).isOne();
            var second=tx.execute(t->store.claim(d,true));
            tx.executeWithoutResult(t->store.finish(d,second,"UNSUPPORTED",0,3));
            var item=store.report(d,1,20,true,false,true).items().stream().filter(i->i.sequence()==2).findFirst().orElseThrow();
            var dismiss=new EventStore.Action("xa",UUID.randomUUID(),item.revision(),"核实无影响","OPS-1",true);
            tx.executeWithoutResult(t->store.command(d,actor,item.eventId(),dismiss,true));
            tx.executeWithoutResult(t->store.command(d,actor,item.eventId(),dismiss,true));
            assertThat(db.queryForObject("SELECT watermark FROM wecom_event_stream",Long.class)).isEqualTo(3);
            ingest.accept(event("a","changed"));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM wecom_event_conflict",Long.class)).isOne();
            var plan=db.queryForMap("EXPLAIN SELECT event_id FROM wecom_event_inbox WHERE tenant_id=? AND identity_key=? AND source_key=?",
                    d.tenant(),ScopeConfig.hash(List.of("Corp","1",d.identityScope())),first.source());
            assertThat(plan.get("key")).isEqualTo("uk_event_source");
            db.update("UPDATE wecom_scope_member SET reason='CANDIDATE' WHERE run_id=?",run2.toString());
            ingest.accept(event("unbound","newext"));
            db.update("UPDATE wecom_scope_member SET reason='ALIGNED' WHERE run_id=?",run2.toString());
            var pending=tx.execute(t->store.review(d));
            assertThat(pending).isNotNull();
            for(int i=0;i<2;i++)tx.executeWithoutResult(t->store.associate(List.of(d),d,pending,b));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM wecom_refresh_request",Long.class)).isOne();
            assertThat(store.claim(d,true)).isNull();
            ingest.accept(event("d","xyz"));
            var late=tx.execute(t->store.claim(d,true));
            assertThat(store.owns(d,late)).isTrue();
            ingest.accept(new WecomCallback.Event("change_contact","delete_user","007A",null,1,"delete","e",false));
            tx.executeWithoutResult(t->store.finish(d,late,"APPLIED",0,b.generation()));
            assertThat(store.report(d,1,20,true,false,false).blocked()).isOne();
            assertThat(store.current(d,"007A").paused()).isTrue();
            assertThat(store.report(d,1,20,true,false,false).unresolved()).isEqualTo(2);
        }
    }
    private WecomCallback.Event event(String source,String external){
        return new WecomCallback.Event("change_external_contact","edit_external_contact","007A",external,1,
                ScopeConfig.hash(source),ScopeConfig.hash(List.of(source,external)),true);
    }
}
