package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcStorePoolStoreTest.jdbc;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.PersonLinkStore.Rights;
import com.rigour.merchant.api.v1.model.StoreContactModels.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.api.v1.model.ReviewCase;
import com.rigour.integration.api.v1.model.WecomRead.Batch;
import com.rigour.integration.api.v1.model.WecomDelivery.Notice;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import java.time.Instant;
import com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.MatchCorrection.Change;
import com.rigour.merchant.application.port.out.PersonLinkStore.Live;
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
    private final com.rigour.merchant.application.port.out.ReviewDispatch.Route seat=
            new com.rigour.merchant.application.port.out.ReviewDispatch.Route("2","OWNER_ADDER");
    private JdbcReviewDispatch dispatch;
    private JdbcReviewCaseStore cards;
    private Rights admin(String employee){
        var writer=f.national("crm:store:manage",employee);
        return new Rights(null,"ALL",writer,List.of(writer,f.national(ReviewCase.READ,employee),f.national(ReviewCase.DECIDE,employee)));
    }
    private Selection openCase(){
        dispatch=new JdbcReviewDispatch(jdbc);
        for(String act:List.of("dispatch","read","decide","export"))flags.add(f.tenant+"/330100/FRIENDS/"+act);
        cards=new JdbcReviewCaseStore(jdbc,dao,dispatch,flags);
        var s=selection();
        assertThat(receive(s,"a")).isEqualTo("RECEIVED");
        route(s,seat);
        return s;
    }
    private void route(Selection s,com.rigour.merchant.application.port.out.ReviewDispatch.Route r){
        var seed=f.inTx(()->dispatch.load(f.tenant,s.id()));
        assertThat(seed).isNotNull();
        f.inTx(()->{dispatch.assign(seed,r,System.currentTimeMillis()+12000);return null;});
    }
    private ReviewCase.Page page(Rights a){
        return f.inTx(()->cards.list(a,null,null,"ALL",1,20,false));
    }
    private ReviewCase.Command decide(ReviewCase.Card row,ReviewCase.Action action,String... targets){
        boolean create=action==ReviewCase.Action.CONFIRM;
        var item=new ReviewCase.Item(row.id(),row.version(),action,List.of(targets),null,null,null,create?"店长":null,create?"经理":null);
        return new ReviewCase.Command("ALL",UUID.randomUUID().toString(),"当面已核实",List.of(item),null);
    }
    private List<ReviewCase.Result> apply(Rights a,ReviewCase.Command cmd){
        var plan=f.inTx(()->cards.plan(a,cmd));
        var checks=new HashMap<UUID,com.rigour.merchant.application.port.out.PersonLinkStore.Live>();
        for(var step:plan.steps())if(step.link()!=null){
            var check=f.inTx(()->dao.prepare(ReviewCaseReader.at(a,step.link().storeId()),step.link()));
            checks.put(step.item().id(),new com.rigour.merchant.application.port.out.PersonLinkStore.Live(check,check.deadline()));
        }
        return f.inTx(()->cards.commit(a,cmd,plan,checks));
    }
    @Test void duplicateVisitsDoNotRepeatNegativeAndAnotherStoreRemainsAvailable(){
        var s=openCase();
        var a=admin("2");
        var row=page(a).items().getFirst();
        var cmd=decide(row,ReviewCase.Action.NOT_PERSON);
        var response=apply(a,cmd);
        assertThat(cards.replay(a,cmd)).isEqualTo(response);
        var other=new Selection(UUID.randomUUID(),1,s.visit(),s.scope(),1,1,s.accountHash(),id,s.source(),null,s.added(),s.evidence());
        assertThat(receive(other,"d")).isEqualTo("RECEIVED");
        route(other,seat);
        assertThat(count("crm_match_case")).isOne();
        assertThat(count("crm_match_case_assignment")).isOne();
        assertThat(count("crm_match_case_evidence")).isEqualTo(2);
        assertThat(count("crm_match_case_negative")).isOne();
        assertThat(page(a).items().getFirst().state()).isEqualTo("EXCLUDED");
        assertThat(dao.options(rights,"VISITS",null,null).items()).isEmpty();
        var second=f.create("330105","未排除分店");
        f.claim(second,f.national("crm:pool:claim","2"));
        assertThat(friend(rights(second,"2")).identity()).isEqualTo(id);
        jdbc.update("UPDATE crm_wecom_identity SET display_name='新的有效称呼' WHERE tenant_id=?",f.tenant);
        route(other,seat);
        assertThat(page(a).items().getFirst().state()).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT release_reason FROM crm_match_case_negative WHERE tenant_id=?",String.class,f.tenant))
                .isEqualTo("EVIDENCE_CHANGED");
    }
    @Test void previewBoundToReasonSingleUseAndReassignmentRevokesOldView(){
        var s=openCase();
        var a=admin("2");
        var row=page(a).items().getFirst();
        assertThat(page(admin("3")).items()).isEmpty();
        var cmd=decide(row,ReviewCase.Action.DEFER);
        var preview=f.inTx(()->cards.preview(a,cmd));
        var altered=new ReviewCase.Command("ALL",cmd.requestId(),"不同原因",cmd.items(),preview.key());
        assertThatThrownBy(()->apply(a,altered)).isInstanceOf(StateConflictException.class);
        assertThat(count("crm_match_case_decision")).isZero();
        var batch=new ReviewCase.Command("ALL",cmd.requestId(),cmd.reason(),cmd.items(),preview.key());
        assertThat(apply(a,batch).getFirst().state()).isEqualTo("HELD");
        assertThat(cards.replay(a,batch)).hasSize(1);
        assertThatThrownBy(()->cards.replay(a,altered)).isInstanceOf(StateConflictException.class);
        assertThatThrownBy(()->apply(a,cmd)).isInstanceOf(StateConflictException.class);
        route(s,new com.rigour.merchant.application.port.out.ReviewDispatch.Route("3","CITY"));
        assertThat(page(a).items()).isEmpty();
        assertThatThrownBy(()->cards.replay(a,batch)).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThat(page(admin("3")).items()).hasSize(1);
        assertThat(count("crm_match_case_assignment")).isEqualTo(2);
    }
    @Test void personConfirmationAndCaseDecisionCommitTogether(){
        openCase();
        var a=admin("2");
        var card=page(a).items().getFirst();
        var cmd=decide(card,ReviewCase.Action.CONFIRM);
        assertThat(apply(a,cmd).getFirst().state()).isEqualTo("CONFIRMED");
        assertThat(cards.replay(a,cmd)).hasSize(1);
        assertThat(count("crm_match_person_decision")).isOne();
        assertThat(count("crm_match_case_decision")).isOne();
        assertThat(count("crm_contact_person")).isOne();
        assertThat(page(a).metrics().completed()).isOne();
    }
    @Test void splitRecalculatesWithinScopeAndLeavesHistory(){
        openCase();
        var a=admin("2");
        var row=page(a).items().getFirst();
        var second=f.create("330105","拆分测试分店");
        f.claim(second,f.national("crm:pool:claim","2"));
        var result=apply(a,decide(row,ReviewCase.Action.SPLIT,row.storeId(),second));
        assertThat(result.getFirst().children()).hasSize(1);
        assertThat(page(a).items()).hasSize(2).anyMatch(item->row.id().toString().equals(item.parent()));
        assertThat(count("crm_contact_person")).isZero();
        assertThatThrownBy(()->apply(a,decide(row,ReviewCase.Action.NOT_PERSON))).isInstanceOf(StateConflictException.class);
    }
    private ReviewCase.Command batch(Rights a){
        var items=page(a).items().stream().map(r->decide(r,ReviewCase.Action.DEFER).items().getFirst()).toList();
        assertThat(items).hasSize(2);
        var cmd=new ReviewCase.Command("ALL",UUID.randomUUID().toString(),"等待补证",items,null);
        var preview=f.inTx(()->cards.preview(a,cmd));
        return new ReviewCase.Command("ALL",cmd.requestId(),cmd.reason(),items,preview.key());
    }
    @Test void twoStoreBatchRollsBackOnChangeAndExpiredPreview(){
        openCase();
        var a=admin("2");
        var row=page(a).items().getFirst();
        var second=f.create("330105","批次测试分店");
        f.claim(second,f.national("crm:pool:claim","2"));
        apply(a,decide(row,ReviewCase.Action.SPLIT,row.storeId(),second));
        var cmd=batch(a);
        var plan=f.inTx(()->cards.plan(a,cmd));
        apply(a,decide(page(a).items().getLast(),ReviewCase.Action.DEFER));
        assertThatThrownBy(()->f.inTx(()->cards.commit(a,cmd,plan,Map.of()))).isInstanceOf(StateConflictException.class);
        assertThat(page(a).items().getFirst().state()).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_match_case_request WHERE tenant_id=? AND request_id=?",
                Integer.class,f.tenant,cmd.requestId())).isZero();
        var expired=batch(a);
        jdbc.update("UPDATE crm_match_case_preview SET expires_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND id=?",f.tenant,expired.preview().toString());
        assertThatThrownBy(()->apply(a,expired)).isInstanceOf(StateConflictException.class);
        assertThat(page(a).items().getFirst().state()).isEqualTo("OPEN");
        var valid=batch(a);
        assertThat(apply(a,valid)).hasSize(2);
        assertThat(cards.replay(a,valid)).hasSize(2);
        assertThat(page(a).items()).allMatch(card->"HELD".equals(card.state()));
    }
    @Test void unboundAdministratorAndTeamCanReadAssignedCardsButCannotDecide(){
        openCase();
        jdbc.update("UPDATE crm_store_summary SET deadline_at=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE tenant_id=? AND store_id=?",f.tenant,fixture.store);
        for(String view:List.of("ALL","TEAM")){
            var reader=f.national(com.rigour.merchant.application.service.StorePoolService.action(view),null);
            var a=new Rights(null,view,reader,List.of(reader,f.national(ReviewCase.READ,null)));
            assertThat(page(a).items()).singleElement().satisfies(c->assertThat(c.version()).isNull());
            var restricted=new Rights(null,view,reader,List.of(reader,f.hangzhou(ReviewCase.READ,"3")));
            assertThat(page(restricted).items()).isEmpty();
        }
        assertThat(page(admin("2")).items()).isEmpty();
        assertThat(count("crm_match_case_decision")).isZero();
    }

    @Test void caseScopeAndSwitchesApplyIndependentlyToListExportAndAction(){
        openCase();
        var a=admin("2");
        var row=page(a).items().getFirst();
        assertThat(f.inTx(()->cards.list(a,null,"610100","ALL",1,20,false)).total()).isZero();
        flags.remove(f.tenant+"/330100/FRIENDS/export");
        assertThat(f.inTx(()->cards.list(a,null,null,"ALL",1,20,true)).total()).isZero();
        flags.remove(f.tenant+"/330100/FRIENDS/decide");
        assertThatThrownBy(()->apply(a,decide(row,ReviewCase.Action.DEFER))).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThat(page(a).items()).hasSize(1);
        flags.remove(f.tenant+"/330100/FRIENDS/read");
        assertThat(page(a).items()).isEmpty();
    }
    @Test void childWithoutVisitIsEscalatedAfterDeadline(){
        openCase();
        var a=admin("2");
        var row=page(a).items().getFirst();
        var second=f.create("330105","改店测试");
        f.claim(second,f.national("crm:pool:claim","2"));
        var id=apply(a,decide(row,ReviewCase.Action.CHANGE_STORE,second)).getFirst().children().getFirst();
        assertThat(dispatch.children(f.tenant,"")).containsExactly(id);
        assertThat(f.inTx(()->dispatch.child(f.tenant,id)).expired()).isFalse();
        jdbc.update("UPDATE crm_match_case_assignment SET started_at=UTC_TIMESTAMP(6)-INTERVAL 49 HOUR WHERE tenant_id=? AND current_case=?",
                f.tenant,id.toString());
        var seed=f.inTx(()->dispatch.child(f.tenant,id));
        assertThat(seed.expired()).isTrue();
        var route=new com.rigour.merchant.application.port.out.ReviewDispatch.Route(null,"OPERATIONS");
        f.inTx(()->{dispatch.assignChild(id,seed,route,System.currentTimeMillis()+12000);return null;});
        assertThat(page(a).items()).anyMatch(c->"OPERATIONS".equals(c.state()) && c.id().equals(id));
    }
    @Test void concurrentOperationsClaimSingleWinner() throws Exception {
        var s=openCase();
        route(s,new com.rigour.merchant.application.port.out.ReviewDispatch.Route(null,"OPERATIONS"));
        var gate=new java.util.concurrent.CyclicBarrier(2);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var jobs=List.of(admin("2"),admin("3")).stream().map(a->pool.submit(()->{
                var cmd=decide(page(a).items().getFirst(),ReviewCase.Action.CLAIM);
                var plan=f.inTx(()->cards.plan(a,cmd));
                gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try{f.inTx(()->cards.commit(a,cmd,plan,Map.of()));return true;}
                catch(com.rigour.shared.context.AuthorizationDeniedException | StateConflictException conflict){return false;}
            })).toList();
            assertThat(List.of(jobs.getFirst().get(),jobs.getLast().get())).containsExactlyInAnyOrder(true,false);
        }
        assertThat(count("crm_match_case_decision")).isOne();
    }

    private JdbcCorrectionStore corrections;
    private JdbcMatchEffects effects;
    private Rights operator(String store,String employee){
        return ReviewCaseReader.at(admin(employee),store);
    }
    private Subject subject(String store){
        return f.inTx(()->corrections.list(operator(store,"2"))).getFirst();
    }
    private Subject initial(){
        confirm(rights,command(rights,friend(rights)));
        for(var op:List.of("preview","write","replay"))flags.add(f.tenant+"/330100/FRIENDS/"+op);
        corrections=new JdbcCorrectionStore(jdbc,dao,JdbcWecomStoreTest.contacts,flags);
        effects=new JdbcMatchEffects(jdbc);
        return subject(rights.store());
    }
    private Change change(Subject s,Kind k,String target,String person){
        return new Change(UUID.randomUUID(),s.decision(),s.store(),s.version(),k,target,person,s.started()-1000,null,null,"现场核对");
    }
    private Commit preview(Change c){
        var p=f.inTx(()->corrections.preview(operator(c.store(),"2"),c));
        assertThat(p.documents()).isZero();
        assertThat(p.token()).isNotNull();
        return new Commit(c,p.token());
    }
    private Result save(Commit cmd){
        var a=operator(cmd.change().store(),"2");
        var q=f.inTx(()->corrections.prepare(a,cmd));
        return f.inTx(()->corrections.commit(a,cmd,new Live(q,q.deadline())));
    }
    private void finish(){
        var jobs=f.inTx(()->effects.claim(f.tenant));
        assertThat(jobs).hasSize(2);
        for(var d:jobs)f.inTx(()->{
            if("CRM".equals(d.effect().target())){effects.local(d.effect());effects.local(d.effect());}
            effects.complete(d,"a".repeat(64));
            return null;
        });
    }
    private Commit inverse(Subject s){
        assertThat(s.reversible()).isTrue();
        return preview(new Change(UUID.randomUUID(),s.decision(),s.store(),s.version(),s.kind(),null,null,s.fromMs(),s.untilMs(),s.latest(),"撤销误操作"));
    }
    @Test void correctionBranchAndInverseKeepOriginalAndBlockReassignment(){
        var s=initial();
        var second=f.create("330105","同主体二分店");
        f.claim(second,f.national("crm:pool:claim","2"));
        var cmd=preview(change(s,Kind.BRANCH,second,null));
        var saved=save(cmd);
        assertThat(f.inTx(()->corrections.replay(operator(s.store(),"2"),cmd))).isEqualTo(saved);
        assertThatThrownBy(()->corrections.replay(operator(s.store(),"3"),cmd)).isInstanceOf(StateConflictException.class);
        assertThatThrownBy(()->save(cmd)).isInstanceOf(RuntimeException.class);
        assertThat(dao.options(rights,"FRIENDS",null,null).items()).isEmpty();
        assertThat(subject(second).state()).isEqualTo("PENDING");
        finish();
        assertThat(dao.options(rights,"FRIENDS",null,null).items()).isEmpty();
        assertThat(subject(second).person()).isEqualTo(s.person());
        save(inverse(subject(second)));finish();
        assertThat(subject(s.store()).person()).isEqualTo(s.person());
        assertThat(subject(s.store()).started()).isEqualTo(s.started());
        assertThat(count("crm_match_correction")).isEqualTo(2);
        assertThat(count("crm_match_person_decision")).isOne();
        assertThat(count("crm_match_effect_inbox")).isEqualTo(2);
    }
    @Test void correctionRejectsExpiredCrossActorChangedPayloadAndRevokedScope(){
        var s=initial();var c=change(s,Kind.TIME,null,null);var cmd=preview(c);
        assertThatThrownBy(()->corrections.prepare(operator(s.store(),"3"),cmd)).isInstanceOf(StateConflictException.class);
        var other=change(s,Kind.TIME,null,null);
        assertThatThrownBy(()->save(new Commit(other,cmd.token()))).isInstanceOf(StateConflictException.class);
        jdbc.update("UPDATE crm_match_correction_preview SET expires_at=UTC_TIMESTAMP(6) WHERE tenant_id=?",f.tenant);
        assertThatThrownBy(()->save(cmd)).isInstanceOf(StateConflictException.class);
        var fresh=preview(c);
        flags.remove(f.tenant+"/330100/FRIENDS/write");
        assertThatThrownBy(()->save(fresh)).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThat(count("crm_match_correction")).isZero();
    }
    @Test void correctionDeadLetterRemainsLockedUntilAuthorizedVersionedReplay(){
        var s=initial();var cmd=preview(change(s,Kind.TIME,null,null));save(cmd);
        for(int i=0;i<5;i++){
            jdbc.update("UPDATE crm_match_effect_outbox SET next_at=UTC_TIMESTAMP(6) WHERE tenant_id=?",f.tenant);
            for(var d:f.inTx(()->effects.claim(f.tenant)))f.inTx(()->{
                if("CRM".equals(d.effect().target())){effects.local(d.effect());effects.complete(d,"a".repeat(64));}
                else effects.fail(d);
                return null;
            });
            assertThat(subject(s.store()).state()).isEqualTo(i<4?"PARTIAL":"DEAD");
        }
        var dead=subject(s.store());
        assertThatThrownBy(()->preview(change(dead,Kind.TIME,null,null))).isInstanceOf(StateConflictException.class);
        var a=operator(s.store(),"2");
        var retry=new Replay(s.store(),s.decision(),dead.latest(),dead.statusVersion(),"已恢复");
        f.inTx(()->corrections.retry(a,retry));
        assertThatThrownBy(()->corrections.retry(a,retry)).isInstanceOf(StateConflictException.class);
        var jobs=f.inTx(()->effects.claim(f.tenant));
        assertThat(jobs).hasSize(1);
        f.inTx(()->{effects.complete(jobs.getFirst(),"b".repeat(64));return null;});
        assertThat(subject(s.store()).state()).isEqualTo("CLOSED");
        assertThat(subject(s.store()).started()).isEqualTo(cmd.change().fromMs());
    }
    @Test void correctionWrongPersonCanBeReversedWithoutDeletingEitherContact(){
        var s=initial();
        var other=f.inTx(()->JdbcWecomStoreTest.contacts.create(rights.writer(),s.store(),
                new Create(UUID.randomUUID().toString(),"张经理","经理",false,null,null),Instant.now()));
        save(preview(change(subject(s.store()),Kind.PERSON,null,other.id())));finish();
        assertThat(subject(s.store()).person()).isEqualTo(other.id());
        save(inverse(subject(s.store())));finish();
        assertThat(subject(s.store()).person()).isEqualTo(s.person());
        assertThat(count("crm_match_identity_history")).isEqualTo(3);
        assertThat(count("crm_contact_person")).isEqualTo(2);
    }
    @Test void correctionClosedPeriodLeavesCurrentAndSuccessorBlocksUndo(){
        var s=initial();
        var c=new Change(UUID.randomUUID(),s.decision(),s.store(),s.version(),Kind.TIME,null,null,
                s.started()-86400000,s.started(),null,"任职起点补正");
        save(preview(c));finish();
        assertThat(subject(s.store()).started()).isEqualTo(s.started());
        jdbc.update("UPDATE crm_store_contact SET revision=revision+1 WHERE tenant_id=? AND store_id=?",f.tenant,s.store());
        assertThat(subject(s.store()).successor()).isTrue();
        assertThat(subject(s.store()).reversible()).isFalse();
    }
    @Test void correctionInvalidScopeAndMissingStoreRevealNothing(){
        var s=initial();
        var wrong=change(s,Kind.STORE,"9999",null);
        for(int i=0;i<2;i++){
            var referral=f.inTx(()->corrections.preview(operator(s.store(),"2"),wrong));
            assertThat(referral.referred()).isTrue();
            assertThat(referral.targetLabel()).isNull();
            assertThat(referral.token()).isNull();
        }
        assertThat(count("crm_match_correction_referral")).isOne();
        assertThat(subject(s.store()).referral()).isTrue();
        var foreign=operator(s.store(),"2");
        String original=f.tenant;
        try{
            f.tenant=UUID.randomUUID().toString();
            var other=operator(s.store(),"2");
            assertThat(corrections.list(other)).isEmpty();
            assertThatThrownBy(()->corrections.preview(other,change(s,Kind.TIME,null,null)))
                    .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        }finally{f.tenant=original;}
        assertThat(corrections.list(foreign)).hasSize(1);
        assertThat(count("crm_match_correction_preview")).isZero();
    }
    @Test void correctionStaleLeaseAndWrongReceiptCannotClose(){
        var subject=initial();
        var cmd=preview(change(subject,Kind.TIME,null,null));
        var a=operator(subject.store(),"2");
        var proof=f.inTx(()->corrections.prepare(a,cmd));
        assertThatThrownBy(()->f.inTx(()->corrections.commit(a,cmd,new Live(proof,1)))).isInstanceOf(StateConflictException.class);
        save(cmd);
        var job=f.inTx(()->effects.claim(f.tenant)).getFirst();
        effects.complete(new Delivery(job.effect(),UUID.randomUUID(),job.deadline()),"a".repeat(64));
        assertThatThrownBy(()->effects.complete(new Delivery(job.effect(),job.lease(),1),"a".repeat(64)))
                .isInstanceOf(StateConflictException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_match_effect_outbox WHERE tenant_id=? AND state='ACK'",
                Integer.class,f.tenant)).isZero();
        assertThatThrownBy(()->f.inTx(()->CorrectionGuard.lock(jdbc,f.tenant,CorrectionGuard.stream(id))))
                .isInstanceOf(StateConflictException.class);
    }
    @Test void correctionCrossCityReferralRequiresNamedOperatorAndBothCityScopes(){
        var s=initial();
        var city=f.create("330203","外市分店");
        f.claim(city,f.national("crm:pool:claim","2"));
        for(String op:List.of("preview","write","read","confirm"))flags.add(f.tenant+"/330200/FRIENDS/"+op);
        var c=change(s,Kind.STORE,city,null);
        var a=operator(s.store(),"2");
        assertThat(f.inTx(()->corrections.preview(a,c)).referred()).isTrue();
        flags.add(f.tenant+"/330100/FRIENDS/operator/2");
        assertThat(f.inTx(()->corrections.preview(a,c)).referred()).isTrue();
        flags.add(f.tenant+"/330200/FRIENDS/operator/2");
        save(preview(c));finish();
        assertThat(subject(city).referral()).isFalse();
        flags.remove(f.tenant+"/330100/FRIENDS/operator/2");
        assertThat(corrections.list(operator(city,"2"))).isEmpty();
    }
    @Test void correctionIdentifiesOriginalCasePermissionsFromActualConfirmation(){
        openCase();
        var a=admin("2");
        apply(a,decide(page(a).items().getFirst(),ReviewCase.Action.CONFIRM));
        var store=new JdbcCorrectionStore(jdbc,dao,JdbcWecomStoreTest.contacts,flags);
        var decision=jdbc.queryForObject("SELECT request_id FROM crm_match_person_decision WHERE tenant_id=?",String.class,f.tenant);
        assertThat(store.fromCase(f.tenant,decision)).isTrue();
        assertThat(store.fromCase(UUID.randomUUID().toString(),decision)).isFalse();
    }
    @Test void correctionConcurrentInverseHasOneWinner() throws Exception{
        var s=initial();save(preview(change(s,Kind.TIME,null,null)));finish();
        var first=inverse(subject(s.store()));var second=inverse(subject(s.store()));
        var gate=new java.util.concurrent.CyclicBarrier(2);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var jobs=List.of(first,second).stream().map(c->pool.submit(()->{
                var a=operator(s.store(),"2");
                var q=f.inTx(()->corrections.prepare(a,c));
                gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try{f.inTx(()->corrections.commit(a,c,new Live(q,q.deadline())));return true;}
                catch(StateConflictException | org.springframework.dao.ConcurrencyFailureException conflict){return false;}
            })).toList();
            assertThat(List.of(jobs.getFirst().get(),jobs.getLast().get())).containsExactlyInAnyOrder(true,false);
        }
        assertThat(count("crm_match_correction")).isEqualTo(2);
        finish();
    }
}
