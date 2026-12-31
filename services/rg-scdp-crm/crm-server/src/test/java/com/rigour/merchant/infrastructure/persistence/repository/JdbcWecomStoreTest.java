package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.api.v1.model.WecomModels.*;
import com.rigour.merchant.application.port.out.WecomStore.Period;
import com.rigour.merchant.application.port.out.WecomStore.Search;
import java.time.LocalDate;
import com.rigour.merchant.api.v1.model.StoreContactModels.Create;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Instant;
import com.rigour.merchant.api.v1.model.RegionalReach.Seller;
import com.rigour.merchant.api.v1.model.RegionalReach.Request;
import java.util.*;
import com.rigour.integration.api.v1.model.WecomRead.*;
import com.rigour.integration.api.v1.model.WecomDelivery.Notice;
import com.rigour.merchant.api.v1.model.WecomStatus.Query;
import org.junit.jupiter.api.*;
import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.integration.api.v1.model.WecomRead;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.api.v1.model.WecomCustomer;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import com.rigour.shared.core.sync.RecordEnvelope;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;

class JdbcWecomStoreTest {
    static JdbcWecomStore wecom; static JdbcStoreContactStore contacts;
    JdbcStorePoolStoreTest f; String store; Instant now=Instant.parse("2026-11-17T08:00:00Z");
    @BeforeAll static void setup(){JdbcStorePoolStoreTest.setup();contacts=new JdbcStoreContactStore(JdbcStorePoolStoreTest.jdbc,JdbcStorePoolStoreTest.store);wecom=new JdbcWecomStore(JdbcStorePoolStoreTest.jdbc,contacts);}
    @AfterAll static void stop(){JdbcStorePoolStoreTest.stopContainer();}
    @BeforeEach void init(){f=new JdbcStorePoolStoreTest();f.tenant();store=f.create("330105","星河门店");f.claim(store,f.hangzhou("crm:pool:claim","2"));}
    CustomerFact customer(String id,String origin){return new CustomerFact(id,"王店长",now.minusSeconds(10),origin);}
    void sync(String employee,long sequence,CustomerFact... people){f.inTx(()->{wecom.accept(new Snapshot(f.tenant,"corp:app",employee,"销售"+employee,sequence,now,true,List.of(people)),now);return null;});}
    Page rows(String employee){return wecom.list(f.hangzhou("crm:pool:private-read",employee),true,false,null,20);}
    @Test void emailOnlyIsNeitherPhoneNorOfficialRelation() {
        sync("2",1);
        var s = f.hangzhou("crm:store:visit-write","2");
        var cmd = new Create(UUID.randomUUID().toString(),"甲","店长",false,null,null,null,"person@example.com");
        f.inTx(() -> contacts.create(s,store,cmd,now));
        var counts = wecom.storeSummary(f.hangzhou("crm:pool:private-read","2"),store);
        assertThat(counts.contacts()).isOne();
        assertThat(counts.phoneContacts()).isZero();
        assertThat(counts.wecomContacts()).isZero();
    }
    @Test void dailySourceUsesShanghaiDayAndActualNewRelationships(){
        var query=new FieldworkSourceQuery(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(JdbcStorePoolStoreTest.jdbc));
        var before=now;now=Instant.parse("2026-11-16T15:00:00Z");
        sync("2",1,customer("baseline","NEW"));sync("3",1);
        now=before;sync("2",2,customer("baseline","NEW"),customer("shared","NEW"),customer("transfer","TRANSFER"));sync("3",2,customer("shared","NEW"));
        sync("4",1,customer("late-baseline","BASELINE"));
        var cmd=new com.rigour.merchant.api.v1.model.FieldworkSources.Query(java.time.LocalDate.parse("2026-11-17"),now,List.of("2","3","4","5"),List.of());
        var result=query.find(f.tenant,cmd);
        assertThat(result.contacts().get("2").additions()).hasSize(1).isEqualTo(result.contacts().get("3").additions());
        assertThat(result.contacts().get("4").status()).isEqualTo("PARTIAL");assertThat(result.contacts()).doesNotContainKey("5");
        assertThat(query.find(UUID.randomUUID().toString(),cmd).contacts()).isEmpty();
    }
    @Test void missingPersonalSnapshotIsNotAStatementAboutTheCompany(){
        var me=f.hangzhou("crm:pool:private-read","2");
        var empty=wecom.summary(me,true,now.minusSeconds(100),now);
        assertThat(empty.hasTenantSnapshot()).isFalse();
        assertThat(empty.activeContacts()).isNull();
        sync("3",1,customer("other","NEW"));
        var missing=wecom.summary(me,true,now.minusSeconds(100),now);
        assertThat(missing.hasTenantSnapshot()).isTrue();
        assertThat(missing.dataStatus()).isEqualTo("NOT_CONNECTED");
        assertThat(missing.syncedAt()).isNull();
        assertThat(missing.activeContacts()).isNull();
        assertThat(missing.linkedContacts()).isNull();
        assertThat(missing.pendingContacts()).isNull();
        assertThat(missing.newContacts()).isNull();
        assertThat(rows("2").total()).isZero();
        sync("2",1);
        var ready=wecom.summary(me,true,now.minusSeconds(100),now);
        assertThat(ready.hasTenantSnapshot()).isTrue();
        assertThat(ready.dataStatus()).isEqualTo("READY");
        assertThat(ready.activeContacts()).isZero();
        assertThat(ready.pendingContacts()).isZero();
    }
    @Test void noConnectionIsUnknownAndBaselineIsNotAcquisition(){
        var s=f.hangzhou("crm:pool:private-read","2");assertThat(wecom.summary(s,true,now.minusSeconds(100),now).activeContacts()).isNull();
        sync("2",1,customer("first","NEW"));var result=wecom.summary(s,true,now.minusSeconds(100),now);
        assertThat(result.activeContacts()).isEqualTo(1);assertThat(result.newContacts()).isZero();assertThat(result.pendingContacts()).isEqualTo(1);
        sync("2",2,customer("first","NEW"),customer("second","NEW"));assertThat(wecom.summary(s,true,now.minusSeconds(100),now).newContacts()).isEqualTo(1);
        sync("2",3);assertThat(rows("2").total()).isZero();assertThat(wecom.summary(s,true,now.minusSeconds(100),now).newContacts()).isEqualTo(1);
        sync("2",4,new CustomerFact("second","王店长",now,"NEW"));assertThat(wecom.summary(s,true,now.minusSeconds(100),now).newContacts()).isEqualTo(1);
    }
    @Test void rebindingAnActiveRelationKeepsRolesAndProjection() {
        sync("2",1,customer("first","BASELINE"));
        var s=f.hangzhou("crm:store:visit-write","2");
        var id=rows("2").items().getFirst().id();
        var writer=new JdbcStoreContactStore(f.jdbc,f.store);
        org.springframework.test.util.ReflectionTestUtils.setField(writer,"readRoles",true);
        org.springframework.test.util.ReflectionTestUtils.setField(writer,"writeRoles",true);
        var roles=List.of(com.rigour.merchant.application.service.ContactRoles.text("老板"),
                com.rigour.merchant.application.service.ContactRoles.text("采购"));
        var p=f.inTx(()->writer.create(s,store,new Create(UUID.randomUUID().toString(),"甲","老板",true,null,null,roles),now));
        historical(id,p.id());
        assertThat(rows("2").items().getFirst().stores().getFirst().roles()).isEqualTo(roles);
        assertThat(writer.list(s,store).getFirst().revision()).isEqualTo(p.revision());
    }

