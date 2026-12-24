package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.integration.application.service.wecom.SceneStore.*;
import com.rigour.integration.infrastructure.persistence.repository.JdbcSceneStore;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

final class SceneChecks {
    static void verify(JdbcTemplate db,TransactionTemplate tx,MockEnvironment env,ScopeConfig.Domain d,
                       EventStore events,EventConfig.Route route,EventStore.Binding binding) throws Exception {
        env.setProperty("WECOM_SCENE_CONFIG_KEY",Base64.getEncoder().encodeToString(new byte[32]));
        var store=new JdbcSceneStore(db,env);
        long now=System.currentTimeMillis()-4000;
        var owner=new Owner(d,"007A",new Grant("scope",binding.generation(),binding.revision(),"employee",now+1000000));
        var v=new Visit(d.tenant(),UUID.randomUUID().toString(),"1","2","3","4",UUID.randomUUID(),now+2000000);
        var c=new Call(v,Action.CREATE,UUID.randomUUID(),null,null,null,null,v.cutoff());
        var created=new ArrayList<Slot>();
        try(var pool=Executors.newFixedThreadPool(5)){
            var results=new ArrayList<Future<Slot>>();
            for(int i=0;i<8;i++)results.add(pool.submit(()->tx.execute(t->store.reserve(c,owner,2,now))));
            for(var r:results)created.add(r.get());
        }
        assertThat(created.stream().map(Slot::id).distinct().count()).isOne();
        var fresh=created.stream().filter(s->s.state()!=null).toList();
        assertThat(fresh).hasSize(1);
        var first=fresh.getFirst();
        assertThat(WecomCallback.sceneHash(first.state())).isNotNull();
        assertThat(WecomCallback.sceneHash("x".repeat(25))).isNull();
        assertThat(WecomCallback.sceneHash("!".repeat(24))).isNull();
        var receipt=new Receipt("config1","https://wework.qpic.cn/1","state","user");
        assertThat(store.finish(owner,first.id(),receipt,true,now+1).phase()).isEqualTo("ACTIVE");
        var image=new Call(v,Action.IMAGE,null,first.id(),null,null,null,v.cutoff());
        assertThat(store.reserve(image,owner,2,now+2).receipt()).isEqualTo(receipt);
        tx.executeWithoutResult(t->{
            var e=new WecomCallback.Event("change_external_contact","add_external_contact","007A","abc",now/1000+2,
                    "a".repeat(64),"b".repeat(64),false,WecomCallback.sceneHash(first.state()));
            events.receive(route,List.of(d),e,System.currentTimeMillis()+2000);
            events.receive(route,List.of(d),e,System.currentTimeMillis()+2000);
            assertThat(store.candidates(c,owner).signals()).hasSize(1);
            assertThat(store.candidates(c,owner).signals().getFirst().applied()).isFalse();
            var wrong=new Owner(d,"007a",owner.grant());
            assertThat(store.candidates(c,wrong).signals()).isEmpty();
            t.setRollbackOnly();
        });
        var v2=new Visit(d.tenant(),v.actor(),"1","10","11","12",UUID.randomUUID(),v.cutoff());
        var c2=new Call(v2,Action.CREATE,UUID.randomUUID(),null,null,null,null,v.cutoff());
        assertThat(store.reserve(c2,owner,2,now+30).phase()).isEqualTo("RATE_LIMIT");
        assertThat(store.reserve(c2,owner,1,now+1001).phase()).isEqualTo("QUOTA");
        assertThatThrownBy(()->store.reserve(new Call(v2,Action.CREATE,c.request(),null,null,null,null,v.cutoff()),owner,2,now+1500))
                .hasMessageContaining("请求");
        var late=store.reserve(c2,owner,2,now+2000);
        store.expire(d,now+22000);
        assertThat(store.reserve(c2,owner,2,now+23000).phase()).isEqualTo("UNKNOWN");
        assertThat(store.report(d,2,false).unknown()).isOne();
        store.close(v2);
        var second=new Receipt("config2","https://wework.qpic.cn/2","state","user");
        assertThat(store.finish(owner,late.id(),second,true,now+24000).phase()).isEqualTo("EXPIRED");
        var old=store.claim(d,now+25000);
        assertThat(old.receipt()).isEqualTo(second);
        var current=store.claim(d,now+90000);
        store.complete(old,true,now+90001);
        assertThat(store.report(d,2,false).backlog()).isOne();
        store.complete(current,true,now+90002);
        assertThat(store.reserve(c,owner,2,first.expires()).phase()).isEqualTo("EXPIRED");
        var newest=store.reserve(new Call(v,Action.CREATE,UUID.randomUUID(),null,null,null,null,v.cutoff()),owner,2,first.expires()+1);
        assertThat(newest.id()).isNotEqualTo(first.id());
        assertThat(store.reserve(image,owner,2,first.expires()+2).receipt()).isNull();
        for(int i=0;i<6;i++){
            var job=store.claim(d,now+700000+i*100000);
            assertThat(job.id()).isEqualTo(first.id());
            store.complete(job,false,now+700001+i*100000);
        }
        var dead=store.report(d,2,true).issues().stream().filter(r->"DEAD".equals(r.phase())).findFirst().orElseThrow();
        store.retry(d,dead.id(),dead.revision(),UUID.randomUUID());
        assertThatThrownBy(()->store.retry(d,dead.id(),dead.revision(),UUID.randomUUID())).hasMessageContaining("刷新");
        store.complete(store.claim(d,now+1500000),true,now+1500001);
        store.close(v);
        assertThat(store.finish(owner,newest.id(),new Receipt("config3","url","state","user"),true,first.expires()+2).phase()).isEqualTo("EXPIRED");
        assertThat(store.reserve(c,owner,2,first.expires()+3).phase()).isEqualTo("EXPIRED");
    }
}
