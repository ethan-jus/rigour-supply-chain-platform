package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.api.v1.model.StoreContactModels.*;
import com.rigour.merchant.api.v1.model.StoreModels.Release;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Instant;
import com.rigour.merchant.api.StoreContactController;
import com.rigour.merchant.application.service.StoreContactService;
import com.rigour.merchant.application.service.StorePoolService;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.rigour.merchant.application.port.out.StoreReferenceClient;
import com.rigour.settings.api.v1.model.DictItemView;
import com.rigour.settings.api.v1.model.DictView;
import com.rigour.settings.api.v1.model.EffectiveDictView;
import com.rigour.shared.core.exception.RequestValidationException;
import static org.mockito.Mockito.*;
import java.util.concurrent.*;
import static com.rigour.merchant.application.service.ContactRoles.text;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import java.util.*;
import org.junit.jupiter.api.*;

class JdbcStoreContactStoreTest {
    static JdbcStoreContactStore contacts;
    JdbcStorePoolStoreTest fixture;
    String store;
    @BeforeAll static void setup(){JdbcStorePoolStoreTest.setup();contacts=new JdbcStoreContactStore(JdbcStorePoolStoreTest.jdbc,JdbcStorePoolStoreTest.store);}
    @AfterAll static void stop(){JdbcStorePoolStoreTest.stopContainer();}
    @BeforeEach void init(){fixture=new JdbcStorePoolStoreTest();fixture.tenant();store=fixture.create("330105","联系人联调门店");fixture.claim(store,fixture.hangzhou("crm:pool:claim","2"));}
    Create create(String name,boolean primary){return new Create(UUID.randomUUID().toString(),name,"店长",primary,"13800000000","测试昵称");}
    Contact add(String name,boolean primary){return fixture.inTx(()->contacts.create(fixture.hangzhou("crm:store:visit-write","2"),store,create(name,primary),Instant.now()));}
    private void enableRoles() {
        setField(contacts,"readRoles",true);
        setField(contacts,"writeRoles",true);
    }
    @AfterEach void resetOptions() {
        setField(contacts,"readRoles",false);
        setField(contacts,"writeRoles",false);
        setField(contacts,"reference",null);
    }
    private Contact update(Contact p,String head,List<Role> roles,String status) {
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var cmd = new Update(UUID.randomUUID().toString(),p.revision(),p.personRevision(),p.name(),head,
                p.primary() && "ACTIVE".equals(status),status,"核实",roles);
        return fixture.inTx(() -> contacts.update(s,store,p.id(),cmd,Instant.now()));
    }

    private StoreReferenceClient dictionary() {
        var reference = mock(StoreReferenceClient.class);
        setField(contacts,"reference",reference);
        String code = "STORE_CONTACT_ROLE";
        var dict = new DictView(1L,code,"角色","CRM",null,1);
        when(reference.dictionaries(fixture.tenant,List.of(code))).thenReturn(List.of(new EffectiveDictView(dict,List.of(
                new DictItemView(1L,code,1,null,"OWNER","老板",null,1,1),
                new DictItemView(2L,code,1,null,"MANAGER","店长",null,2,1),
                new DictItemView(3L,code,1,null,"OLD","停用项",null,3,1,false)))));
        return reference;
    }

