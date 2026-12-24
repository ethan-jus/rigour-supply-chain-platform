package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcStorePoolStoreTest.jdbc;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.PersonLinkStore.Rights;
import com.rigour.merchant.api.v1.model.StoreContactModels.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.integration.api.v1.model.WecomRead.Batch;
import com.rigour.integration.api.v1.model.WecomDelivery.Notice;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;

class JdbcPersonLinkTest {
    private final JdbcWecomStoreTest fixture=new JdbcWecomStoreTest();
    private JdbcStorePoolStoreTest f;
    private JdbcPersonLinkStore dao;
    private JdbcWecomReadStore reader;
    private Rights rights;
    private String id;
    private Batch grant;
    private final Set<String> flags=new HashSet<>();
    @BeforeAll static void start(){JdbcWecomStoreTest.setup();}
    @AfterAll static void stop(){JdbcWecomStoreTest.stop();}
    private Rights rights(String store,String employee){
        var scope=f.national("crm:store:visit-write",employee);
        return new Rights(store,"MINE",scope,List.of(scope,f.national(CONFIRM,employee)));
    }
    @BeforeEach void setup(){
        fixture.init();f=fixture.f;
        fixture.sync("2",1,fixture.customer("first","BASELINE"));
        fixture.sync("3",1,fixture.customer("first","BASELINE"));
        id=fixture.rows("2").items().getFirst().id();
        grant=fixture.grant(1,false);
        var fence=new JdbcWecomFence(jdbc);
        fence.receive(new Notice(f.tenant,grant.scope(),1,false));
        jdbc.update("UPDATE crm_wecom_relation SET auth_scope=?,binding_revision=1 WHERE tenant_id=?",grant.scope(),f.tenant);
        jdbc.update("UPDATE crm_wecom_identity SET identity_scope='corp:app',external_userid='first' WHERE tenant_id=?",f.tenant);
        var domains=Set.of(grant.domain());
        reader=new JdbcWecomReadStore(jdbc,null,new MockEnvironment(),true,domains,domains,Set.of(),Set.of());
        reader.renew(grant);
        for(String action:List.of("receive","read","confirm"))flags.add(f.tenant+"/330100/FRIENDS/"+action);
        dao=new JdbcPersonLinkStore(jdbc,reader,JdbcWecomStoreTest.contacts,flags);
        rights=rights(fixture.store,"2");
    }
    private Option friend(Rights a){return f.inTx(()->dao.options(a,"FRIENDS",null,null)).items().getFirst();}
    private Command command(Rights a,Option o){
        return new Command(UUID.randomUUID().toString(),a.store(),a.view(),id,o.selection(),o.version(),null,null,null,"店长","店长","当面核实");
    }
    private Confirmed confirm(Rights a,Command c){
        var check=f.inTx(()->dao.prepare(a,c));
        return f.inTx(()->dao.confirm(a,c,check,check.deadline()));
    }
    private int count(String table){
        return jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE tenant_id=?",Integer.class,f.tenant);
    }
    @Test void twoConcurrentConfirmationsCreateOnePerson() throws Exception {
        var choice=friend(rights);
        var first=command(rights,choice);
        var second=command(rights,choice);
        var gate=new java.util.concurrent.CyclicBarrier(2);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var jobs=List.of(first,second).stream().map(c->pool.submit(()->{
                var check=f.inTx(()->dao.prepare(rights,c));
                gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try{
                    f.inTx(()->dao.confirm(rights,c,check,check.deadline()));
                    return true;
                }catch(StateConflictException conflict){return false;}
            })).toList();
            assertThat(List.of(jobs.getFirst().get(),jobs.getLast().get())).containsExactlyInAnyOrder(true,false);
        }
        assertThat(count("crm_contact_person")).isOne();
        assertThat(count("crm_match_person_decision")).isOne();
    }
    @Test void samePersonAcrossSalesStoresRehireAndRetryWithoutPhone(){
        var c=command(rights,friend(rights));
        var first=confirm(rights,c);
        assertThat(confirm(rights,c)).isEqualTo(first);
        assertThat(count("crm_match_person_decision")).isOne();
        var other=f.create("330105","北门测试分店");
        f.claim(other,f.national("crm:pool:claim","3"));
        var second=rights(other,"3");
        var candidate=friend(second);
        assertThat(candidate.linked()).isTrue();
        assertThat(candidate.currentContact()).isNull();
        assertThat(confirm(second,command(second,candidate))).isEqualTo(first);
        assertThat(count("crm_contact_person")).isOne();
        assertThat(count("crm_contact_method")).isZero();
        assertThat(count("crm_match_identity_history")).isOne();
        assertThat(count("crm_store_contact")).isEqualTo(2);
        var contacts=JdbcWecomStoreTest.contacts;
        var p=contacts.list(rights.writer(),rights.store()).getFirst();
        f.inTx(()->contacts.update(rights.writer(),rights.store(),p.id(),new Update(UUID.randomUUID().toString(),p.revision(),
                p.personRevision(),p.name(),p.role(),false,"LEFT","调离本店"),Instant.now()));
        assertThatThrownBy(()->confirm(rights,c)).isInstanceOf(StateConflictException.class);
        assertThat(contacts.list(second.writer(),other).getFirst().status()).isEqualTo("ACTIVE");
        assertThat(confirm(rights,command(rights,friend(rights)))).isEqualTo(first);
        assertThat(count("crm_match_assignment")).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_match_assignment WHERE tenant_id=? AND ended_at IS NULL",
                Integer.class,f.tenant)).isEqualTo(2);
    }
    @Test void manualPersonReusedWithoutChangingMethodsAndVersionsAreMandatory(){
        var contacts=JdbcWecomStoreTest.contacts;
        var p=f.inTx(()->contacts.create(rights.writer(),rights.store(),new Create(UUID.randomUUID().toString(),"甲","经理",false,
                null,null,null,"test@example.com"),Instant.now()));
        var o=friend(rights);
        var c=new Command(UUID.randomUUID().toString(),rights.store(),"MINE",id,null,o.version(),p.id(),p.personRevision(),
                p.revision(),"其他姓名","前台","本人确认");
        assertThat(confirm(rights,c).contactId()).isEqualTo(p.id());
        var saved=contacts.list(rights.writer(),rights.store()).getFirst();
        assertThat(saved.role()).isEqualTo("经理");
        assertThat(saved.name()).isEqualTo("甲");
        assertThat(saved.methods()).extracting(Method::value).containsExactly("test@example.com");
        assertThatThrownBy(()->confirm(rights,command(rights,o))).isInstanceOf(StateConflictException.class);
        assertThat(count("crm_contact_person")).isOne();
    }
    @Test void pausedOrExpiredOrCrossTenantNeverWrites(){
        var c=command(rights,friend(rights));
        var check=dao.prepare(rights,c);
        assertThatThrownBy(()->f.inTx(()->dao.confirm(rights,c,check,0))).isInstanceOf(StateConflictException.class);
        jdbc.update("UPDATE crm_wecom_fence SET paused=1 WHERE tenant_id=?",f.tenant);
        assertThatThrownBy(()->f.inTx(()->dao.confirm(rights,c,check,check.deadline()))).isInstanceOf(StateConflictException.class);
        assertThat(count("crm_contact_person")).isZero();
        f.tenant=UUID.randomUUID().toString();
        assertThatThrownBy(()->dao.prepare(rights(rights.store(),"2"),c)).isInstanceOf(RuntimeException.class);
    }
    private Selection selection(){
        var capture=UUID.randomUUID();
        var ownership=jdbc.queryForObject("SELECT current_ownership_id FROM crm_store_summary WHERE tenant_id=? AND store_id=?",
                String.class,f.tenant,rights.store());
        jdbc.update("""
                INSERT INTO crm_visit(id,tenant_id,store_id,ownership_id,salesperson_id,visited_at,accepted_at,checkin_accepted_at,
                checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,
                request_id,created_at,updated_at,created_by,updated_by,capture_ref,status_code)
                VALUES(?,?,?,?,'2',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),120,30,'GCJ02',0,'{}','TEST',?,
                UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'test','test',?,'IN_PROGRESS')
                """,id,f.tenant,rights.store(),ownership,UUID.randomUUID().toString(),capture.toString());
        var visit=new WecomScene.Visit(f.tenant,rights.actor(),"2",rights.store(),ownership,id,capture,grant.expires());
        var account=grant.parts().getFirst().rows().getFirst().accountHash();
        var g=new WecomScene.Grant(grant.scope(),1,1,account,grant.expires());
        var lookup=new WecomScene.Lookup(new WecomScene.Call(visit,WecomScene.Action.FRIENDS,null,null,null,null,null,grant.expires()),
                new WecomScene.Answer(g,null,"OK",0,null,List.of(),null));
        var row=reader.candidates(rights.writer(),rights.writer(),lookup).rows().getFirst();
        return new Selection(UUID.randomUUID(),1,visit,g.scope(),1,1,account,id,row.source(),null,row.time(),row.version());
    }
    private String receive(Selection s,String hash){return f.inTx(()->dao.receive(s,hash.repeat(64)));}
    @Test void originalVisitOnlyAndLostReceiptReplay(){
        var s=selection();
        assertThat(receive(s,"a")).isEqualTo("RECEIVED");
        assertThat(receive(s,"a")).isEqualTo("RECEIVED");
        assertThat(count("crm_match_selection_inbox")).isOne();
        assertThat(count("crm_contact_person")).isZero();
        var option=dao.options(rights,"VISITS",null,null).items().getFirst();
        var cmd=command(rights,option);
        var result=confirm(rights,cmd);
        assertThat(confirm(rights,cmd)).isEqualTo(result);
        assertThat(dao.options(rights,"VISITS",null,null).items()).isEmpty();
        jdbc.update("UPDATE crm_visit SET status_code='INVALID' WHERE tenant_id=?",f.tenant);
        assertThatThrownBy(()->confirm(rights,cmd)).isInstanceOf(StateConflictException.class);
    }
    @Test void disableAndResumeThenFreezeOriginalOwnership(){
        var s=selection();
        String prefix=f.tenant+"/330100/FRIENDS/";
        flags.remove(prefix+"receive");
        assertThatThrownBy(()->receive(s,"a")).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThat(count("crm_match_selection_inbox")).isZero();
        flags.add(prefix+"receive");
        assertThat(receive(s,"a")).isEqualTo("RECEIVED");
        var c=command(rights,dao.options(rights,"VISITS",null,null).items().getFirst());
        flags.remove(prefix+"confirm");
        assertThatThrownBy(()->confirm(rights,c)).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        flags.add(prefix+"confirm");
        var proof=dao.prepare(rights,c);
        jdbc.update("UPDATE crm_store_ownership SET hold_reason='REVIEW' WHERE tenant_id=?",f.tenant);
        assertThatThrownBy(()->f.inTx(()->dao.confirm(rights,c,proof,proof.deadline())))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThat(count("crm_match_person_decision")).isZero();
        assertThat(count("crm_contact_person")).isZero();
        assertThat(count("crm_match_selection_inbox")).isOne();
    }
    @Test void gapOldVersionConflictAndWithdrawnVisit(){
        var s=selection();
        var next=new Selection(s.id(),2,s.visit(),s.scope(),1,1,s.accountHash(),id,s.source(),null,s.added(),s.evidence());
        assertThat(receive(next,"b")).isEqualTo("GAP");
        assertThat(receive(s,"a")).isEqualTo("RECEIVED");
        assertThat(receive(next,"b")).isEqualTo("RECEIVED");
        assertThat(receive(s,"a")).isEqualTo("OBSOLETE");
        assertThat(receive(next,"c")).isEqualTo("QUARANTINED");
        assertThat(dao.options(rights,"VISITS",null,null).items()).isEmpty();
        jdbc.update("UPDATE crm_visit SET status_code='VOID' WHERE tenant_id=?",f.tenant);
        var delayed=new Selection(UUID.randomUUID(),1,s.visit(),s.scope(),1,1,s.accountHash(),id,s.source(),null,s.added(),s.evidence());
        assertThat(receive(delayed,"d")).isEqualTo("QUARANTINED");
        assertThat(count("crm_contact_person")).isZero();
    }
}
