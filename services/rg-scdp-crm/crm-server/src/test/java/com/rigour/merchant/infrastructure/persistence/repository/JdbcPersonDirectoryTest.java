package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonDirectory.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcStorePoolStoreTest.jdbc;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.PersonDirectoryStore.*;
import com.rigour.integration.api.v1.model.WecomDelivery.Notice;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;

class JdbcPersonDirectoryTest {
    private JdbcStorePoolStoreTest f;
    private final JdbcWecomStoreTest fixture=new JdbcWecomStoreTest();
    private JdbcPersonDirectoryStore dao;
    private Rights access;
    private String other;
    private final Window initial=new Window(Long.MAX_VALUE,Long.MAX_VALUE,null,Long.MAX_VALUE);
    @BeforeAll static void start(){JdbcWecomStoreTest.setup();}
    @AfterAll static void stop(){JdbcWecomStoreTest.stop();}
    @BeforeEach void init(){
        fixture.init(); f=fixture.f;
        other=f.create("320102","南方分店");
        f.claim(other,f.national("crm:pool:claim","3"));
        access=new Rights(f.national(READ,"2"),f.national("crm:store:manage","2"),null);
        dao=new JdbcPersonDirectoryStore(jdbc,null,false,false);
    }
    private void add(long id,String name) {
        jdbc.update("INSERT INTO crm_contact_person VALUES(?,?,?,1,NOW(),NOW(),'a','a')",id,f.tenant,name);
        link(id,fixture.store,"店长");
    }
    private void link(long id,String shop,String role) {
        jdbc.update("INSERT INTO crm_store_contact VALUES(?,?,?,?,1,'ACTIVE',1,NOW(),NOW(),'a','a')",
                f.tenant,shop,id,role);
    }
    private Query query(String term,String city,String role,String channel) {
        return new Query("ALL",term,city,null,role,channel,null,null,50);
    }
    private Result read(Query q,String id,Window w) {
        return f.inTx(()->dao.read(access,q,id,w,System.currentTimeMillis()));
    }
    @Test void sameStoreFiltersAndMaskedMethods() {
        add(91001,"张经理");link(91001,other,"老板"); add(91002,"张经理");
        jdbc.update("""
                INSERT INTO crm_contact_method(id,tenant_id,contact_id,method_type,method_value,status_code,
                  created_at,updated_at,created_by,updated_by) VALUES
                  (101,?,91001,'PHONE','12345678901','VERIFIED',NOW(),NOW(),'a','a'),
                  (102,?,91001,'EMAIL','fixture@example.com','PENDING',NOW(),NOW(),'a','a')
                """,f.tenant,f.tenant);
        assertThat(read(query("张经理",null,null,null),null,initial).total()).isEqualTo(2);
        assertThat(read(query("南方",null,"店长",null),null,initial).total()).isZero();
        assertThat(read(query(null,"330100","老板",null),null,initial).total()).isZero();
        assertThat(read(query("%",null,null,null),null,initial).total()).isZero();
        var without=read(query(null,null,null,"NO_PHONE"),null,initial).items().getFirst();
        assertThat(without.phoneState()).isEqualTo("NONE");
        var phone=read(query(null,null,null,"PHONE"),null,initial).items().getFirst();
        assertThat(phone.maskedPhone()).isEqualTo("****8901");
        assertThat(phone.phoneState()).isEqualTo("VERIFIED");
        assertThat(phone.visibleStoreCount()).isEqualTo(2);
        assertThat(phone.channels()).containsExactly("PHONE");
        var allResult=read(query(null,null,null,null),null,initial);
        assertThat(allResult.roles()).contains("店长","老板");
        assertThat(allResult.stats()).isNotNull();
        assertThat(allResult.stats().totalPeople()).isEqualTo(2);
        assertThat(allResult.stats().withPhone()).isEqualTo(1);
        assertThat(allResult.stats().multiStorePeople()).isEqualTo(1);
        assertThat(allResult.stats().primaryPeople()).isEqualTo(2);
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED', last_visit_at=UTC_TIMESTAMP() WHERE tenant_id=? AND store_id=?",f.tenant,other);
        var coop=read(new Query("ALL",null,null,null,null,null,null,null,50,null,"COOPERATED",true),null,initial);
        assertThat(coop.total()).isOne();
        assertThat(coop.items().getFirst().stores().getFirst().cooperationStatus()).isEqualTo("COOPERATED");
        assertThat(coop.items().getFirst().stores().getFirst().lastVisitAt()).isNotNull();
        var detail=read(query(null,null,null,null),"91001",initial).items().getFirst();
        assertThat(detail.methods()).hasSize(1);
        dao=new JdbcPersonDirectoryStore(jdbc,null,true,true);
        detail=read(query(null,null,null,null),"91001",initial).items().getFirst();
        assertThat(detail.methods()).extracting(Method::masked).containsExactly("****8901","f***@***");
        access=new Rights(f.hangzhou(READ,"2"),access.view(),null);
        assertThat(read(query(null,null,null,null),"91001",initial).items().getFirst().visibleStoreCount()).isOne();
        assertThat(read(query("南方",null,null,null),null,initial).total()).isZero();
        var otherTenant=new JdbcStorePoolStoreTest();
        otherTenant.tenant();
        access=new Rights(otherTenant.national(READ,"2"),otherTenant.national("crm:store:manage","2"),null);
        assertThat(read(query(null,null,null,null),"91001",initial).items()).isEmpty();
    }
    @Test void exactBigintsAndStableWindow() {
        long base=9123456789012345000L;
        for(int i=0;i<54;i++)add(base+i,"同名");
        var q=query(null,null,null,null);
        var first=read(q,null,initial);
        assertThat(first.items()).hasSize(50);
        assertThat(first.total()).isEqualTo(54);
        add(base+100,"新增");
        var window=new Window(first.upper(),first.next(),first.revision(),Long.MAX_VALUE);
        var second=read(q,null,window);
        assertThat(second.items()).hasSize(4);
        assertThat(second.items().getFirst().contactId()).isEqualTo(""+(base+3));
        assertThat(second.revision()).isEqualTo(first.revision());
        jdbc.update("UPDATE crm_store_contact SET revision=2,status_code='LEFT',is_primary=0 WHERE contact_id=?",base);
        var changed=read(q,null,window);
        assertThat(changed.revision()).isEqualTo(first.revision());
        assertThat(changed.items()).hasSize(3);
    }
    @Test void explainCombinedQueryAndBoundedReads(){
        add(91009,"合成姓名不记录");
        jdbc.update("""
                INSERT INTO crm_contact_method(id,tenant_id,contact_id,method_type,method_value,status_code,
                   created_at,updated_at,created_by,updated_by) VALUES
                  (109,?,91009,'PHONE','12345678901','PENDING',NOW(),NOW(),'a','a')
                """,f.tenant);
        var probe=new org.springframework.jdbc.core.JdbcTemplate(jdbc.getDataSource()){
            int scans;
            @Override public <V> List<V> query(String sql,org.springframework.jdbc.core.PreparedStatementSetter setter,
                                              org.springframework.jdbc.core.RowMapper<V> mapper) {
                if(sql.contains("FROM crm_store_contact c")){
                    scans++;
                    assertThat(sql).doesNotContain("合成姓名不记录");
                    var plan=super.query("EXPLAIN ANALYZE "+sql,setter,(rs,n)->rs.getString(1));
                    System.out.println("DIRECTORY PLAN "+plan.getFirst()
                            .replaceAll("'[^']*'","?").replaceAll("[0-9]{10,}","ID"));
                }
                return super.query(sql,setter,mapper);
            }
        };
        dao=new JdbcPersonDirectoryStore(probe,null,false,true);
        var combined=new Query("MINE","合成姓名不记录","330100","2","店长","PHONE",null,null,20);
        var result=read(combined,null,initial);
        assertThat(result.items().getFirst().phoneState()).isEqualTo("PENDING");
        assertThat(probe.scans).isOne();
    }