    @Test void singleDictionaryRoleUsesExistingHttpArrayContractWithBothFlagsOff() throws Exception {
        var refs=dictionary();
        when(refs.access(anyString())).thenAnswer(i->fixture.national(i.getArgument(0),"2").access());
        when(refs.divisions()).thenReturn(JdbcStorePoolStoreTest.CATALOG);
        var pools=new StorePoolService(refs,null,JdbcStorePoolStoreTest.store,null,null,null);
        assertThat(pools.context("ALL").contactMultiRole()).isFalse();
        var service=new StoreContactService(pools,contacts,java.time.Clock.systemUTC());
        var mvc=MockMvcBuilders.standaloneSetup(new StoreContactController(service)).build();
        var json=new tools.jackson.databind.ObjectMapper();
        var owner=new Role("D_OWNER","老板");
        var manager=new Role("D_MANAGER","店长");
        var base="/api/v1/crm/stores/{store}/contacts";
        var create=new Create(key(),"何女士","老板",false,null,null,List.of(owner));
        var other=fixture.create("330105","关联门店");
        fixture.claim(other,fixture.hangzhou("crm:pool:claim","2"));
        fixture.inTx(()->{
            try {
                var response=mvc.perform(post(base,store).contentType("application/json").content(json.writeValueAsBytes(create)))
                        .andExpect(status().isOk()).andReturn().getResponse();
                var id=json.readTree(response.getContentAsByteArray()).get("data").get("id").asString();
                var update=new Update(key(),1,1,"何女士","店长",false,"ACTIVE","核实",List.of(manager));
                mvc.perform(put(base+"/{id}",store,id).contentType("application/json").content(json.writeValueAsBytes(update)))
                        .andExpect(status().isOk());
                var link=new Link(key(),store,id,"老板",true,"负责分店",List.of(owner));
                mvc.perform(post(base+"/link",other).contentType("application/json").content(json.writeValueAsBytes(link)))
                        .andExpect(status().isOk());
                var list=mvc.perform(get(base,store)).andExpect(status().isOk()).andReturn().getResponse();
                var data=json.readTree(list.getContentAsByteArray()).get("data");
                assertThat(data.isArray()).isTrue();
                assertThat(data.get(0).get("role").asString()).isEqualTo("店长");
                assertThat(data.get(0).get("roles").get(0).get("code").asString()).isEqualTo("D_MANAGER");
                return null;
            } catch(Exception e) {throw new AssertionError(e);}
        });
    }

    @Test void dictionaryWritesUseTenantCatalogAndRollBackRejectedChanges() {
        var reference=dictionary();
        var owner = new Role("D_OWNER","老板");
        var manager = new Role("D_MANAGER","店长");
        var blocked = new Role("D_OLD","停用项");
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var create = new Create(UUID.randomUUID().toString(),"小王","老板",true,null,null,List.of(owner));
        var first = fixture.inTx(() -> contacts.create(s,store,create,Instant.now()));
        assertThat(first.roles()).containsExactly(owner);
        assertThat(contacts.list(s,store)).containsExactly(first);
        assertThatThrownBy(() -> update(first,"店长",List.of(manager,owner),"ACTIVE"))
                .isInstanceOf(StateConflictException.class);
        assertThatThrownBy(() -> update(first,"停用项",List.of(blocked),"ACTIVE"))
                .isInstanceOf(RequestValidationException.class);
        var single=update(first,"店长",List.of(manager),"ACTIVE");
        assertThat(single.roles()).containsExactly(manager);
        assertThat(contacts.list(s,store)).containsExactly(single);
        assertThat(fixture.inTx(() -> contacts.create(s,store,create,Instant.now()))).isEqualTo(first);
        var other=fixture.create("330105","第二门店");
        fixture.claim(other,fixture.hangzhou("crm:pool:claim","2"));
        var link=new Link(key(),store,first.id(),"老板",true,"本人确认",List.of(owner));
        var linked=fixture.inTx(() -> contacts.link(s,other,link,Instant.now()));
        assertThat(linked.roles()).containsExactly(owner);
        assertThat(fixture.inTx(() -> contacts.link(s,other,link,Instant.now()))).isEqualTo(linked);
        assertThat(update(single,"店长",null,"ACTIVE").roles()).containsExactly(manager);
        enableRoles();
        var changed = update(contacts.list(s,store).getFirst(),"店长",List.of(manager,owner),"ACTIVE");
        for (var bad : List.of(blocked,new Role("D_UNKNOWN","伪造"))) {
            assertThatThrownBy(() -> update(changed,bad.name(),List.of(bad),"ACTIVE"))
                    .isInstanceOf(RequestValidationException.class);
        }
        assertThat(fixture.jdbc.queryForList("""
                SELECT role_code FROM crm_store_contact_role
                WHERE tenant_id=? AND store_id=? AND contact_id=? ORDER BY sort_order
                """,String.class,fixture.tenant,store,first.id())).containsExactly("D_MANAGER","D_OWNER");
        assertThat(contacts.list(s,store)).containsExactly(changed);
        assertThat(contacts.changes(s,store,first.id())).hasSize(4);
        clearInvocations(reference);
        assertThat(fixture.inTx(() -> contacts.create(s,store,create,Instant.now()))).isEqualTo(first);
        assertThat(update(changed,"店长",changed.roles(),"ACTIVE").roles()).containsExactly(manager,owner);
        verifyNoInteractions(reference);
        setField(contacts,"writeRoles",false);
        var multi=contacts.list(s,store).getFirst();
        assertThatThrownBy(() -> update(multi,"店长",List.of(manager),"ACTIVE"))
                .isInstanceOf(StateConflictException.class);
        assertThat(contacts.list(s,store).getFirst().roles()).containsExactly(manager,owner);
    }

