package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.JdbcStorePoolStoreTest.jdbc;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.service.*;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.*;
import org.springframework.test.util.ReflectionTestUtils;

class JdbcStoreDetailTest {
    private final JdbcWecomStoreTest fixture=new JdbcWecomStoreTest();
    private final StoreReferenceClient refs=mock(StoreReferenceClient.class);
    private final StoreLifecycleService lifecycle=mock(StoreLifecycleService.class);
    private final List<String> statements=new ArrayList<>();
    private StorePoolService pools;
    private JdbcStorePoolStoreTest f;
    private String id;
    @BeforeAll static void start(){JdbcWecomStoreTest.setup();}
    @AfterAll static void stop(){JdbcWecomStoreTest.stop();}
    @BeforeEach void init(){
        fixture.init();f=fixture.f;id=fixture.store;
        var probe=new JdbcTemplate(jdbc.getDataSource()){
            @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args){
                if(sql.startsWith("SELECT q.store_id,s.revision")){
                    if(statements.size()%2==0)System.out.println("detail SQL plan "+jdbc.queryForList("EXPLAIN "+sql,args));
                    statements.add(sql);
                }
                return super.query(sql,mapper,args);
            }
        };
        pools=new StorePoolService(refs,null,new JdbcStorePoolStore(probe),null,lifecycle,null);
        when(refs.divisions()).thenReturn(f.national("read","2").catalog());
        when(refs.access(anyString())).thenAnswer(call->f.national(call.getArgument(0),"2").access());
    }
    private void enable(){
        ReflectionTestUtils.setField(pools,"profileEnabled",true);
        ReflectionTestUtils.setField(pools,"sourcesEnabled",true);
    }
    @Test void flagsAndReadOnlyProbes(){
        assertThatThrownBy(()->pools.profile(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        enable();
        for(String v:List.of("MINE","PUBLIC","TEAM","COOPERATED"))
            assertThatThrownBy(()->pools.sources(id,v)).isInstanceOf(AuthorizationDeniedException.class);
        var row=pools.detail(id,"MINE");
        f.inTx(()->{
            jdbc.execute("SET TRANSACTION READ ONLY");
            var profile=pools.profile(id,"MINE");
            assertThat(profile.masterRevision()).isEqualTo(row.masterRevision());
            assertThat(profile.summaryRevision()).isEqualTo(row.summaryRevision());
            assertThat(profile.currentOwnershipId()).isEqualTo(row.currentOwnershipId()).isNotNull();
            assertThat(profile.ownershipRevision()).isEqualTo(row.ownershipRevision()).isNotNull();
            assertThat(profile.ownershipStartedAt()).isNotNull();
            assertThat(profile.fieldStatus().values()).hasSize(6).containsOnly("NOT_RECORDED");
            assertThat(profile.currentDepartmentName()).isNull();
            assertThat(profile.approvedBranchAlias()).isNull();
            assertThat(statements).hasSize(2);
            assertThat(pools.sources(id,"ALL").status()).isEqualTo("NOT_CONNECTED");
            assertThat(statements).hasSize(4).allMatch(sql->!sql.contains("customer")&&!sql.contains("candidate"));
            System.out.println("CRM snapshot queries profile=2 sources=2; transaction READ ONLY");
            return null;
        });
        verifyNoInteractions(lifecycle);
    }
    @Test void crossTenantWrongOwnerSplitGrantAndRevocationFailClosed(){
        enable();
        var tenant=f.tenant;
        f.tenant=UUID.randomUUID().toString();
        assertThatThrownBy(()->pools.profile(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        f.tenant=tenant;
        var source="crm:store:source-read";
        var separate=List.of(f.self("330100"),new StoreAccessView.Grant("ALL",List.of(),false,false,
                List.of(new StoreAccessView.Area(f.national(source,"2").catalog().version(),"320100"))));
        when(refs.access(anyString())).thenAnswer(c->f.scope(c.getArgument(0),"3",separate,false,List.of(),Map.of()).access());
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        when(refs.access(anyString())).thenAnswer(c->f.national(c.getArgument(0),"2").access());
        when(refs.access(source)).thenReturn(f.national(source,"2").access(),f.national(source,"3").access());
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        when(refs.access("crm:store:history-read")).thenReturn(f.national("crm:store:history-read","3").access());
        assertThatThrownBy(()->pools.events(id,"MINE")).isInstanceOf(AuthorizationDeniedException.class);
        jdbc.update("UPDATE crm_store_ownership SET revision=revision+1 WHERE store_id=?",id);
        assertThatThrownBy(()->pools.profile(id,"MINE")).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void versionChangeOrPersonalCeilingBlocksOtherwiseNationalRead(){
        enable();
        var key="crm:store:source-read";
        var a=f.national(key,"2").access();
        when(refs.access(key)).thenReturn(new StoreAccessView(a.tenantId(),a.userId(),key,a.version()+1,
                a.employeeId(),a.employeeCode(),a.employeeName(),a.departmentId(),a.permissions(),a.grants(),false,List.of()));
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        when(refs.access(key)).thenReturn(f.scope(key,"2",a.grants(),true,List.of(),Map.of()).access());
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        when(refs.access(key)).thenReturn(a);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        when(refs.access(key)).thenAnswer(call->{
            if(calls.incrementAndGet()==2)jdbc.update("UPDATE crm_store_master SET revision=revision+1 WHERE id=?",id);
            return a;
        });
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(calls.get()).isEqualTo(2);
    }
    @Test void cooperativeAndPublicNeverExposePeopleOrRawJson(){
        enable();
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED' WHERE store_id=?",id);
        jdbc.update("UPDATE crm_store_event SET reason='personal',before_data=JSON_OBJECT('businessStatus','OPEN','publicPhone','private'),after_data=JSON_OBJECT('command','hidden') WHERE store_id=?",id);
        assertThat(pools.events(id,"ALL")).isNotEmpty().allSatisfy(e->{
            assertThat(e.beforeData()).isEqualTo("{\"businessStatus\":\"OPEN\"}");
            assertThat(e.afterData()).isNull();assertThat(e.reason()).isNull();
        });
        assertThat(pools.ownerships(id,"COOPERATED")).isNotEmpty().allSatisfy(o->
                assertThat(o).hasAllNullFieldsOrPropertiesExcept("acquireType","startedAt","endedAt"));
        for(String view:List.of("COOPERATED","PUBLIC")){
            var store=view.equals("PUBLIC")?f.create("330105","另一家门店"):id;
            assertThat(pools.events(store,view)).isNotEmpty().allSatisfy(e->
                    assertThat(e).hasAllNullFieldsOrPropertiesExcept("type","occurredAt"));
        }
    }
}