    @Test void companyCanSeeExpiredAndPublicWithoutOpeningStandaloneOrOutOfScopeContacts() {
        for(int i=0;i<13;i++)add(92000+i,"无号"+i);
        jdbc.update("UPDATE crm_store_ownership SET deadline_at=UTC_TIMESTAMP()-INTERVAL 1 HOUR WHERE tenant_id=? AND store_id=?",f.tenant,fixture.store);
        var pub=f.create("330105","公海门店");
        for(int id=93001;id<=93003;id++)
            jdbc.update("INSERT INTO crm_contact_person VALUES(?,?,?,1,NOW(),NOW(),'a','a')",id,f.tenant,"公海"+id);
        link(93001,pub,"店长");
        link(93002,other,"老板");
        var all=query(null,null,null,"NO_PHONE");
        access=new Rights(f.national(READ,null),f.national("crm:store:library-read",null),null);
        assertThat(read(all,null,initial).total()).isEqualTo(15);
        assertThat(read(all,"93003",initial).items()).isEmpty();
        var publicShop=read(all,"93001",initial).items().getFirst().stores().getFirst();
        assertThat(publicShop.ownershipState()).isEqualTo("PUBLIC");
        assertThat(publicShop.ownerDisplayName()).isNull();
        var expired=read(query("无号",null,null,"NO_PHONE"),null,initial);
        assertThat(expired.items()).hasSize(13).allSatisfy(person ->
                assertThat(person.stores().getFirst().ownershipState()).isEqualTo("PRIVATE_EXPIRED"));
        access=new Rights(f.hangzhou(READ,"2"),access.view(),null);
        assertThat(read(all,"93002",initial).items()).isEmpty();
        for(String view:List.of("MINE","TEAM")){
            access=new Rights(f.hangzhou(READ,"2"),f.hangzhou("crm:pool:private-read","2"),null);
            assertThat(read(new Query(view,null,null,null,null,null,null,null,20),null,initial).total()).isZero();
        }
    }