    @Test void legacyReplayReadsTheOriginalJsonAndDoesNotReplaceOtherRoles() {
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var cmd = new Create("fixed-request-0001","甲","店长",true,null,null);
        var original = fixture.inTx(() -> contacts.create(s,store,cmd,Instant.now()));
        assertThat(fixture.jdbc.queryForObject("SELECT after_data FROM crm_contact_change WHERE tenant_id=?",String.class,fixture.tenant))
                .doesNotContain("roles");
        enableRoles();
        var roles = List.of(text("店长"),text("采购"));
        var first = update(original,"店长",roles,"ACTIVE");
        var replay = fixture.inTx(() -> contacts.create(s,store,cmd,Instant.now()));
        assertThat(replay.roles()).containsExactly(text("店长"));
        assertThat(replay.revision()).isEqualTo(original.revision());
        var kept = update(first,"店长",null,"ACTIVE");
        assertThat(kept.roles()).isEqualTo(roles);
        assertThatThrownBy(() -> update(kept,"老板",null,"ACTIVE")).isInstanceOf(StateConflictException.class);
        assertThat(contacts.changes(s,store,kept.id())).hasSize(3);
        var swapped = update(kept,"采购",roles.reversed(),"ACTIVE");
        assertThat(swapped.roles()).isEqualTo(roles.reversed());
        assertThat(swapped.revision()).isEqualTo(kept.revision()+1);
        assertThat(swapped.primary()).isTrue();
        var left = update(swapped,"采购",null,"LEFT");
        assertThat(left.roles()).isEqualTo(swapped.roles());
        assertThat(left.primary()).isFalse();
        assertThat(update(left,"采购",null,"ACTIVE").roles()).containsExactly(text("采购"));
    }

