package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import com.rigour.integration.api.v1.model.WecomScope.Request;
import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import java.time.Instant;
import com.rigour.integration.api.v1.model.WecomDelta.*;
import tools.jackson.databind.ObjectMapper;

import java.util.*;


import com.rigour.shared.core.exception.StateConflictException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
class WecomFenceTest {
    @Test void upgradeAndReplay() throws Exception {
        String url=System.getenv("WECOM_TEST_FENCE");
        if (url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/wecom_scope_test_[a-f0-9]+"))
            throw new IllegalArgumentException("Only empty local test schemas");
        try (var mysql=new MySQLContainer("mysql:8.4")) {
            if (url==null) mysql.start();
            var ds=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,"root","");
            var db=new JdbcTemplate(ds);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();

            var cfg=Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration");


            cfg.target("55").load().migrate();
            var upgrade=Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration");

            var flyway=upgrade.load();
            flyway.migrate();flyway.validate();
            // 从 V55 升级到当前版本，既要覆盖企微围栏，也不能漏掉目录、离职继承与群发授权。
            assertThat(flyway.info().pending()).isEmpty();
            assertThat(db.queryForList("""
                    SELECT version FROM flyway_schema_history
                     WHERE success=1 AND script LIKE 'V%__wecom%' ORDER BY installed_rank
                    """, String.class)).containsSubsequence("56", "57", "58", "59", "64", "65", "66");
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            String tenant=UUID.randomUUID().toString();
            String key=fenceKey("Corp","1","xa","scope");
            var store=new JdbcWecomFence(db);
            tx.executeWithoutResult(t->store.receive(new Notice(tenant,key,5,false)));
            assertThat(store.locked(tenant)).isTrue();
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.legacy(tenant,()->fail("legacy write"))))
                    .isInstanceOf(StateConflictException.class);
            assertThat(store.locked(UUID.randomUUID().toString())).isFalse();
            var q=new Request(tenant,"Corp","1","xa","scope","1","007A",5,1);
            var m=new Message(q,key,UUID.randomUUID(),1,Instant.now(),"SNAPSHOT",1,"a".repeat(64),false);
            var expires=Instant.now().plusSeconds(30);
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            for(int i=0;i<2;i++)tx.executeWithoutResult(t->store.apply(m,expires,"one",calls::incrementAndGet));
            assertThat(calls.get()).isOne();
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.apply(m,expires,"two",calls::incrementAndGet)))
                    .isInstanceOf(StateConflictException.class);
            tx.executeWithoutResult(t->store.receive(new Notice(tenant,key,6,true)));
            tx.executeWithoutResult(t->store.receive(new Notice(tenant,key,5,false)));
            tx.executeWithoutResult(t->store.receive(new Notice(tenant,key,6,false)));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_grant",Long.class)).isZero();
            assertThat(db.queryForObject("SELECT paused FROM crm_wecom_fence",Boolean.class)).isTrue();
            assertThatThrownBy(()->tx.executeWithoutResult(t->store.apply(m,expires,"one",calls::incrementAndGet)))
                    .isInstanceOf(StateConflictException.class);
            tx.executeWithoutResult(t->store.receive(new Notice(tenant,key,7,false)));
            tx.executeWithoutResult(t->store.pause(new Notice(tenant,key,5,true)));
            assertThat(db.queryForObject("SELECT paused FROM crm_wecom_fence",Boolean.class)).isFalse();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_delivery",Long.class)).isOne();
            delta(db,tx,tenant,key,store);
            snapshots(db,tx,store,key);
        }
    }

    private static Command command(String tenant,String key,String employee,String ext,long version,long start,String avatar,Notes notes){
        var q=new Request(tenant,"Corp","1","xa","scope",employee,"user"+employee,7,1);
        var m=new Message(q,key,UUID.randomUUID(),version,Instant.now(),"edit_external_contact",1,"a".repeat(64),false);
        var fact=new CustomerFactV2(ext,"昵称"+version,avatar,Instant.ofEpochSecond(start),notes);
        return new Command(m,m.eventId(),UUID.randomUUID(),"销售"+employee,version,version,Instant.now(),fact.presence(),"FOLLOW_USER",fact);
    }
    private void delta(JdbcTemplate db,TransactionTemplate tx,String tenant,String key,JdbcWecomFence fence){
        var json=new ObjectMapper();
        var env=new MockEnvironment().withProperty("WECOM_DETAIL_KEK_A",Base64.getEncoder().encodeToString(new byte[32]))
                .withProperty("WECOM_DETAIL_KEK_B",Base64.getEncoder().encodeToString(new byte[32]));
        var store=new JdbcWecomDeltaStore(db,fence,env,"A",Optional.empty());
        var rotated=new JdbcWecomDeltaStore(db,fence,env,"B",Optional.empty());
        var expires=Instant.now().plusSeconds(29);
        String identity=JdbcWecomDeltaStore.hash(json.writeValueAsString(List.of("scope","00Ab")));
        db.update("INSERT INTO crm_wecom_identity(id,tenant_id,identity_key,display_name,created_at) VALUES(11,?,?,'旧昵称',UTC_TIMESTAMP(6))",
                tenant,identity);
        var notes=new Notes("甲店 000000","说明",List.of("000000"),List.of(new Tag("id","组","名称",1)),201);
        var empty=new Notes(null,null,null,null);
        String url="https://wx.qlogo.cn/test";
        var first=command(tenant,key,"1","00Ab",1,100,url,notes);
        assertThatThrownBy(()->tx.executeWithoutResult(t->{store.apply(first,expires,"one");throw new IllegalStateException("rollback");}))
                .hasMessage("rollback");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_delta_receipt",Long.class)).isZero();
        for(int i=0;i<2;i++){
            var ack=tx.execute(t->store.apply(first,expires,"one"));
            assertThat(ack.refreshId()).isEqualTo(first.refreshId());
        }
        assertThatThrownBy(()->tx.execute(t->store.apply(first,expires,"other"))).isInstanceOf(StateConflictException.class);
        var second=command(tenant,key,"2","00Ab",2,120,null,new Notes("乙店",null,null,null));
        tx.executeWithoutResult(t->store.apply(second,expires,"two"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_identity",Long.class)).isOne();
        assertThat(db.queryForObject("SELECT avatar_url FROM crm_wecom_identity WHERE id=11",String.class)).isEqualTo(url);
        assertThat(db.queryForObject("SELECT avatar_version FROM crm_wecom_identity WHERE id=11",Long.class)).isOne();
        assertThat(db.queryForObject("SELECT external_userid FROM crm_wecom_identity WHERE id=11",String.class)).isEqualTo("00Ab");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE active=1",Integer.class)).isEqualTo(2);
        var degraded=command(tenant,key,"1","00Ab",3,100,null,
                new Notes(null,null,null,List.of(new Tag("id",null,null,null))));
        tx.executeWithoutResult(t->rotated.apply(degraded,expires,"degraded"));
        String aad=json.writeValueAsString(List.of(tenant,key,identity,"1",100));
        String select="SELECT ciphertext FROM crm_wecom_relation_detail WHERE employee_id='1'";
        assertThat(rotated.open("B",aad,db.queryForObject(select,byte[].class))).isEqualTo(notes);
        var third=command(tenant,key,"1","00Ab",4,100,null,new Notes(null,null,null,List.of()));
        tx.executeWithoutResult(t->rotated.apply(third,expires,"three"));
        var data=db.queryForObject(select,byte[].class);
        assertThat(new String(data,java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("甲店","000000");
        assertThat(rotated.open("B",aad,data)).isEqualTo(new Notes("甲店 000000","说明",List.of("000000"),List.of(),201));
        assertThatThrownBy(()->rotated.open("B",aad+"different",data)).hasMessage("KEY_UNAVAILABLE");
        var stale=command(tenant,key,"2","00Ab",2,120,"https://wx.qlogo.cn/late",empty);
        assertThatThrownBy(()->tx.execute(t->store.apply(stale,expires,"late"))).isInstanceOf(StateConflictException.class);
        var again=command(tenant,key,"1","00Ab",5,200,url+"2",empty);
        tx.executeWithoutResult(t->store.apply(again,expires,"four"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE active=0",Long.class)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE acquisition=1",Long.class)).isZero();
        assertThat(db.queryForObject("SELECT avatar_url FROM crm_wecom_identity WHERE id=11",String.class)).isEqualTo(url+"2");
        var other=command(tenant,key,"1","00ab",1,200,null,empty);
        tx.executeWithoutResult(t->store.apply(other,expires,"five"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_identity",Long.class)).isEqualTo(2);
        var plan=db.queryForMap("EXPLAIN SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND identity_scope_bytes=CAST(? AS BINARY) AND external_userid_bytes=CAST(? AS BINARY)",tenant,"scope","00Ab");
        assertThat(plan.get("key")).isEqualTo("uk_wecom_original");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_contact_method",Long.class)).isZero();
        db.update("UPDATE crm_wecom_identity SET external_userid='bad' WHERE id=11");
        var mismatch=command(tenant,key,"1","00Ab",6,200,null,empty);
        assertThatThrownBy(()->tx.execute(t->store.apply(mismatch,expires,"conflict"))).isInstanceOf(StateConflictException.class);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_delta_receipt",Integer.class)).isEqualTo(6);
    }
    private void snapshots(JdbcTemplate db,TransactionTemplate tx,JdbcWecomFence fence,String key){
        var tenant=UUID.randomUUID().toString();
        tx.executeWithoutResult(t->fence.receive(new Notice(tenant,key,7,false)));
        var env=new MockEnvironment().withProperty("WECOM_DETAIL_KEK_A",Base64.getEncoder().encodeToString(new byte[32]));
        var delta=new JdbcWecomDeltaStore(db,fence,env,"A",Optional.empty());
        var store=new JdbcWecomSnapshotStore(db,fence,delta,env,"A",Optional.empty());
        var q=new Request(tenant,"Corp","1","xa","scope","3","007C",7,1);
        var deadline=System.currentTimeMillis()+30000;
        java.util.function.Function<Call,Reply> call=c->tx.execute(t->store.execute(c,Instant.now().plusSeconds(20)));
        var empty=new Run(q,UUID.randomUUID(),1,0,"丙");
        var zero=new Seal(0,hash(empty),0,hash(List.of()));
        call.apply(new Call(empty,Step.BEGIN,null,null,0,deadline));
        call.apply(new Call(empty,Step.SEAL,null,zero,0,deadline));
        call.apply(new Call(empty,Step.COMPLETE,null,zero,0,deadline));
        var fact=new CustomerFactV2("ID","昵称","https://wx.qlogo.cn/abc",Instant.ofEpochSecond(1),
                new Notes("敏感备注",null,List.of(),List.of()));
        for(int epoch=2;epoch<=3;epoch++){
            var r=new Run(q,UUID.randomUUID(),epoch,0,"丙");
            var begin=call.apply(new Call(r,Step.BEGIN,null,null,0,deadline));
            assertThat(begin.prior()).hasSize(epoch-2);
            var p=new Page(1,hash(r),new Item("ID",epoch,0,Instant.now(),fact,null));
            var seal=new Seal(1,hash(p),0,hash(List.of(p.item().identity(r))));
            assertThatThrownBy(()->call.apply(new Call(r,Step.SEAL,null,seal,0,deadline))).isInstanceOf(StateConflictException.class);
            var next=new Call(r,Step.PAGE,p,null,1,deadline);
            assertThat(call.apply(next)).isEqualTo(call.apply(next));
            assertThatThrownBy(()->call.apply(new Call(r,Step.PAGE,new Page(1,"wrong",p.item()),null,1,deadline)))
                    .isInstanceOf(StateConflictException.class);
            call.apply(new Call(r,Step.SEAL,null,seal,0,deadline));
            assertThatThrownBy(()->call.apply(new Call(r,Step.COMPLETE,null,seal,0,deadline))).isInstanceOf(StateConflictException.class);
            var apply=new Call(r,Step.APPLY,null,seal,1,deadline);
            assertThatThrownBy(()->tx.executeWithoutResult(t->{store.execute(apply,Instant.now().plusSeconds(5));
                throw new IllegalStateException("rollback");})).hasMessage("rollback");
            var result=call.apply(apply);
            assertThat(result.proof().result()).isEqualTo(epoch==2?"UPDATED":"UNCHANGED");
            assertThat(call.apply(new Call(r,Step.STATUS,null,seal,1,deadline)).proof()).isEqualTo(result.proof());
            assertThat(call.apply(apply)).isEqualTo(result);
            call.apply(new Call(r,Step.COMPLETE,null,seal,0,deadline));
            call.apply(new Call(r,Step.COMPLETE,null,seal,0,deadline));
        }
        assertThat(db.queryForObject("SELECT sequence_no FROM crm_wecom_sync WHERE tenant_id=?",Long.class,tenant)).isEqualTo(3);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE tenant_id=? AND acquisition=1",Long.class,tenant)).isZero();
        var r=new Run(q,UUID.randomUUID(),4,1,"丙");
        call.apply(new Call(r,Step.BEGIN,null,null,0,deadline));
        assertThatThrownBy(()->call.apply(new Call(r,Step.SEAL,null,new Seal(0,hash(r),1,zero.listDigest()),0,deadline)))
                .isInstanceOf(StateConflictException.class);
        var other=new CustomerFactV2("id","另一个",null,Instant.ofEpochSecond(3),fact.notes());
        var add=new Page(1,hash(r),new Item("id",1,0,Instant.now(),other,null));
        var remove=new Page(2,hash(add),new Item("ID",4,1,Instant.now(),null,new Removal(1,4,1,"a".repeat(64))));
        var seal=new Seal(2,hash(remove),1,hash(List.of(add.item().identity(r))));
        call.apply(new Call(r,Step.PAGE,add,null,1,deadline));
        call.apply(new Call(r,Step.PAGE,remove,null,2,deadline));
        call.apply(new Call(r,Step.SEAL,null,seal,0,deadline));
        call.apply(new Call(r,Step.APPLY,null,seal,1,deadline));
        assertThat(call.apply(new Call(r,Step.APPLY,null,seal,2,deadline)).proof().result()).isEqualTo("DELETED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE tenant_id=? AND active=1",Long.class,tenant)).isOne();
        tx.executeWithoutResult(t->fence.receive(new Notice(tenant,key,8,true)));
        assertThatThrownBy(()->call.apply(new Call(r,Step.COMPLETE,null,seal,0,deadline))).isInstanceOf(StateConflictException.class);
        assertThat(db.queryForObject("SELECT sequence_no FROM crm_wecom_sync WHERE tenant_id=?",Long.class,tenant)).isEqualTo(3);
    }
}
