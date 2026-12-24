package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.flywaydb.core.Flyway;

import com.rigour.integration.api.v1.model.WecomScope.Request;
import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import java.time.Instant;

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
            assertThat(flyway.info().current().getVersion().toString()).isEqualTo("56");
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
        }
    }
}