    @Test void sameCommandAndOrderReplayButDifferentRolesConflictAndRollbackKeepsBothTables() {
        enableRoles();
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var roles = List.of(text("老板"),text("采购"));
        var c = new Create(UUID.randomUUID().toString(),"甲","老板",true,null,null,roles);
        var p = fixture.inTx(() -> contacts.create(s,store,c,Instant.now()));
        assertThat(fixture.inTx(() -> contacts.create(s,store,c,Instant.now()))).isEqualTo(p);
        var other = new Create(c.requestId(),"甲","老板",true,null,null,List.of(text("老板")));
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.create(s,store,other,Instant.now())))
                .isInstanceOf(StateConflictException.class);
        assertThatThrownBy(() -> fixture.inTx(() -> {
            update(p,"采购",roles.reversed(),"ACTIVE");
            throw new IllegalStateException("abort");
        })).hasMessage("abort");
        setField(contacts,"writeRoles",false);
        assertThatThrownBy(() -> update(p,"老板",List.of(text("老板")),"ACTIVE")).isInstanceOf(StateConflictException.class);
        assertThat(contacts.list(s,store)).containsExactly(p);
        assertThat(contacts.changes(s,store,p.id())).hasSize(1);
        assertThat(fixture.inTx(() -> contacts.create(s,store,c,Instant.now()))).isEqualTo(p);
    }

    @Test void batchWaitsForAnEditorAndSkipsTheirCommittedRoles() throws Exception {
        enableRoles();
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var p = add("甲",true);
        var roles = List.of(text("店长"),text("采购"));
        fixture.jdbc.update("DELETE FROM crm_store_contact_role WHERE tenant_id=?",fixture.tenant);
        var acquired = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writer = pool.submit(() -> fixture.inTx(() -> {
                var changed = update(p,"店长",roles,"ACTIVE");
                acquired.countDown();
                try { assertThat(started.await(5,TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException ex) { throw new IllegalStateException(ex); }
                return changed;
            }));
            assertThat(acquired.await(5,TimeUnit.SECONDS)).isTrue();
            var batch = pool.submit(() -> {
                try (var conn = fixture.jdbc.getDataSource().getConnection(); var stmt = conn.prepareStatement(
                        "SET @tenant=?, @after_store=0, @after_contact=0, @repair_seed=1")) {
                    stmt.setString(1, fixture.tenant);
                    stmt.execute();
                    started.countDown();
                    org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(conn,
                            new org.springframework.core.io.ClassPathResource("db/maintenance/contact_roles_batch.sql"));
                }
                return true;
            });
            assertThat(batch.get(15,TimeUnit.SECONDS)).isTrue();
            assertThat(contacts.list(s,store)).containsExactly(writer.get(15,TimeUnit.SECONDS));
            assertThat(contacts.list(s,store).getFirst().roles()).isEqualTo(roles);
        }
    }

    @Test void racingEditorsShareOneRevisionAndExpiryBlocksFurtherWrites() throws Exception {
        enableRoles();
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var p = add("甲",true);
        var gate = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var results = new ArrayList<Future<Boolean>>();
            for (String name : List.of("采购","老板")) {
                results.add(executor.submit(() -> {
                    gate.await(5,TimeUnit.SECONDS);
                    try { update(p,name,List.of(text(name),text("店长")),"ACTIVE"); return true; }
                    catch (StateConflictException expected) { return false; }
                }));
            }
            assertThat(List.of(results.getFirst().get(15,TimeUnit.SECONDS),results.getLast().get(15,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true,false);
        }
        var row = contacts.list(s,store).getFirst();
        assertThat(row.roles()).hasSize(2);
        assertThat(row.revision()).isEqualTo(p.revision()+1);
        fixture.jdbc.update("UPDATE crm_store_summary SET deadline_at=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 HOUR) WHERE tenant_id=? AND store_id=?",fixture.tenant,store);
        assertThatThrownBy(() -> update(row,row.role(),null,"ACTIVE")).isInstanceOf(StateConflictException.class);
    }

    private String key() { return UUID.randomUUID().toString(); }

    @Test void emailReplayRestoreStatusAndActiveAccess() {
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var create = new Create(key(),"甲","老板",false,null,null,null,"A@example.com");
        var p = fixture.inTx(() -> contacts.create(s,store,create,Instant.now()));
        assertThat(p.methods()).hasSize(1);
        var m = p.methods().getFirst();
        assertThat(m.status()).isEqualTo("PENDING");
        var different = new Create(create.requestId(),"甲","老板",false,null,null,null,"B@example.com");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.create(s,store,different,Instant.now()))).isInstanceOf(StateConflictException.class);
        var same = new AddMethod(key(),"EMAIL","a@example.com","采集");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.addMethod(s,store,p.id(),same,Instant.now()))).hasMessageContaining("已存在");
        var verify = new VerifyMethod(key(),1,"VERIFIED","PHONE_CALL","电话");
        var invalid = new VerifyMethod(key(),1,"INVALID","PHONE_CALL","失效");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.verifyMethod(s,store,p.id(),m.id(),verify,Instant.now(),true))).hasMessageContaining("邮箱不支持");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.verifyMethod(s,store,p.id(),m.id(),invalid,Instant.now(),false))).hasMessageContaining("暂未开放");
        var saved = fixture.inTx(() -> contacts.verifyMethod(s,store,p.id(),m.id(),invalid,Instant.now(),true));
        assertThat(saved.methods().getFirst()).isEqualTo(new Method(m.id(),"EMAIL",m.value(),"INVALID",null,null,null,2));
        var restored = fixture.inTx(() -> contacts.addMethod(s,store,p.id(),same,Instant.now()));
        assertThat(restored.methods()).containsExactly(new Method(m.id(),"EMAIL",m.value(),"PENDING",null,null,null,3));
        assertThat(fixture.inTx(() -> contacts.addMethod(s,store,p.id(),same,Instant.now()))).isEqualTo(restored);
        assertThat(contacts.changes(s,store,p.id())).hasSize(3);
        var stale = new VerifyMethod(key(),2,"INVALID",null,"旧版本");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.verifyMethod(s,store,p.id(),m.id(),stale,Instant.now(),true))).hasMessageContaining("已变化");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.addMethod(fixture.hangzhou("crm:store:visit-write","3"),
                store,p.id(),same,Instant.now()))).isInstanceOf(AuthorizationDeniedException.class);
        var other = add("乙",false);
        assertThat(fixture.inTx(() -> contacts.addMethod(s,store,other.id(),new AddMethod(key(),"EMAIL",m.value(),"共享"),Instant.now())).id()).isNotEqualTo(p.id());
        update(p,"老板",null,"LEFT");
        assertThatThrownBy(() -> fixture.inTx(() -> contacts.addMethod(s,store,p.id(),same,Instant.now()))).hasMessageContaining("已离职");
        assertThat(fixture.inTx(() -> contacts.create(s,store,create,Instant.now())).methods()).isEmpty();
    }

    @Test void concurrentCrossStoreEmailAndRollback() throws Exception {
        var s = fixture.hangzhou("crm:store:visit-write","2");
        var p = add("甲",false);
        String other=fixture.create("330105","第二门店");
        fixture.claim(other,fixture.hangzhou("crm:pool:claim","2"));
        fixture.inTx(() -> contacts.link(s,other,new Link(key(),store,p.id(),"老板",false,"核实"),Instant.now()));
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = new ArrayList<Future<Boolean>>();
            for (var id : List.of(store,other)) results.add(pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                var cmd = new AddMethod(key(),"EMAIL",id.equals(store)?"A@example.com":"a@example.com","采集");
                try { fixture.inTx(() -> contacts.addMethod(s,id,p.id(),cmd,Instant.now())); return true; }
                catch (StateConflictException ex) { assertThat(ex.getMessage()).contains("已存在"); return false; }
            }));
            assertThat(List.of(results.getFirst().get(15,TimeUnit.SECONDS),results.getLast().get(15,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true,false);
        }
        var rollback = new Create(key(),"乙","老板",false,null,null,null,"other@example.com");
        assertThatThrownBy(() -> fixture.inTx(() -> {
            contacts.create(s,store,rollback,Instant.now());
            throw new IllegalStateException("rollback");
        })).hasMessageContaining("rollback");
        for (String id : List.of(store,other)) {
            var rows = contacts.list(s,id);
            assertThat(rows).hasSize(1);
            assertThat(rows.getFirst().methods()).filteredOn(m -> "EMAIL".equals(m.type())).hasSize(1);
        }
    }

    @Test void contactChangesAdvanceQueryVersionOnlyOnCommit() {
        var versions=new com.rigour.merchant.infrastructure.cache.JdbcCacheVersions(fixture.jdbc);
        var cache=new com.rigour.shared.cache.QueryCache(null,versions,()->null,()->true,null,"test",0,1);
        org.springframework.test.util.ReflectionTestUtils.setField(contacts,"queryCache",cache);
        long before=versions.current(fixture.tenant);
        try {
            add("缓存失效",true);assertThat(versions.current(fixture.tenant)).isEqualTo(before+1);
            assertThatThrownBy(()->fixture.inTx(()->{add("回滚",false);throw new IllegalStateException("rollback");})).isInstanceOf(IllegalStateException.class);
            assertThat(versions.current(fixture.tenant)).isEqualTo(before+1);
        } finally {org.springframework.test.util.ReflectionTestUtils.setField(contacts,"queryCache",com.rigour.shared.cache.QueryCache.disabled());}
    }
    @Test void twoPeopleSharePhoneWithoutMergeAndOnlyOnePrimary(){
        var first=add("前台小李",true);var second=add("王店长",true);
        var rows=contacts.list(fixture.hangzhou("crm:pool:private-read","2"),store);
        assertThat(rows).hasSize(2);assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(rows.stream().filter(Contact::primary)).extracting(Contact::id).containsExactly(second.id());
        assertThat(rows).allSatisfy(c->assertThat(c.methods()).allMatch(m->"PENDING".equals(m.status())));
        assertThat(fixture.jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,fixture.tenant)).isEqualTo(1);
    }
    @Test void retriesDoNotDuplicateAndChangingBodyWithSameKeyConflicts(){
        var c=create("王店长",false);var s=fixture.hangzhou("crm:store:visit-write","2");
        var first=fixture.inTx(()->contacts.create(s,store,c,Instant.now()));
        assertThat(fixture.inTx(()->contacts.create(s,store,c,Instant.now()))).isEqualTo(first);
        assertThatThrownBy(()->fixture.inTx(()->contacts.create(s,store,new Create(c.requestId(),"其他人",c.role(),false,c.phone(),null),Instant.now()))).isInstanceOf(StateConflictException.class);
        assertThat(contacts.list(s,store)).hasSize(1);assertThat(contacts.changes(s,store,first.id())).hasSize(1);
    }
    @Test void addingAndVerifyingPhoneDoesNotChangeProtectionAndNicknameCannotVerify(){
        var s=fixture.hangzhou("crm:store:visit-write","2");var before=fixture.store.detail(s,store);var p=add("王店长",true);
        var added=fixture.inTx(()->contacts.addMethod(s,store,p.id(),new AddMethod(UUID.randomUUID().toString(),"PHONE","057188888888","后续取得座机"),Instant.now()));
        var phone=added.methods().stream().filter(m->m.value().startsWith("0571")).findFirst().orElseThrow();
        var verified=fixture.inTx(()->contacts.verifyMethod(s,store,p.id(),phone.id(),new VerifyMethod(UUID.randomUUID().toString(),phone.revision(),"VERIFIED","PHONE_CALL","已拨通并确认本人"),Instant.now()));
        assertThat(verified.methods()).anySatisfy(m->{assertThat(m.id()).isEqualTo(phone.id());assertThat(m.status()).isEqualTo("VERIFIED");assertThat(m.verifiedBy()).isEqualTo("account-2");assertThat(m.verifiedAt()).isNotNull();});
        var hint=p.methods().stream().filter(m->m.type().equals("WECHAT_HINT")).findFirst().orElseThrow();
        assertThatThrownBy(()->fixture.inTx(()->contacts.verifyMethod(s,store,p.id(),hint.id(),new VerifyMethod(UUID.randomUUID().toString(),1,"VERIFIED","ON_SITE","昵称不是建联证据"),Instant.now()))).isInstanceOf(StateConflictException.class);
        var after=fixture.store.detail(s,store);assertThat(after.deadlineAt()).isEqualTo(before.deadlineAt());assertThat(after.currentOwnershipId()).isEqualTo(before.currentOwnershipId());
        assertThat(contacts.list(s,store)).hasSize(1);
    }
    @Test void samePersonCanBeExplicitlyLinkedToTwoStoresAndLeavingOneDoesNotInvalidatePhone(){
        var s=fixture.hangzhou("crm:store:visit-write","2");var p=add("王老板",true);String other=fixture.create("330105","第二门店");fixture.claim(other,fixture.hangzhou("crm:pool:claim","2"));
        var linked=fixture.inTx(()->contacts.link(s,other,new Link(UUID.randomUUID().toString(),store,p.id(),"老板",true,"本人确认负责两家门店"),Instant.now()));
        assertThat(linked.id()).isEqualTo(p.id());assertThat(linked.role()).isEqualTo("老板");
        fixture.inTx(()->contacts.update(s,store,p.id(),new Update(UUID.randomUUID().toString(),p.revision(),p.personRevision(),p.name(),p.role(),false,"LEFT","已不负责此店"),Instant.now()));
        assertThat(contacts.list(s,other).getFirst().status()).isEqualTo("ACTIVE");
        assertThat(contacts.list(s,other).getFirst().methods()).isEqualTo(p.methods());
    }
    @Test void publicOtherOwnerCrossCityAndOtherTenantCannotReadPrivateContacts(){
        add("王店长",true);
        assertThatThrownBy(()->contacts.list(fixture.hangzhou("crm:pool:private-read","3"),store)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->contacts.list(fixture.hangzhou("crm:pool:public-read","2"),store)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->fixture.inTx(()->contacts.create(fixture.hangzhou("crm:store:visit-write","3"),store,create("越权",false),Instant.now()))).isInstanceOf(AuthorizationDeniedException.class);
        String other=fixture.create("620102","异地门店");fixture.claim(other,fixture.national("crm:pool:claim","2"));
        assertThatThrownBy(()->contacts.list(fixture.hangzhou("crm:pool:private-read","2"),other)).isInstanceOf(AuthorizationDeniedException.class);
        fixture.tenant=UUID.randomUUID().toString();assertThatThrownBy(()->contacts.list(fixture.national("crm:store:manage","2"),store)).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void releaseImmediatelyRevokesPrivateAccessIncludingIdempotentReplay(){
        var s=fixture.hangzhou("crm:store:visit-write","2");var c=new Create(key(),"王店长","店长",true,null,null,null,"a@example.com");fixture.inTx(()->contacts.create(s,store,c,Instant.now()));
        var row=fixture.store.detail(s,store);fixture.inTx(()->{fixture.store.release(fixture.hangzhou("crm:pool:release","2"),store,new Release(UUID.randomUUID().toString(),row.revision(),"测试释放"));return null;});
        assertThatThrownBy(()->contacts.list(s,store)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->fixture.inTx(()->contacts.create(s,store,c,Instant.now()))).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void receptionCanBeEmptyAndSnapshotsPreserveIdentityAtVisitTime(){
        var s=fixture.hangzhou("crm:store:visit-write","2");var p=add("王店长",true);String visit="1";
        var email = new AddMethod(key(),"EMAIL","person@example.com","采集");
        fixture.inTx(() -> contacts.addMethod(s,store,p.id(),email,Instant.now()));
        var row=fixture.store.detail(s,store);
        fixture.jdbc.update("INSERT INTO crm_visit(id,tenant_id,store_id,ownership_id,salesperson_id,visited_at,accepted_at,checkin_accepted_at,checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,request_id,created_at,updated_at,created_by,updated_by) VALUES(?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),120,30,'GCJ02',0,'{}','TEST',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'test','test')",visit,fixture.tenant,store,row.currentOwnershipId(),"2",UUID.randomUUID().toString());
        var empty=fixture.inTx(()->contacts.reception(s,store,visit,new Reception(UUID.randomUUID().toString(),List.of()),Instant.now()));assertThat(empty).isEmpty();
        var command=new Reception(UUID.randomUUID().toString(),List.of(p.id()));fixture.inTx(()->contacts.reception(s,store,visit,command,Instant.now()));
        fixture.inTx(()->contacts.update(s,store,p.id(),new Update(UUID.randomUUID().toString(),p.revision(),p.personRevision(),"王老板","老板",true,"ACTIVE","核实名字和角色"),Instant.now()));
        enableRoles();
        assertThat(contacts.reception(s,store,visit).getFirst().roles()).containsExactly(text("店长"));
        assertThat(contacts.reception(s,store,visit).getFirst().name()).isEqualTo("王店长");
        assertThat(contacts.reception(s,store,visit).getFirst().methods()).anyMatch(m -> "EMAIL".equals(m.type()));
        update(contacts.list(s,store).getFirst(),"老板",null,"LEFT");
        assertThat(contacts.reception(s,store,visit).getFirst().methods()).noneMatch(m -> "EMAIL".equals(m.type()));
        assertThat(fixture.jdbc.queryForObject("SELECT contact_snapshot FROM crm_visit_contact WHERE tenant_id=? AND visit_id=?",
                String.class,fixture.tenant,visit)).contains("person@example.com");
        fixture.jdbc.update("UPDATE crm_visit SET status_code='SUBMITTED' WHERE tenant_id=? AND id=?",fixture.tenant,visit);
        assertThat(fixture.inTx(()->contacts.reception(s,store,visit,command,Instant.now()))).hasSize(1);
        assertThatThrownBy(()->fixture.inTx(()->contacts.reception(s,store,visit,new Reception(UUID.randomUUID().toString(),List.of()),Instant.now()))).isInstanceOf(StateConflictException.class);
    }
}