    @Test void addedCountsCurrentFriendsByActualShanghaiDateIncludingImportsRegardlessOfCredit(){
        var personal=f.hangzhou("crm:pool:private-read","2");
        var start=Instant.parse("2026-10-31T16:00:00Z");
        var day=new Period(LocalDate.of(2026,11,1),LocalDate.of(2026,11,1));
        var before=new CustomerFact("prior","前一日",start.minusSeconds(1),"BASELINE");
        var first=new CustomerFact("early","王%店长",start,"BASELINE");
        var second=new CustomerFact("late","晚班店长",start.plusSeconds(86399),"TRANSFER");
        var after=new CustomerFact("next","次日",start.plusSeconds(86400),"RETURN");
        sync("2",1,before,first,second,after,new CustomerFact("lost","已删除",start,"NEW"));
        sync("2",2,before,first,second,after);
        sync("3",1,new CustomerFact("prior","前一日",start,"BASELINE"),new CustomerFact("other","其他销售",start,"BASELINE"));
        var summary=wecom.summary(personal,true,start,now,day);
        assertThat(summary.activeContacts()).isEqualTo(4);
        assertThat(summary.addedContacts()).isEqualTo(2);
        assertThat(summary.newContacts()).isZero();
        assertThat(summary.pendingContacts()).isEqualTo(4);
        assertThat(summary.linkedContacts()).isZero();
        var filter=new Search("ADDED","店长",day);
        var a=wecom.list(personal,true,filter,null,1);
        assertThat(a.total()).isEqualTo(2);
        assertThat(a.nextCursor()).isNotNull();
        var b=wecom.list(personal,true,filter,a.nextCursor(),1);
        assertThat(b.nextCursor()).isNull();
        assertThat(a.items().getFirst().id()).isNotEqualTo(b.items().getFirst().id());
        assertThat(List.of(a.items().getFirst(),b.items().getFirst())).extracting(Person::addedOn).containsOnly(day.from());
        assertThat(wecom.list(personal,true,new Search("ALL","%",day),null,20).total()).isOne();
        assertThat(wecom.list(personal,true,new Search("ALL","_",day),null,20).total()).isZero();
        assertThat(wecom.list(personal,true,new Search("LINKED","",day),null,20).total()).isZero();
        var writer=f.hangzhou("crm:store:visit-write","2");
        var p=f.inTx(()->contacts.create(writer,store,new Create(UUID.randomUUID().toString(),"确认姓名","店长",true,null,null),now));
        historical(a.items().getFirst().id(),p.id());historical(b.items().getFirst().id(),p.id());
        var linked=wecom.summary(personal,true,start,now,day);
        assertThat(linked.activeContacts()).isEqualTo(3);
        assertThat(linked.linkedContacts()).isOne();
        assertThat(linked.addedContacts()).isOne();
        assertThat(wecom.list(personal,true,new Search("LINKED","确认姓名",day),null,20).total()).isOne();
        assertThat(wecom.list(personal,true,new Search("PENDING","",day),null,20).total()).isEqualTo(2);
    }
    @Test void explicitBindingReusesPersonAndDeduplicatesSalesAndPagination(){
        sync("2",1,customer("first","BASELINE"),customer("second","BASELINE"));sync("3",1,customer("first","BASELINE"));
        var s=f.hangzhou("crm:store:visit-write","2");var p=f.inTx(()->contacts.create(s,store,new Create(UUID.randomUUID().toString(),"王老板","老板",true,null,null),now));
        var before=f.store.detail(s,store);
        var list=rows("2");for(var identity:list.items())historical(identity.id(),p.id());
        assertThat(rows("2").total()).isEqualTo(1);assertThat(rows("2").items().getFirst().stores()).extracting(Store::name).containsExactly("星河门店");
        var projected = rows("2").items().getFirst().stores().getFirst();
        assertThat(projected.roles()).isNull();
        assertThat(new tools.jackson.databind.ObjectMapper().writeValueAsString(projected)).doesNotContain("roles");
        var reader = new JdbcWecomStore(f.jdbc,contacts);
        org.springframework.test.util.ReflectionTestUtils.setField(reader,"readRoles",true);
        assertThat(reader.list(f.hangzhou("crm:pool:private-read","2"),true,false,null,20)
                .items().getFirst().stores().getFirst().roles()).extracting(role -> role.name()).containsExactly("老板");
        assertThat(contacts.list(s,store)).hasSize(1);assertThat(contacts.list(s,store).getFirst().wecomRelations()).hasSize(2);
        var all=f.national("crm:store:manage","1");assertThat(wecom.summary(all,false,now.minusSeconds(100),now).activeContacts()).isEqualTo(1);
        assertThat(f.store.detail(s,store).deadlineAt()).isEqualTo(before.deadlineAt());
        assertThat(wecom.list(s,true,true,null,1).total()).isZero();
    }
    @Test void staleSnapshotsCannotResurrectDeletedRelationsAndTotalIgnoresPageSize(){
        try(var ids=org.mockito.Mockito.mockStatic(com.baomidou.mybatisplus.core.toolkit.IdWorker.class)){
            ids.when(com.baomidou.mybatisplus.core.toolkit.IdWorker::getId).thenReturn(9007199254740992L,9007199254740993L);
            sync("2",1,customer("one","BASELINE"),customer("two","BASELINE"));
        }
        var s=f.hangzhou("crm:pool:private-read","2");
        var page=wecom.list(s,true,false,null,1);assertThat(page.total()).isEqualTo(2);assertThat(page.items()).hasSize(1);assertThat(page.nextCursor()).isNotNull();
        assertThat(wecom.list(s,true,false,page.nextCursor(),1).items().getFirst().id()).isNotEqualTo(page.items().getFirst().id());
        sync("2",2);sync("2",1,customer("one","BASELINE"));assertThat(rows("2").total()).isZero();
        assertThatThrownBy(()->sync("2",2,customer("one","BASELINE"))).isInstanceOf(StateConflictException.class);
    }
    static final String KEY=Base64.getEncoder().encodeToString(new byte[32]);
    // Seed historical links before the write gate. New confirmations are exercised in JdbcPersonLinkTest.
    private void historical(String identity,String person){
        f.jdbc.update("UPDATE crm_wecom_identity SET contact_id=? WHERE tenant_id=? AND id=?",person,f.tenant,identity);
    }
    private com.rigour.merchant.api.v1.model.StoreContactModels.Contact legacyPerson(
            com.rigour.merchant.application.service.StoreScope writer,String local,String name){
        var row=f.inTx(()->contacts.create(writer,store,new Create(UUID.randomUUID().toString(),name,"老板",false,null,null),now));
        historical(local,row.id());
        return row;
    }
    Batch grant(long sequence,boolean pending){
        var id=UUID.randomUUID();
        String scope=com.rigour.integration.api.v1.model.WecomDelivery.fenceKey("corp","1","xa","corp:app");
        var sealed=RecordEnvelope.seal(KEY,WecomRead.aad(f.tenant,scope,id,"2"),"employee-account".getBytes());
        var self=new Employee("2","E2",hash("employee-account"),Base64.getEncoder().encodeToString(sealed),1,true,true,true,System.currentTimeMillis()-1000,1,1,
                pending,false,false,pending?List.of(com.rigour.integration.api.v1.model.WecomSnapshot.hash(List.of("corp:app","first"))):List.of());
        var gap=pending || sequence==5;
        var other=new Employee("3","E3",hash("other"),"hidden",1,true,true,!gap,gap?0:System.currentTimeMillis()-1000,
                1,1,false,false,false,List.of());
        long issued=System.currentTimeMillis();
        return new Batch(f.tenant,"corp","1","xa","corp:app",1,UUID.randomUUID(),issued-2000,id,
                sequence,issued,issued+30000,true,1,2,List.of(new Part(1,List.of(self,other))));
    }
    @Test void nonSalesAdministratorsAndCrossCityManagersStillRequireTheTargetGrant(){
        var db=JdbcStorePoolStoreTest.jdbc;
        var b=grant(1,false);
        var fence=new JdbcWecomFence(db);
        var domains=Set.of(b.domain());
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("WECOM_DETAIL_KEK_TEST",KEY);
        var delta=new JdbcWecomDeltaStore(db,fence,env,"TEST",Optional.empty());
        var read=new JdbcWecomReadStore(db,delta,env,true,domains,domains,domains,domains);
        sync("2",1,customer("first","BASELINE"));
        var local=rows("2").items().getFirst().id();
        var writer=f.hangzhou("crm:store:visit-write","2");
        legacyPerson(writer,local,"店长");
        fence.receive(new Notice(f.tenant,b.scope(),1,false));
        db.update("UPDATE crm_wecom_relation SET auth_scope=?,binding_revision=1 WHERE tenant_id=?",b.scope(),f.tenant);
        db.update("UPDATE crm_wecom_identity SET external_userid='first',identity_scope='corp:app',avatar_url='https://wx.qlogo.cn/x' WHERE tenant_id=?",f.tenant);
        var json=new tools.jackson.databind.ObjectMapper();
        var context=json.writeValueAsString(List.of(f.tenant,b.scope(),hash(List.of("corp:app","first")),"2",now.minusSeconds(10).getEpochSecond()));
        var note=new WecomDelta.Notes("下属备注",null,null,List.of(new WecomDelta.Tag("a","组","类型",1)),201);
        db.update("""
                INSERT INTO crm_wecom_relation_detail SELECT tenant_id,identity_id,employee_id,added_at,'TEST',?
                FROM crm_wecom_relation WHERE tenant_id=?
                """,RecordEnvelope.seal(KEY,context,json.writeValueAsBytes(note)),f.tenant);
        read.renew(b);
        var admin=f.national("crm:store:manage",null);
        var dept=new StoreAccessView.Grant("DEPARTMENT",List.of("10"),false,false,
                List.of(new StoreAccessView.Area(JdbcStorePoolStoreTest.VERSION,"330100")));
        var boss=f.scope("crm:pool:team-read","99",List.of(dept),false,List.of(),Map.of("10:false",List.of("E2")));
        var team=new Query("TEAM",store,List.of(),List.of(local),false);
        var company=new Query("ALL",null,List.of(),List.of(local),false);
        for(var viewer:List.of(admin,boss)){
            var rights=Map.of("status",viewer,"identity",viewer,"copy",viewer,"notes",viewer);
            var item=read.read(viewer,rights,viewer==admin?company:team,true).items().getFirst();
            assertThat(item.status()).isEqualTo("COLLEAGUE");
            assertThat(item.syncedAt()).isPositive();
            var identity=item.identities().getFirst();
            assertThat(identity.profile().externalUserId()).isEqualTo("first");
            assertThat(identity.profile().avatarUrl()).isEqualTo("https://wx.qlogo.cn/x");
            assertThat(identity.followRows().getFirst().remark()).isEqualTo("下属备注");
            assertThat(identity.followRows().getFirst().addWay()).isEqualTo(201);
            assertThat(identity.followRows().getFirst().tags()).containsExactly("组 · 类型");
            assertThat(identity.followRows().getFirst().mine()).isFalse();
        }
        var outside=f.scope("crm:pool:team-read","99",List.of(dept),false,List.of(),Map.of("10:false",List.of("E3")));
        assertThat(read.read(outside,Map.of("status",outside,"identity",outside),team,true).items()).isEmpty();
        var limited=read.read(boss,Map.of("status",boss,"identity",boss,"notes",outside),team,true);
        assertThat(limited.items().getFirst().identities().getFirst().followRows()).isEmpty();
        var pub=f.create("330105","公海门店");
        db.update("""
                INSERT INTO crm_store_contact
                SELECT tenant_id,?,contact_id,role_name,0,'ACTIVE',1,NOW(),NOW(),'a','a'
                FROM crm_store_contact WHERE tenant_id=? AND store_id=?
                """,pub,f.tenant,store);
        var publicStatus=new Query("ALL",pub,List.of(),List.of(local),true);
        var statusOnly=read.read(admin,Map.of("status",admin),publicStatus,false).items().getFirst();
        assertThat(statusOnly.status()).isEqualTo("COLLEAGUE");
        assertThat(statusOnly.identities()).isEmpty();
        for(var view:List.of("TEAM","MINE","PUBLIC"))
            assertThat(read.read(boss,Map.of("status",boss),new Query(view,pub,List.of(),List.of(local),true),false).items()).isEmpty();
        var personal=new Query("MINE",null,List.of(),List.of(local),false);
        assertThat(read.read(boss,Map.of("status",boss),personal,true).items()).isEmpty();
        var other=b.parts().getFirst().rows().getLast();
        read.renew(new Batch(b.tenant(),b.corp(),b.agent(),b.scopeId(),b.identityScope(),b.generation(),b.verification(),
                b.observed(),UUID.randomUUID(),2,b.issued(),b.expires(),false,1,1,List.of(new Part(1,List.of(other)))));
        var revoked=read.read(admin,Map.of("status",admin,"identity",admin,"notes",admin,"copy",admin),company,true);
        assertThat(revoked.items().getFirst().status()).isEqualTo("STALE");
        assertThat(revoked.items().getFirst().identities()).isEmpty();
        assertThat(read.read(boss,Map.of("status",boss,"identity",boss),team,true).items().getFirst().identities()).isEmpty();
    }
    @Test void shortLeaseScopesAndStickyRedaction(){
        var db=JdbcStorePoolStoreTest.jdbc;
        var b=grant(1,false);var fence=new JdbcWecomFence(db);
        var env=new org.springframework.mock.env.MockEnvironment();
        var domains=Set.of(b.domain());
        env.setProperty("WECOM_READ_ACCOUNT_KEY",KEY);
        env.setProperty("WECOM_DETAIL_KEK_TEST",KEY);
        var delta=new JdbcWecomDeltaStore(db,fence,env,"TEST",Optional.empty());
        var read=new JdbcWecomReadStore(db,delta,env,true,domains,domains,domains,domains);
        var user=f.hangzhou("crm:pool:private-read","2");
        var writer=f.hangzhou("crm:store:visit-write","2");
        var rights=Map.of("status",user,"identity",user,"copy",user);
        sync("2",1,customer("first","BASELINE"));
        var local=rows("2").items().getFirst().id();
        var person=legacyPerson(writer,local,"张老板");
        var q=new Query("MINE",store,List.of(person.id()),List.of(),false);
        var detail=new Query("MINE",store,List.of(),List.of(local),false);
        var restricted=f.hangzhou("crm:pool:private-read","3");
        assertThat(read.read(restricted,Map.of("status",restricted),q,false).items()).isEmpty();
        assertThat(read.read(user,rights,q,false).items().getFirst().status()).isEqualTo("STALE");
        fence.receive(new Notice(f.tenant,b.scope(),1,false));
        db.update("UPDATE crm_wecom_relation SET auth_scope=?,binding_revision=1 WHERE tenant_id=?",b.scope(),f.tenant);
        f.inTx(()->{read.renew(b);read.renew(b);return null;});
        assertThat(contacts.list(user,store).getFirst().wecomRelations()).isEmpty();
        assertThat(rows("2").items().getFirst().relations()).isEmpty();
        var legacy=read.read(user,rights,q,false).items().getFirst();
        assertThat(legacy.status()).isEqualTo("SELF");
        assertThat(legacy.identities().getFirst().profile().displayId()).isEqualTo("待同步");
        db.update("UPDATE crm_wecom_identity SET external_userid='first',identity_scope='corp:app',avatar_url='https://wx.qlogo.cn/x' WHERE tenant_id=?",f.tenant);
        assertThat(read.read(user,rights,q,false).items().getFirst().identities().getFirst().profile().externalUserId()).isNull();
        var full=read.read(user,rights,detail,true).items().getFirst().identities().getFirst().profile();
        var capture=UUID.randomUUID();
        var ownership=db.queryForObject("SELECT current_ownership_id FROM crm_store_summary WHERE tenant_id=? AND store_id=?",String.class,f.tenant,store);
        db.update("""
                INSERT INTO crm_visit(id,tenant_id,store_id,ownership_id,salesperson_id,visited_at,accepted_at,checkin_accepted_at,
                checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,
                request_id,created_at,updated_at,created_by,updated_by,capture_ref,status_code)
                VALUES(?,?,?,?,'2',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),120,30,'GCJ02',0,'{}','TEST',?,
                UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'test','test',?,'IN_PROGRESS')
                """,local,f.tenant,store,ownership,UUID.randomUUID().toString(),capture.toString());
        var visit=new WecomScene.Visit(f.tenant,"actor","2",store,ownership,local,capture,b.expires());
        var grant=new WecomScene.Grant(b.scope(),1,1,hash("employee-account"),b.expires());
        var friend=new WecomScene.Lookup(new WecomScene.Call(visit,WecomScene.Action.FRIENDS,null,null,null,null,null,b.expires()),
                new WecomScene.Answer(grant,null,"OK",0,null,List.of(),null));
        assertThat(read.candidates(user,user,friend).rows().getFirst().identity()).isEqualTo(local);
        assertThatThrownBy(()->read.candidates(user,restricted,friend)).isInstanceOf(StateConflictException.class);
        var signal=new WecomScene.Signal(UUID.randomUUID(),hash(List.of("corp:app","first")),now.minusSeconds(10).getEpochSecond(),0,true);
        var scan=new WecomScene.Lookup(new WecomScene.Call(visit,WecomScene.Action.SCANS,null,null,null,null,null,b.expires()),
                new WecomScene.Answer(grant,null,"OK",0,null,List.of(signal),null));
        assertThat(read.candidates(user,user,scan).rows().getFirst().identity()).isNull();
        db.update("INSERT INTO crm_wecom_delta_receipt VALUES(?,?,?,?,0,?)",f.tenant,signal.event().toString(),b.scope(),UUID.randomUUID().toString(),"a".repeat(64));
        assertThat(read.candidates(user,user,scan).rows().getFirst().identity()).isEqualTo(local);
        db.update("DELETE FROM crm_visit WHERE tenant_id=? AND id=?",f.tenant,local);
        assertThatThrownBy(()->read.candidates(user,user,friend)).isInstanceOf(StateConflictException.class);
        assertThat(full.externalUserId()).isEqualTo("first");
        assertThat(full.avatarUrl()).isEqualTo("https://wx.qlogo.cn/x");
        assertThat(read.read(user,Map.of("status",user),detail,true).items().getFirst().identities()).isEmpty();
        var json=new tools.jackson.databind.ObjectMapper();
        var aad=json.writeValueAsString(List.of(f.tenant,b.scope(),hash(List.of("corp:app","first")),"2",now.minusSeconds(10).getEpochSecond()));
        var note=new WecomDelta.Notes("经理 13800000000","电话 １２３４",List.of("13800000000"),List.of(
                new WecomDelta.Tag("id","g","客户",1),new WecomDelta.Tag("abcSecretXYZa",null,null,null),
                new WecomDelta.Tag(null,null,"私有123",2)),1);
        db.update("""
                INSERT INTO crm_wecom_relation_detail SELECT tenant_id,identity_id,employee_id,added_at,'TEST',?
                FROM crm_wecom_relation WHERE tenant_id=?
                """,RecordEnvelope.seal(KEY,aad,json.writeValueAsBytes(note)),f.tenant);
        var permission=Map.of("status",user,"identity",user,"account",user,"notes",user);
        var info=read.read(user,permission,detail,true).items().getFirst().identities().getFirst();
        assertThat(info.profile().externalUserId()).isNull();
        var follow=info.followRows().getFirst();
        assertThat(follow.userid()).isEqualTo("employee-account");
        assertThat(follow.tags()).containsExactly("g · 客户","标签 ••••XYZa","私有•••");
        assertThat(follow.addWay()).isOne();
        var hidden=read.read(user,rights,detail,true).items().getFirst().identities().getFirst().followRows().getFirst();
        assertThat(hidden.addWay()).isNull();
        assertThat(hidden.tags()).isNull();
        assertThat(follow.remark()).startsWith("经理").doesNotContain("138");
        assertThat(follow.description()).doesNotContain("１","1");
        assertThat(follow.mobiles().getFirst()).doesNotContain("138");
        assertThat(read.read(user,rights,detail,true).items().getFirst().identities().getFirst()
                .followRows().getFirst().remark()).isNull();
        db.update("DELETE FROM crm_wecom_relation_detail WHERE tenant_id=?",f.tenant);
        assertThatThrownBy(()->read.renew(grant(1,false))).isInstanceOf(StateConflictException.class);
        read.renew(grant(2,true));
        assertThat(read.read(user,rights,q,false).items().getFirst().status()).isEqualTo("STALE");
        assertThatThrownBy(()->read.renew(b)).isInstanceOf(StateConflictException.class);
        read.renew(grant(3,false));
        db.update("UPDATE crm_wecom_relation SET employee_id='3' WHERE tenant_id=?",f.tenant);
        var colleague=read.read(user,rights,q,false).items().getFirst();
        assertThat(colleague.status()).isEqualTo("COLLEAGUE");
        assertThat(colleague.identities()).isEmpty();
        db.update("UPDATE crm_wecom_relation SET active=0,end_basis='SNAPSHOT_DELETE' WHERE tenant_id=?",f.tenant);
        assertThat(read.read(user,rights,q,false).items().getFirst().status()).isEqualTo("ENDED");
        var empty=f.inTx(()->contacts.create(writer,store,new Create(UUID.randomUUID().toString(),"新联系人","老板",false,null,null),now));
        assertThat(read.read(user,rights,new Query("MINE",store,List.of(empty.id()),List.of(),true),false)
                .items().getFirst().status()).isEqualTo("NONE");
        read.renew(grant(5,false));
        assertThat(read.read(user,rights,q,false).items().getFirst().status()).isEqualTo("STALE");
        db.update("UPDATE crm_wecom_relation SET employee_id='2',active=1,end_basis=NULL WHERE tenant_id=?",f.tenant);
        assertThat(read.read(user,rights,q,false).items().getFirst().status()).isEqualTo("SELF");
        db.update("UPDATE crm_wecom_read_head SET expires_ms=0 WHERE tenant_id=?",f.tenant);
        assertThat(read.read(user,rights,detail,true).items().getFirst().identities()).isEmpty();
        fence.receive(new Notice(f.tenant,b.scope(),1,true));
        assertThatThrownBy(()->read.renew(grant(6,false))).isInstanceOf(StateConflictException.class);
        assertThat(read.read(user,rights,q,false).items().getFirst().status()).isEqualTo("STALE");
        assertThat(db.queryForList("SELECT * FROM crm_wecom_read_employee WHERE tenant_id=?",f.tenant)).isEmpty();
        assertThat(db.queryForList("SELECT * FROM crm_wecom_read_audit WHERE tenant_id=?",f.tenant)).isNotEmpty();
    }
    private com.rigour.merchant.application.port.out.WecomCustomerStore.Access rights(String employee, boolean mine) {
        var page=f.national("crm:wecom-customer:read",employee);
        var base=f.national(mine?"crm:pool:private-read":"crm:store:manage",employee);
        return new com.rigour.merchant.application.port.out.WecomCustomerStore.Access(page,base,
                Map.of("identity",page,"status",page,"person",page,"copy",page,"notes",page));
    }

