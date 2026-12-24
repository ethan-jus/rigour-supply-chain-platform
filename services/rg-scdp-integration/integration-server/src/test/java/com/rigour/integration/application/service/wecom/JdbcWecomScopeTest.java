package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.infrastructure.persistence.repository.JdbcWecomScopeStore;
import com.rigour.integration.infrastructure.persistence.migration.IntegrationV34MigrationResources;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.*;
import com.rigour.shared.core.exception.StateConflictException;
class JdbcWecomScopeTest {
    static UUID id(){return UUID.randomUUID();}
    static Member member(String emp,String user,long rev){
        return new Member(emp,"E"+emp,"甲","10","销售",1,user,rev,true,true,true,rev==0?"CANDIDATE":"ALIGNED");
    }
    static Evidence sample(Member... rows){ return new Evidence(1,ScopeConfig.hash(List.of(rows)),List.of(rows)); }
    static Domain domain(UUID tenant,String corp,String agent){return new Domain(tenant,"xa","西安",corp,agent,"10","20",null,false,null);}
    @Test void isolatedMigrationAndBinding() throws Exception {

        String url=System.getenv("WECOM_TEST_SCOPE");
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

            cfg.target("38").load().migrate();
            var upgrade=Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration");
            IntegrationV34MigrationResources.configure(upgrade);
            var flyway=upgrade.load();
            flyway.migrate();flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            var store=new JdbcWecomScopeStore(db);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            var tenant=id();
            var actor=id();
            var d=domain(tenant,"Corp","1");
            var c=new Check(id(),"xa",null,null);
            var first=tx.execute(t->store.begin(d,actor,c)).result().runId();
            assertThat(tx.execute(t->store.begin(d,actor,c)).acquired()).isFalse();
            assertThatThrownBy(()->tx.execute(t->store.begin(d,id(),c))).isInstanceOf(StateConflictException.class);
            var candidate=sample(member("1","007A",0),member("2","007a",0));
            tx.executeWithoutResult(t->store.complete(d,first,candidate,c));
            assertThat(store.report(d,"ALL",1,10,false).items()).extracting(Member::userid).containsOnlyNulls();
            assertThat(store.report(domain(id(),"Corp","1"),"ALL",1,10,true).items()).isEmpty();
            var second=check(tx,store,d,actor,candidate,null);
            var stale=new Confirm(id(),"xa",first,"1",1,0,"007A","核对");
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.bind(d,actor,stale))).isInstanceOf(StateConflictException.class);
            var gate=new CyclicBarrier(2);
            var attempts=new ArrayList<Future<Confirm>>();
            try (var threads=Executors.newFixedThreadPool(2)){
                for (int i=0;i<2;i++) attempts.add(threads.submit(()->{
                    var cmd=new Confirm(id(),"xa",second,"1",1,0,"007A","核对");
                    gate.await(5,TimeUnit.SECONDS);
                    try { tx.executeWithoutResult(t->store.bind(d,actor,cmd));return cmd; }
                    catch(StateConflictException expected){return null;}
                }));
                List<Confirm> ok=new ArrayList<>();
                for (var future:attempts) {var result=future.get(10,TimeUnit.SECONDS);if(result!=null)ok.add(result);}
                assertThat(ok).hasSize(1);
                assertThat(store.replay(d,actor,ok.getFirst())).isTrue();
                assertThatThrownBy(()->store.replay(d,id(),ok.getFirst())).isInstanceOf(StateConflictException.class);
            }
            assertThat(store.report(d,"ALL",1,20,true).paused()).isTrue();
            var third=check(tx,store,d,actor,sample(member("1","007A",1),member("2","007a",0)),null);
            var cmd=new Confirm(id(),"xa",third,"2",1,0,"007a","核实");
            tx.executeWithoutResult(t->store.bind(d,actor,cmd));
            assertThat(store.bindings(d)).hasSize(2);
            assertThat(store.bindings(domain(tenant,"corp","1"))).isEmpty();
            assertThat(store.bindings(domain(tenant,"Corp","2"))).hasSize(2);
            var both=sample(member("1","007A",1),member("2","007a",1));
            var fourth=check(tx,store,d,actor,both,null);
            var report=store.report(d,"ALIGNED",1,1,true);
            assertThat(report.aligned()).isEqualTo(2);
            assertThat(report.items()).hasSize(1);
            var q=new Request(d.tenant(),"Corp","1","xa",d.identityScope(),"1","007A",report.generation(),1);
            assertThat(store.resolve(d,q).allowed()).isTrue();
            store.verifyStaff(d,fourth,"1",1,1);
            assertThatThrownBy(()->store.verifyStaff(d,fourth,"1",1,2)).hasMessage("HR_DRIFT");
            assertThatThrownBy(()->store.verifyStaff(d,fourth,"1",2,1)).hasMessage("HR_DRIFT");
            assertThat(store.resolve(domain(tenant,"Corp","2"),q).allowed()).isFalse();
            assertThat(store.resolve(d,new Request(d.tenant(),"Corp","1","xa",d.identityScope(),"1","007a",report.generation(),1)).allowed()).isFalse();
            var invalid=new Confirm(id(),"xa",fourth,"1",1,1,"007a","冲突");
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.bind(d,actor,invalid)))
                    .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
            assertThat(store.bindings(d).get("1").userid()).isEqualTo("007A");
            assertThatThrownBy(()->db.update("UPDATE wecom_employee_binding SET userid='bad ' WHERE employee_id='1'"))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            var plan=db.queryForMap("""
                    EXPLAIN SELECT employee_id FROM wecom_employee_binding
                    WHERE tenant_id=? AND corp_key=CAST(? AS BINARY) AND user_key=CAST(? AS BINARY) AND live=1
                    """,d.tenant(),"Corp","007A");
            assertThat(plan.get("key")).isEqualTo("uk_binding_user");
            var shrink=sample(member("2","007a",1));
            var pause=check(tx,store,d,actor,shrink,null);
            assertThat(store.report(d,"ALL",1,10,true).state()).isEqualTo("SHRINK");
            assertThat(store.resolve(d,q).allowed()).isFalse();
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.bind(d,actor,invalid))).isInstanceOf(StateConflictException.class);
            assertThat(store.report(d,"ALL",1,10,true).removed()).isOne();
            var approved=check(tx,store,d,actor,shrink,pause);
            assertThat(store.report(d,"ALL",1,10,true).paused()).isFalse();
            assertThat(store.resolve(d,q).allowed()).isFalse();
            var failure=new Check(id(),"xa",null,null);
            var task=tx.execute(t->store.begin(d,actor,failure)).result().runId();
            tx.executeWithoutResult(t->store.fail(d,task,"TIMEOUT"));
            var saved=store.report(d,"ALL",1,10,true);
            assertThat(saved.runId()).isEqualTo(approved);
            assertThat(saved.paused()).isTrue();
            assertThat(saved.items()).extracting(Member::userid).containsOnlyNulls();
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.complete(d,task,both,failure)))
                    .isInstanceOf(StateConflictException.class);
            assertThat(saved.state()).isEqualTo("FAILED");
        }
    }
    private UUID check(TransactionTemplate tx,ScopeStore store,Domain d,UUID actor,Evidence evidence,UUID shrink){
        var c=new Check(id(),d.scopeId(),shrink,shrink==null?null:"范围已复核");
        var id=tx.execute(t->store.begin(d,actor,c)).result().runId();
        tx.executeWithoutResult(t->store.complete(d,id,evidence,c));
        return id;
    }
}
