package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcStorePoolStoreTest.*;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.StoreMatchStore.Index;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class JdbcStoreMatchTest {
    private static final String KEY=Base64.getEncoder().encodeToString(new byte[32]);
    private final JdbcStorePoolStoreTest f=new JdbcStorePoolStoreTest();
    private JdbcStoreMatchStore dao;
    private UUID tenant;
    private static final String LIBRARY="crm:store:library-read";
    @BeforeAll static void start(){JdbcStorePoolStoreTest.setup();}
    @AfterAll static void stop(){JdbcStorePoolStoreTest.stopContainer();}
    @BeforeEach void init(){
        f.tenant();
        tenant=UUID.fromString(f.tenant);
        dao=new JdbcStoreMatchStore(jdbc,new MockEnvironment().withProperty("CRM_MATCH_PHONE_KEY",KEY)
                .withProperty("CRM_MATCH_EVIDENCE_KEY",KEY));
    }
    private UUID source(String name){
        var id=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,source_object_id,
                source_name,target_type,target_id,source_fields_json,source_payload_hash,synced_at,created_time,updated_time)
                VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(UUID()),'DINGHUOBAO','CUSTOMER','CaseSensitive',?,
                'PARTY',UUID_TO_BIN(UUID()),JSON_OBJECT('clientAdd',?,'clientPhone','13000000000','clientCity','杭州市'),
                ?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """,id.toString(),f.tenant,name,"测试地址"+name,"a".repeat(64));
        return id;
    }
    private Batch batch(UUID id,int n,long watermark){
        return new Batch(tenant,UUID.randomUUID(),SOURCE,"330100",VERSION,watermark,RULE,IntStream.range(0,n)
                .mapToObj(i->new Ref(id,0,"a".repeat(64),"330105",i,i+1,i,2,null,null)).toList());
    }
    private int step(Batch b,Index index){
        return f.inTx(()->dao.advance(b,digest(new ObjectMapper().writeValueAsBytes(b)),index,CATALOG));
    }
    private Page page(String state,int p){
        return f.inTx(()->dao.read(f.national(READ,"2"),f.national(LIBRARY,"2"),"330100",state,p,20));
    }
    @Test void sourceReviewAlwaysUsesLatestCompleteBatchAndNeverExposesRawValues(){
        var binding=source("海蓝测试 13000000000");
        var cases=new JdbcReviewCaseStore(jdbc,null,null,Set.of(f.tenant+"/330100/DINGHUOBAO/read",f.tenant+"/330100/DINGHUOBAO/export"));
        var scopes=List.of(f.national(READ,"2"),f.national(LIBRARY,"2"),f.national("crm:match:case-read","2"));
        UUID prior=null;
        for(int mark:List.of(1,2)){
            var b=batch(binding,1,mark);
            step(b,dao.index(b,CATALOG));
            var page=cases.sources(scopes,"330100",1,20,true);
            assertThat(page.items()).hasSize(1);
            var row=page.items().getFirst();
            assertThat(row.state()).isEqualTo("OPERATIONS");
            assertThat(row.version()).isNull();
            assertThat(row.orders()).isEqualTo(2);
            assertThat(row.toString()).doesNotContain("CaseSensitive","13000000000","海蓝测试");
            if(prior!=null)assertThat(row.id()).isEqualTo(prior);
            prior=row.id();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_match_case_decision WHERE tenant_id=?",Integer.class,f.tenant)).isZero();
    }
    @Test void crossPoolRestrictionsPrecedeFiltersAndClearStaleDetails(){
        var id=f.create("330105","银河之光台球厅");
        var binding=source("银河之光台球厅");
        var b=batch(binding,1,11);
        var index=dao.index(b,CATALOG);
        assertThat(step(b,index)).isOne();
        var row=page("ALL",1).items().getFirst();
        assertThat(row.state()).isEqualTo("RECOMMEND");
        assertThat(row.candidates()).extracting(Candidate::storeId).containsExactly(id);
        assertThat(row.candidates().getFirst().reasons()).contains("ADDRESS","NAME").doesNotContain("PHONE","LINK");
        byte[] bytes=jdbc.queryForObject("SELECT sealed_source FROM crm_match_source WHERE tenant_id=?",byte[].class,f.tenant);
        assertThat(new String(RecordEnvelope.open(KEY,f.tenant+"/"+row.id(),bytes),java.nio.charset.StandardCharsets.UTF_8))
                .contains("CaseSensitive","银河之光").doesNotContain("13000000000");
        assertThat(jdbc.queryForObject("SELECT pool_type FROM crm_store_summary WHERE tenant_id=? AND store_id=?",String.class,f.tenant,id)).isEqualTo("PUBLIC");
        f.claim(id,f.national("crm:pool:claim","3"));
        var limited=f.hangzhou(LIBRARY,"2");
        var full=f.national(READ,"2");
        var restricted=dao.read(full,limited,"330100","REVIEW",1,20);
        assertThat(restricted.items()).containsExactly(new Row(row.id(),"REVIEW","RESTRICTED",null,null,null,null,List.of()));
        assertThat(dao.read(full,limited,"330100","RECOMMEND",1,20).total()).isZero();
        assertThat(dao.read(f.hangzhou(READ,"2"),f.national(LIBRARY,"2"),"330100","ALL",1,20)).isEqualTo(restricted);
        jdbc.update("UPDATE crm_source_binding SET revision=1 WHERE id=UUID_TO_BIN(?)",binding.toString());
        assertThat(page("STALE",1).items().getFirst().candidates()).isEmpty();
        assertThatThrownBy(()->step(batch(binding,1,12),index)).isInstanceOf(StateConflictException.class);
        assertThat(page("ALL",1).watermark()).isEqualTo("11");
        dao.audit(tenant,UUID.randomUUID(),READ,null,"READ");
        f.tenant();
        assertThat(page("ALL",1).watermark()).isNull();
    }
    @Test void pageCommitRetryHashDriftConservationAndStablePaging(){
        f.create("330105","星云体育馆");
        var binding=source("星云体育馆");
        var b=batch(binding,101,20);
        var index=dao.index(b,CATALOG);
        assertThat(step(b,index)).isEqualTo(100);
        assertThat(page("ALL",1).items()).isEmpty();
        assertThatThrownBy(()->step(b,new Index("0".repeat(64),index.matcher(),Map.of()))).isInstanceOf(StateConflictException.class);
        assertThatThrownBy(()->step(batch(binding,1,20),index)).isInstanceOf(StateConflictException.class);
        assertThat(step(b,dao.index(b,CATALOG))).isEqualTo(101);
        assertThat(dao.completed(b,digest(new ObjectMapper().writeValueAsBytes(b)))).isTrue();
        assertThatThrownBy(()->dao.completed(b,"f".repeat(64))).isInstanceOf(StateConflictException.class);
        var first=page("ALL",1);
        assertThat(first.total()).isEqualTo(101);
        assertThat(first.items()).hasSize(20);
        assertThat(page("ALL",6).items()).hasSize(1);
        assertThat(step(b,index)).isEqualTo(101);
        assertThat(page("ALL",1)).isEqualTo(first);
        var items=IntStream.rangeClosed(1,6).boxed().flatMap(p->page("ALL",p).items().stream()).toList();
        assertThat(items).extracting(Row::id).doesNotHaveDuplicates();
        assertThat(items.stream().mapToInt(Row::orders).sum()).isEqualTo(202);
        var next=batch(binding,101,21);
        step(next,index);
        assertThat(page("ALL",1)).isEqualTo(first);
        step(next,index);
        assertThat(page("ALL",1).watermark()).isEqualTo("21");
        assertThat(IntStream.rangeClosed(1,6).boxed().flatMap(p->page("ALL",p).items().stream()).map(Row::version).toList())
                .containsExactlyInAnyOrderElementsOf(items.stream().map(Row::version).toList());
        var plans=jdbc.queryForList("""
                EXPLAIN SELECT id FROM crm_match_run WHERE tenant_id=? AND city='330100'
                AND source_code=? AND rule_version=? AND state='COMPLETE' ORDER BY watermark DESC LIMIT 1
                """,f.tenant,SOURCE,RULE);
        assertThat(plans.getFirst().get("possible_keys").toString()).contains("ix_latest_match");
    }
    @Test void onlyVerifiedActivePhonesMatchAndRevocationRemovesTheEvidence(){
        var id=f.create("330105","云河台球馆");
        jdbc.update("""
                INSERT INTO crm_contact_person(id,tenant_id,name,created_at,updated_at,created_by,updated_by)
                VALUES(?,?, '测试联系人',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'1','1')
                """,id,f.tenant);
        jdbc.update("""
                INSERT INTO crm_store_contact(tenant_id,store_id,contact_id,role_name,created_at,updated_at,created_by,updated_by)
                VALUES(?,?,?,'老板',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'1','1')
                """,f.tenant,id,id);
        jdbc.update("""
                INSERT INTO crm_contact_method(id,tenant_id,contact_id,method_type,method_value,created_at,updated_at,created_by,updated_by)
                VALUES(?,?,?,'PHONE','+86 130-0000-0000',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'1','1')
                """,id,f.tenant,id);
        var ref=source("不同的名字");
        var b=batch(ref,1,10);
        step(b,dao.index(b,CATALOG));
        assertThat(page("UNMATCHED",1).total()).isOne();
        jdbc.update("UPDATE crm_contact_method SET status_code='VERIFIED',revision=revision+1 WHERE tenant_id=?",f.tenant);
        var next=batch(ref,2,11);
        step(next,dao.index(next,CATALOG));
        assertThat(page("REVIEW",1).items()).extracting(Row::reason).containsExactly("PHONE_ONLY","PHONE_ONLY");
        jdbc.update("UPDATE crm_contact_method SET status_code='INVALID',revision=revision+1 WHERE tenant_id=?",f.tenant);
        assertThat(page("STALE",1).total()).isEqualTo(2);
        assertThat(page("REVIEW",1).total()).isZero();
    }
    @Test void payloadHashesRemainByteExactEvenUnderGeneralCi(){
        var id=source("摘要比较");
        var b=batch(id,1,17);
        var index=dao.index(b,CATALOG);
        step(b,index);
        jdbc.update("UPDATE crm_source_binding SET source_payload_hash=? WHERE id=UUID_TO_BIN(?)","A".repeat(64),id.toString());
        assertThat(page("STALE",1).total()).isOne();
        assertThatThrownBy(()->step(batch(id,1,18),index)).isInstanceOf(StateConflictException.class);
        assertThat(page("ALL",1).watermark()).isEqualTo("17");
    }
    @Test void simultaneousIdenticalRunsPublishOnce()throws Exception{
        var b=batch(source("未录入的门店"),1,42);
        var index=dao.index(b,CATALOG);
        try(var workers=Executors.newFixedThreadPool(2)){
            var start=new CountDownLatch(1);
            Callable<Integer> call=()->{start.await();return step(b,index);};
            var a=workers.submit(call);
            var c=workers.submit(call);
            start.countDown();
            assertThat(a.get(15,TimeUnit.SECONDS)).isOne();
            assertThat(c.get(15,TimeUnit.SECONDS)).isOne();
        }
        assertThat(page("UNMATCHED",1).items()).hasSize(1);
    }
}