    private WecomCustomer.Query directoryQuery(boolean mine,String state,String keyword,int size){
        return new WecomCustomer.Query(mine?"MINE":"ALL",keyword,null,state,null,null,null,null,size);
    }

    @Test void directoryScopesCurrentAndHistoricFactsByEmployee(){
        var db=JdbcStorePoolStoreTest.jdbc;
        var b=grant(1,false);
        var fence=new JdbcWecomFence(db);
        var domains=Set.of(b.domain());
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("WECOM_DETAIL_KEK_TEST",KEY)
                .withProperty("WECOM_READ_ACCOUNT_KEY",KEY);
        var delta=new JdbcWecomDeltaStore(db,fence,env,"TEST",Optional.empty());
        var read=new JdbcWecomReadStore(db,delta,env,true,domains,domains,domains,domains);
        var customers=new JdbcWecomCustomerStore(db,read);
        var mine=rights("2",true);
        var all=rights("1",false);
        var q=directoryQuery(true,"ACTIVE",null,20);
        long at=System.currentTimeMillis();
        assertThat(customers.read(mine,q,null,null,at).total()).isNull();
        sync("2",1,customer("first","BASELINE"));
        sync("3",1,customer("first","BASELINE"));
        var local=rows("2").items().getFirst().id();
        fence.receive(new Notice(f.tenant,b.scope(),1,false));
        db.update("UPDATE crm_wecom_relation SET auth_scope=?,binding_revision=1 WHERE tenant_id=?",b.scope(),f.tenant);
        db.update("UPDATE crm_wecom_identity SET external_userid='first',identity_scope='corp:app',avatar_url='https://wx.qlogo.cn/x' WHERE tenant_id=?",f.tenant);
        var json=new tools.jackson.databind.ObjectMapper();
        var context=json.writeValueAsString(List.of(f.tenant,b.scope(),hash(List.of("corp:app","first")),"2",now.minusSeconds(10).getEpochSecond()));
        db.update("""
                INSERT INTO crm_wecom_relation_detail SELECT tenant_id,identity_id,employee_id,added_at,'TEST',?
                FROM crm_wecom_relation WHERE tenant_id=? AND employee_id='2'
                """,RecordEnvelope.seal(KEY,context,json.writeValueAsBytes(new WecomDelta.Notes("本人1234",null,null,null,202))),f.tenant);
        read.renew(b);
        var result=customers.read(mine,q,null,null,at);
        assertThat(result.total()).isEqualTo(1L);
        var row=result.items().getFirst();
        assertThat(row.linkState()).isEqualTo("UNBOUND");
        assertThat(row.myNoteSummary()).isEqualTo("本人••••");
        assertThat(row.profile().externalUserId()).isNull();
        assertThat(row.visibleFollowSummary()).hasSize(1);
        var detail=customers.read(mine,q,local,null,at).items().getFirst();
        assertThat(detail.profile().externalUserId()).isEqualTo("first");
        assertThat(detail.followRows()).hasSize(1);
        assertThat(detail.followRows().getFirst().fields().addWay()).isEqualTo(202);
        var both=directoryQuery(false,"ACTIVE",null,1);
        var page=customers.read(all,both,local,null,at);
        assertThat(page.total()).isEqualTo(1L);
        assertThat(page.follows()).isEqualTo(2L);
        assertThat(page.items().getFirst().myNoteSummary()).isNull();
        assertThat(page.next()).isNotNull();
        assertThat(customers.read(all,both,local,page.next(),at).items().getFirst().followRows()).hasSize(1);
        legacyPerson(f.hangzhou("crm:store:visit-write","2"),local,"门店联系人");
        db.update("UPDATE crm_store_ownership SET started_at=UTC_TIMESTAMP()-INTERVAL 1 HOUR,deadline_at=UTC_TIMESTAMP()+INTERVAL 2 HOUR WHERE tenant_id=?",f.tenant);
        db.update("UPDATE crm_store_summary SET deadline_at=UTC_TIMESTAMP()+INTERVAL 2 HOUR WHERE tenant_id=?",f.tenant);
        var linked=customers.read(mine,directoryQuery(true,"ACTIVE","星河",20),null,null,at);
        assertThat(linked.persons()).isEqualTo(1L);
        assertThat(linked.stores()).isEqualTo(1L);
        var admin=rights(null,false);
        var pub=f.create("330105","公海门店");
        db.update("""
                INSERT INTO crm_store_contact
                SELECT tenant_id,?,contact_id,role_name,0,'ACTIVE',1,NOW(),NOW(),'a','a'
                FROM crm_store_contact WHERE tenant_id=? AND store_id=?
                """,pub,f.tenant,store);
        db.update("UPDATE crm_store_ownership SET deadline_at=UTC_TIMESTAMP()-INTERVAL 1 HOUR WHERE tenant_id=?",f.tenant);
        var company=customers.read(admin,both,null,null,at);
        assertThat(company.items().getFirst().storeRefs()).extracting(WecomCustomer.Ref::ownershipState)
                .containsExactlyInAnyOrder("PRIVATE_EXPIRED","PUBLIC");
        assertThat(customers.read(mine,q,null,null,at).items().getFirst().storeRefs()).isEmpty();
        assertThat(customers.read(rights("3",true),q,null,null,at).items().getFirst().linkState()).isEqualTo("RESTRICTED");
        db.update("UPDATE crm_wecom_relation SET active=0,ended_at=observed_at,end_basis='SNAPSHOT_DELETE' WHERE tenant_id=? AND employee_id='2'",f.tenant);
        assertThat(customers.read(mine,q,null,null,at).total()).isEqualTo(0L);
        var history=customers.read(mine,directoryQuery(true,"ENDED",null,20),local,null,at).items().getFirst();
        assertThat(history.profile()).isNull();
        assertThat(history.contactRef()).isNull();
        assertThat(history.followRows().getFirst().fields()).isNull();
        assertThat(customers.read(all,both,null,null,at).total()).isEqualTo(1L);
        db.update("UPDATE crm_wecom_relation SET end_basis='NEW_FOLLOW_INTERVAL' WHERE tenant_id=? AND active=0",f.tenant);
        assertThat(customers.read(mine,directoryQuery(true,"ENDED",null,20),local,null,at).items()).isEmpty();
        read.renew(grant(2,true));
        assertThat(customers.read(mine,q,null,null,at).total()).isNull();
        assertThatThrownBy(()->customers.recheck(f.tenant,result.batches())).isInstanceOf(StateConflictException.class);
        db.update("UPDATE crm_wecom_read_head SET expires_ms=1 WHERE tenant_id=?",f.tenant);
        assertThat(customers.read(mine,q,null,null,at).status()).isEqualTo("STALE");
    }
    @Test void customerDirectoryPagesByIdentityAcrossChunksAndRejectsCrossTenantAndUnknownDomains(){
        var db=JdbcStorePoolStoreTest.jdbc;
        var fence=new JdbcWecomFence(db);
        var b=grant(1,false);
        var domains=Set.of(b.domain());
        var env=new org.springframework.mock.env.MockEnvironment();
        var delta=new JdbcWecomDeltaStore(db,fence,env,"TEST",Optional.empty());
        var read=new JdbcWecomReadStore(db,delta,env,true,domains,domains,Set.of(),Set.of());
        var customers=new JdbcWecomCustomerStore(db,read);
        var a=rights("2",true);
        fence.receive(new Notice(f.tenant,b.scope(),1,false));
        var q=directoryQuery(true,"ACTIVE",null,50);
        read.renew(b);
        assertThat(customers.read(a,q,null,null,System.currentTimeMillis()).total()).isEqualTo(0L);
        db.update("""
                INSERT INTO crm_wecom_identity(id,tenant_id,identity_key,display_name,created_at,identity_scope)
                WITH RECURSIVE n AS (SELECT 1 i UNION ALL SELECT i+1 FROM n WHERE i<1000)
                SELECT 90000000+i,?,SHA2(i,256),CONCAT('客户',i),UTC_TIMESTAMP(),'corp:app' FROM n
                """,f.tenant);
        db.update("""
                INSERT INTO crm_wecom_relation(tenant_id,identity_id,scope_key,employee_id,employee_name,added_at,active,acquisition,
                    observed_at,auth_scope,binding_revision)
                SELECT tenant_id,id,?,'2','员工甲',UTC_TIMESTAMP(),1,0,UTC_TIMESTAMP(),?,1
                FROM crm_wecom_identity WHERE tenant_id=?
                """,JdbcWecomDeltaStore.hash("corp:app"),b.scope(),f.tenant);
        var plan=db.queryForObject("""
                EXPLAIN ANALYZE SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND id>? ORDER BY id LIMIT 400
                """,String.class,f.tenant,0L);
        System.out.println("CUSTOMER PLAN "+plan);
        var first=customers.read(a,q,null,null,System.currentTimeMillis());
        var second=customers.read(a,q,null,first.next(),System.currentTimeMillis());
        assertThat(first.total()).isEqualTo(1000L);
        assertThat(first.revision()).isEqualTo(second.revision());
        assertThat(first.items()).hasSize(50);
        assertThat(second.items()).hasSize(50);
        assertThat(first.items()).extracting(WecomCustomer.Row::identityId)
                .doesNotContainAnyElementsOf(second.items().stream().map(WecomCustomer.Row::identityId).toList());
        var byPage=customers.read(a,new WecomCustomer.Query("MINE",null,null,"ACTIVE",null,null,null,null,50,2),
                null,null,System.currentTimeMillis());
        assertThat(byPage.items()).isEqualTo(second.items());
        assertThat(byPage.next()).isEqualTo(second.next());
        var last=customers.read(a,new WecomCustomer.Query("MINE",null,null,"ACTIVE",null,null,null,null,200,5),
                null,null,System.currentTimeMillis());
        assertThat(last.total()).isEqualTo(1000L);
        assertThat(last.items()).hasSize(200);
        assertThat(last.items().getFirst().identityId()).isEqualTo("90000200");
        assertThat(last.items().getLast().identityId()).isEqualTo("90000001");
        assertThat(last.next()).isNull();
        var pastEnd=customers.read(a,new WecomCustomer.Query("MINE",null,null,"ACTIVE",null,null,null,null,200,Integer.MAX_VALUE),
                null,null,System.currentTimeMillis());
        assertThat(pastEnd.total()).isEqualTo(1000L);
        assertThat(pastEnd.items()).isEmpty();
        assertThat(pastEnd.next()).isNull();
        assertThat(first.items().getFirst().profile().displayId()).isEqualTo("待同步");
        var otherTenant=new JdbcStorePoolStoreTest();otherTenant.tenant();
        var scope=otherTenant.national("crm:wecom-customer:read","2");
        var other=new com.rigour.merchant.application.port.out.WecomCustomerStore.Access(scope,scope,a.rights());
        assertThat(customers.read(other,q,"90000001",null,System.currentTimeMillis()).items()).isEmpty();
        db.update("UPDATE crm_wecom_identity SET identity_scope='other' WHERE tenant_id=? AND id=90000001",f.tenant);
        assertThat(customers.read(a,q,"90000001",null,System.currentTimeMillis()).items()).isEmpty();
        var partial=customers.read(a,new WecomCustomer.Query("MINE",null,null,"ACTIVE",null,null,null,null,200,2),
                null,null,System.currentTimeMillis());
        assertThat(partial.total()).isNull();
        assertThat(partial.items()).hasSize(200);
        assertThat(partial.next()).isNotNull();
        var mismatch=new WecomCustomer.Query("ALL",null,null,"ACTIVE","3",null,null,null,20);
        assertThat(customers.read(rights("1",false),mismatch,null,null,System.currentTimeMillis()).items()).isEmpty();
    }

