package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import com.rigour.integration.infrastructure.persistence.migration.IntegrationV34MigrationResources;

import java.util.*;
import com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.integration.api.v1.model.WecomDelivery.Message;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import java.time.Instant;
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
            assertThat(flyway.info().current().getVersion().toString()).isEqualTo("44");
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
            env.setProperty("WECOM_READ_ACCOUNT_KEY",Base64.getEncoder().encodeToString(new byte[32]));
            SceneChecks.verify(db,tx,env,d,store,route,b);
            var grants=new JdbcReadGrantJournal(db,env,cipher);
            var firstGrant=tx.execute(t->grants.issue(d));
            assertThat(firstGrant.total()).isOne();
            assertThat(firstGrant.parts().getFirst().rows().getFirst().baseline()).isFalse();
            assertThat(firstGrant.expires()-firstGrant.issued()).isLessThanOrEqualTo(30000);
            assertThat(grants.issue(d)).isNull();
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
            db.update("UPDATE wecom_scope_head SET read_due=NULL WHERE tenant_id=?",d.tenant());
            var changed=tx.execute(t->grants.issue(d)).parts().getFirst().rows().getFirst();
            assertThat(changed.pending()).isTrue();
            assertThat(changed.uncertain()).contains(hash(List.of(d.identityScope(),"abc")));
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
            var journal=new JdbcDeltaStore(db,cipher);
            var job=tx.execute(t->journal.claim(d));
            assertThat(job.origin()).isEqualTo(pending.id());
            assertThat(journal.claim(d)).isNull();
            var subject=new Request(d.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),"1","007A",b.generation(),b.revision());
            var msg=new Message(subject,d.key(),job.id(),job.sequence(),Instant.ofEpochSecond(1),job.change(),1,job.evidence(),true);
            var ticket=new DeltaStore.Ticket(msg,job.origin(),job.lease());
            var fact=new CustomerFactV2("newext","名字",null,Instant.ofEpochSecond(1),new Notes("测试",null,null,null));
            var before=journal.before(d,"newext");
            assertThat(journal.owns(d,ticket)).isTrue();
            var frozen=tx.execute(t->journal.freeze(d,ticket,before,fact,"K"));
            assertThat(frozen).isNotNull();
            assertThat(journal.pending(d,ticket)).isEqualTo(frozen);
            assertThat(tx.execute(t->(Object)journal.freeze(d,ticket,before,fact,"K"))==null).isTrue();
            assertThat(journal.before(d,"newext").version()).isOne();
            journal.acknowledge(d,ticket);
            tx.executeWithoutResult(t->journal.finish(d,job,"APPLIED",0));
            assertThat(journal.owns(d,ticket)).isFalse();
            assertThat(db.queryForObject("SELECT state FROM wecom_event_inbox WHERE event_id=?",String.class,job.origin().toString())).isEqualTo("BLOCKED");
            // Two authorized employees read the same customer before either request completes.
            db.update("""
                    INSERT INTO wecom_scope_member(tenant_id,run_id,member_no,employee_id,employee_name,userid,
                    binding_revision,visible,activated,follow_enabled,reason) VALUES(?,?,42,'2','乙','007B',1,1,1,1,'ALIGNED')
                    """,d.tenant(),run2.toString());
            db.update("""
                    INSERT INTO wecom_employee_binding(tenant_id,binding_id,corp_id,userid,employee_id,revision,effective_from,
                    actor_id,request_id,command_hash,run_id,evidence_type,evidence)
                    VALUES(?,UUID(),'Corp','007B','2',1,UTC_TIMESTAMP(6),?,UUID(),'fixture',?,'TEST','fixture')
                    """,d.tenant(),actor.toString(),run2.toString());
            ingest.accept(event("parallel1","both"));
            ingest.accept(new WecomCallback.Event("change_external_contact","edit_external_contact","007B","both",1,
                    ScopeConfig.hash("parallel2"),ScopeConfig.hash("other"),true));
            var aa=tx.execute(t->store.claim(d,true));
            var bb=tx.execute(t->store.claim(d,true));
            var user2=new Request(d.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),"2","007B",b.generation(),1);
            var slow=ticket(aa,subject,d,cipher);
            var fast=ticket(bb,user2,d,cipher);
            var oldRead=journal.before(d,"both");
            var newRead=journal.before(d,"both");
            var fresh=new CustomerFactV2("both","new","https://wx.qlogo.cn/current",Instant.ofEpochSecond(1),fact.notes());
            var outdated=new CustomerFactV2("both","old","https://wx.qlogo.cn/old",Instant.ofEpochSecond(1),fact.notes());
            var accepted=tx.execute(t->journal.freeze(d,fast,newRead,fresh,"K"));
            var refused=tx.execute(t->journal.freeze(d,slow,oldRead,outdated,"K"));
            assertThat(accepted.observationVersion()).isOne();
            assertThat(refused).isNull();
            assertThat(journal.pending(d,slow)).isNull();
            assertThat(journal.pending(d,fast).fact().avatarUrl()).isEqualTo(fresh.avatarUrl());
            tx.executeWithoutResult(t->store.finish(d,bb,"APPLIED",0,b.generation()));
            tx.executeWithoutResult(t->store.finish(d,aa,"REFRESH_REQUIRED",0,b.generation()));
            var recheck=tx.execute(t->journal.claim(d));
            assertThat(recheck.origin()).isEqualTo(aa.id());
            assertThat(recheck.id()).isNotEqualTo(aa.id());
            tx.executeWithoutResult(t->journal.finish(d,recheck,"TEMPORARY",60));
            assertThat(journal.claim(d)).isNull();
            snapshots(db,tx,d,cipher,ingest,store);
            ingest.accept(event("d","xyz"));
            var late=tx.execute(t->store.claim(d,true));
            assertThat(store.owns(d,late)).isTrue();
            ingest.accept(new WecomCallback.Event("change_contact","delete_user","007A",null,1,"delete","e",false));
            tx.executeWithoutResult(t->store.finish(d,late,"APPLIED",0,b.generation()));
            assertThat(store.report(d,1,20,true,false,false).blocked()).isEqualTo(2);
            assertThat(store.current(d,"007A").paused()).isTrue();
            assertThat(store.report(d,1,20,true,false,false).unresolved()).isEqualTo(2);
        }
    }
    private DeltaStore.Ticket ticket(EventStore.Lease lease,Request q,ScopeConfig.Domain d,EventEnvelope cipher){
        var who=cipher.open(lease.keyVersion(),d.tenant()+lease.id()+lease.digest(),lease.ciphertext());
        assertThat(who.userid()).isEqualTo(q.userid());
        var m=new Message(q,d.key(),lease.id(),lease.sequence(),Instant.ofEpochSecond(1),lease.change(),1,lease.digest(),true);
        return new DeltaStore.Ticket(m,lease.id(),lease.token());
    }
    private WecomCallback.Event event(String source,String external){
        return new WecomCallback.Event("change_external_contact","edit_external_contact","007A",external,1,
                ScopeConfig.hash(source),ScopeConfig.hash(List.of(source,external)),true);
    }
    private void snapshots(JdbcTemplate db,TransactionTemplate tx,ScopeConfig.Domain d,EventEnvelope cipher,
            java.util.function.Consumer<WecomCallback.Event> ingest,JdbcEventStore events){
        var journal=new JdbcSnapshotJournal(db,cipher);
        var delta=new JdbcDeltaStore(db,cipher);
        var staff=journal.staff(d).stream().filter(s->s.request().userid().equals("007B")).findFirst().orElseThrow();
        var expired=tx.execute(t->journal.start(d,staff,"MANUAL"));
        assertThatThrownBy(()->tx.execute(t->journal.start(d,staff,"MANUAL"))).hasMessage("BUSY");
        db.update("UPDATE wecom_snapshot_run SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND");
        ingest.accept(new WecomCallback.Event("change_external_contact","edit_external_contact","007B","pre",2,
                ScopeConfig.hash("pre"),ScopeConfig.hash("payload"),false));
        var old=tx.execute(t->events.claim(d,true));
        tx.executeWithoutResult(t->events.finish(d,old,"REFRESH_REQUIRED",0,staff.request().generation()));
        var job=tx.execute(t->delta.claim(d));
        assertThat(job.origin()).isEqualTo(old.id());
        var r=tx.execute(t->journal.start(d,staff,"MANUAL"));
        assertThat(r.epoch()).isEqualTo(expired.epoch()+1);
        assertThatThrownBy(()->tx.executeWithoutResult(t->journal.renew(expired))).hasMessage("LEASE_LOST");
        assertThat(tx.execute(t->journal.gaps(r)).getFirst().external()).isEqualTo("pre");
        var list=new SnapshotJournal.Listing("","",List.of("pre"));
        tx.executeWithoutResult(t->journal.list(r,1,1,list,"K"));
        assertThatThrownBy(()->tx.executeWithoutResult(t->journal.list(r,1,2,list,"K"))).hasMessage("BAD_CURSOR");
        var stamp=delta.before(d,"pre");
        var fact=new CustomerFactV2("pre","甲",null,Instant.ofEpochSecond(1),new Notes("私密",null,null,null));
        var page=new Page(1,hash(r),new Item("pre",stamp.version()+1,stamp.arrivals(),Instant.now(),fact,null));
        tx.executeWithoutResult(t->journal.freeze(r,page,stamp,"K"));
        String digest=hash(List.of(page.item().identity(r)));
        assertThatThrownBy(()->tx.execute(t->journal.seal(r,digest))).hasMessage("BAD_CURSOR");
        ingest.accept(new WecomCallback.Event("change_external_contact","edit_external_contact","007B","during",3,
                ScopeConfig.hash("during"),ScopeConfig.hash("p2"),false));
        tx.executeWithoutResult(t->journal.list(r,2,1,list,"K"));
        var seal=tx.execute(t->journal.seal(r,digest));
        assertThat(seal.h1()).isEqualTo(r.h0()+1);
        var bad=new Proof(hash(expired),page.item().identity(r),1,1,"UPDATED",hash(page));
        assertThatThrownBy(()->tx.executeWithoutResult(t->journal.record(r,1,bad))).hasMessage("RECEIPT_MISMATCH");
        var proof=new Proof(hash(r),page.item().identity(r),1,1,"UPDATED",hash(page));
        tx.executeWithoutResult(t->journal.record(r,1,proof));
        assertThat((boolean)tx.execute(t->journal.replay(r,seal))).isFalse();
        var during=tx.execute(t->events.claim(d,true));
        assertThat(during.sequence()).isEqualTo(seal.h1());
        tx.executeWithoutResult(t->events.finish(d,during,"APPLIED",0,staff.request().generation()));
        assertThat((boolean)tx.execute(t->journal.replay(r,seal))).isTrue();
        tx.executeWithoutResult(t->journal.complete(r));
        tx.executeWithoutResult(t->delta.finish(d,job,"APPLIED",0));
        assertThat(db.queryForObject("SELECT state FROM wecom_refresh_request WHERE job_id=?",String.class,job.id().toString()))
                .isEqualTo("RESOLVED_BY_SNAPSHOT");
        assertThat(db.queryForObject("SELECT kind FROM wecom_snapshot_replay WHERE event_id=?",String.class,during.id().toString()))
                .isEqualTo("APPLIED");
        assertThat(db.queryForObject("SELECT s.watermark FROM wecom_event_stream s JOIN wecom_snapshot_run r USING(tenant_id,identity_key,employee_key) WHERE run_id=?",
                Long.class,r.id().toString())).isEqualTo(seal.h1());
    }
}