    @Test void privateOnlyAndLeaseBoundStatusBeforePaging(){
        add(91005,"一"); add(91006,"二");
        var filter=new Query("MINE",null,null,null,null,null,"SELF",null,1);
        assertThatThrownBy(()->read(filter,null,initial)).isInstanceOf(StateConflictException.class);
        fixture.sync("2",1,fixture.customer("first","BASELINE"));
        var grant=fixture.grant(1,false);
        new JdbcWecomFence(jdbc).receive(new Notice(f.tenant,grant.scope(),1,false));
        jdbc.update("UPDATE crm_wecom_relation SET auth_scope=?,binding_revision=1 WHERE tenant_id=?",grant.scope(),f.tenant);
        jdbc.update("UPDATE crm_wecom_identity SET identity_scope='corp:app',external_userid='first',contact_id=91005 WHERE tenant_id=?",f.tenant);
        var domains=Set.of(grant.domain());
        var reader=new JdbcWecomReadStore(jdbc,null,new MockEnvironment(),true,domains,Set.of(),Set.of(),Set.of());
        reader.renew(grant);
        dao=new JdbcPersonDirectoryStore(jdbc,reader,false,false);
        access=new Rights(f.national(READ,"2"),f.national("crm:pool:private-read","2"),f.national(STATUS,"2"));
        var result=read(filter,null,initial);
        assertThat(result.total()).isOne();
        assertThat(result.items().getFirst().contactId()).isEqualTo("91005");
        dao.recheck(f.tenant,result.batches());
        access=new Rights(f.national(READ,null),f.national("crm:store:library-read",null),f.national(STATUS,null));
        var colleague=new Query("ALL",null,null,null,null,null,"COLLEAGUE",null,1);
        assertThat(read(colleague,null,initial).items().getFirst().contactId()).isEqualTo("91005");
        jdbc.update("UPDATE crm_wecom_fence SET paused=1 WHERE tenant_id=?",f.tenant);
        assertThatThrownBy(()->dao.recheck(f.tenant,result.batches())).isInstanceOf(StateConflictException.class);
        jdbc.update("UPDATE crm_store_ownership SET deadline_at=UTC_TIMESTAMP()-INTERVAL 1 HOUR WHERE tenant_id=?",f.tenant);
        access=new Rights(f.national(READ,"2"),f.national("crm:pool:private-read","2"),null);
        assertThat(read(new Query("MINE",null,null,null,null,null,null,null,10),null,initial).total()).isZero();
        access=new Rights(f.national(READ,null),f.national("crm:store:library-read",null),f.national(STATUS,null));
        assertThat(read(query(null,null,null,null),null,initial).total()).isEqualTo(2);
    }

    @Test void jumpsToLastPageAfterFilteringAndDeduplicatingPeople(){
        jdbc.update("""
                INSERT INTO crm_contact_person
                WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM seq WHERE n<99)
                SELECT 96000+a.n*100+b.n,?, '分页联系人',1,NOW(),NOW(),'a','a'
                FROM seq a CROSS JOIN seq b WHERE a.n*100+b.n<5943
                """,f.tenant);
        jdbc.update("""
                INSERT INTO crm_store_contact
                SELECT tenant_id,?,id,'店长',1,'ACTIVE',1,NOW(),NOW(),'a','a'
                FROM crm_contact_person WHERE tenant_id=? AND name='分页联系人'
                """,fixture.store,f.tenant);
        link(96002,other,"店主");
        add(110000,"筛选之外");
        var last=read(new Query("ALL","分页联系人",null,null,null,null,null,null,20,298),null,initial);
        assertThat(last.total()).isEqualTo(5943);
        assertThat(last.stats().multiStorePeople()).isOne();
        assertThat(last.items()).extracting(Person::contactId).containsExactly("96002","96001","96000");
        assertThat(last.items().getFirst().visibleStoreCount()).isEqualTo(2);
        assertThat(last.next()).isNull();
        var large=read(new Query("ALL","分页联系人",null,null,null,null,null,null,200,2),null,initial);
        assertThat(large.items()).hasSize(200);
        assertThat(large.items().getFirst().contactId()).isEqualTo("101742");
        assertThat(large.stats()).isEqualTo(last.stats());
    }

    @Test void privateDirectoryPagesByAuthorizedPerson(){
        for(int i=0;i<7;i++)add(94000+i,"分页联系人");
        link(94003,other,"负责人");
        add(95000,"其他人");
        for(String view:List.of("MINE","TEAM")){
            var page=read(new Query(view,"分页联系人",null,null,null,null,null,null,3,2),null,initial);
            assertThat(page.items()).extracting(Person::contactId).containsExactly("94003","94002","94001");
            assertThat(page.items().getFirst().visibleStoreCount()).isEqualTo("MINE".equals(view)?1:2);
            assertThat(page.stats().totalPeople()).isEqualTo(7);
            var beyond=read(new Query(view,"分页联系人",null,null,null,null,null,null,200,Integer.MAX_VALUE),null,initial);
            assertThat(beyond.total()).isEqualTo(7);
            assertThat(beyond.items()).isEmpty();
        }
    }
}