    @Test void regionalReachUnionsAtEachLevelAndSuppressesIncompleteTotals() {
        var db=JdbcStorePoolStoreTest.jdbc;
        var b=grant(1,false);
        var fence=new JdbcWecomFence(db);
        var read=new JdbcWecomReadStore(db,null,null,true,Set.of(b.domain()),Set.of(),Set.of(),Set.of());
        var query=new JdbcRegionalReachQuery(db,read);
        var roster=new HashMap<String,Seller>();
        assertThatThrownBy(()->query.counts(f.tenant,null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->query.counts(f.tenant,new Request(null,null,now))).isInstanceOf(IllegalArgumentException.class);
        var xa=new Seller("E2","610100",0,List.of("P","A"));
        roster.put("2",xa);
        roster.put("3",new Seller("E3","610100",0,List.of("P","B")));
        var start=now.minusSeconds(10);
        var request=new Request(roster,start,now.plusSeconds(1));
        sync("2",1,customer("a","BASELINE"),customer("b","BASELINE"),new CustomerFact("left","示例",start.minusSeconds(1),"BASELINE"));
        sync("2",2,customer("a","BASELINE"),customer("b","BASELINE"));
        sync("3",1,customer("b","BASELINE"),customer("c","BASELINE"));
        fence.receive(new Notice(f.tenant,b.scope(),1,false));
        db.update("UPDATE crm_wecom_relation SET auth_scope=?,binding_revision=1 WHERE tenant_id=?",b.scope(),f.tenant);
        db.update("UPDATE crm_wecom_identity SET identity_scope='corp:app' WHERE tenant_id=?",f.tenant);
        assertThat(query.counts(f.tenant,request).national()).isNull();
        read.renew(b);
        var result=query.counts(f.tenant,request);
        assertThat(result.stores().unlinkedCustomers()).isEqualTo(3);
        assertThat(result.stores().national()).isZero();
        var access=f.hangzhou("crm:store:visit-write","2");
        var contact=f.inTx(()->contacts.create(access,store,new Create(UUID.randomUUID().toString(),"测试老板","老板",true,null,null),now));
        db.update("UPDATE crm_wecom_identity SET contact_id=? WHERE tenant_id=?",contact.id(),f.tenant);
        // 上期已结束的首次建联仍有效，同店本期新加多名联系人不重复计店。
        var repeat=query.counts(f.tenant,request);
        assertThat(repeat.stores().national()).isZero();
        assertThat(repeat.stores().unlinkedCustomers()).isZero();
        assertThat(repeat.national()).isEqualTo(3);
        assertThat(query.counts(f.tenant,new Request(roster,null,start)).stores().national()).isOne();
        assertThat(query.counts(f.tenant,new Request(roster,null,now)).stores().national()).isOne();
        db.update("UPDATE crm_wecom_identity SET contact_id=NULL WHERE tenant_id=? AND id IN (SELECT identity_id FROM crm_wecom_relation WHERE tenant_id=? AND added_at<?)",f.tenant,f.tenant,java.sql.Timestamp.from(start));
        result=query.counts(f.tenant,request);
        assertThat(result.stores().sales()).containsEntry("2",1).containsEntry("3",0);
        assertThat(result.stores().cities()).containsEntry("610100",1);
        assertThat(result.stores().departments()).containsEntry("P",1);
        assertThat(result.stores().national()).isOne();
        assertThat(result.stores().unlinkedCustomers()).isZero();
        var another=f.create("330105","星海门店");
        db.update("""
                INSERT INTO crm_store_contact
                SELECT tenant_id,?,contact_id,role_name,0,'ACTIVE',1,NOW(),NOW(),'a','a'
                FROM crm_store_contact WHERE tenant_id=? AND store_id=?
                """,another,f.tenant,store);
        assertThat(query.counts(f.tenant,request).stores().national()).isEqualTo(2);
        assertThat(result.sales()).containsEntry("2",2).containsEntry("3",2);
        assertThat(result.cities()).containsEntry("610100",3);
        assertThat(result.departments()).containsEntry("P",3).containsEntry("A",2).containsEntry("B",2);
        assertThat(query.counts(f.tenant,new Request(roster,null,start)).national()).isEqualTo(1);
        assertThat(query.counts(f.tenant,new Request(roster,null,now)).national()).isEqualTo(4);
        assertThat(query.counts(f.tenant,new Request(roster,now,now.plusSeconds(5))).national()).isZero();
        // 西安战区直属销售与西安一队共享客户，空编部门不在 CRM 请求中，不影响全国结果。
        roster.put("2",new Seller("E2","610100",0,List.of("西安战区")));
        roster.put("3",new Seller("E3","610100",0,List.of("西安一队","西安战区")));
        var team=query.counts(f.tenant,request);
        assertThat(team.departments()).containsEntry("西安战区",3).containsEntry("西安一队",2).doesNotContainKey("空编");
        assertThat(team.national()).isEqualTo(3);
        roster.put("2",xa);
        roster.put("3",new Seller("E3","620100",0,List.of("P","B")));
        assertThat(query.counts(f.tenant,request).groups()).containsEntry(0,3);
        roster.put("3",new Seller("E3","620100",1,List.of("C")));
        result=query.counts(f.tenant,request);
        assertThat(result.stores().groups()).containsEntry(0,2).containsEntry(1,0);
        assertThat(result.stores().firstOnly()).isTrue();
        // 首次销售退出当前统计范围，后续销售也不能把老店重新计为首次。
        var remaining=query.counts(f.tenant,new Request(Map.of("3",roster.get("3")),start,now));
        assertThat(remaining.national()).isEqualTo(2);
        assertThat(remaining.stores().national()).isZero();
        assertThat(result.stores().national()).isEqualTo(2);
        assertThat(result.groups()).containsEntry(0,2).containsEntry(1,2);
        assertThat(result.national()).isEqualTo(3);
        assertThat(query.counts(UUID.randomUUID().toString(),request).sales()).isEmpty();
        roster.put("4",new Seller("E4","610100",0,List.of("P","A")));
        result=query.counts(f.tenant,request);
        assertThat(result.national()).isNull();
        assertThat(result.stores().national()).isNull();
        assertThat(result.stores().groups()).doesNotContainKey(0);
        assertThat(result.cities()).doesNotContainKey("610100");
        assertThat(result.groups()).doesNotContainKey(0).containsEntry(1,2);
        roster.remove("4");
        db.update("UPDATE crm_wecom_relation SET binding_revision=2 WHERE tenant_id=? AND employee_id='2'",f.tenant);
        // 错误绑定不能抢占健康销售的首次归属，起点前的异常也不能被日期条件掩盖。
        var rejected=query.counts(f.tenant,request);
        assertThat(rejected.national()).isNull();
        assertThat(rejected.stores().groups()).doesNotContainKey(0).containsEntry(1,2);
        db.update("UPDATE crm_wecom_relation SET binding_revision=1 WHERE tenant_id=? AND employee_id='2' AND added_at>=?",f.tenant,java.sql.Timestamp.from(start));
        var historicalConflict=query.counts(f.tenant,request);
        assertThat(historicalConflict.national()).isNull();
        assertThat(historicalConflict.stores().groups()).doesNotContainKey(0).containsEntry(1,2);
        read.renew(grant(2,true));
        assertThat(query.counts(f.tenant,request).groups()).isEmpty();
    }
}
