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
    @Test void displayOriginRequiresTheCreationEventAndNeverOverridesANewerExplicitOrigin(){
        var store = JdbcStorePoolStoreTest.store;
        var read = f.national("crm:store:library-read","1");
        String target = f.create("330105","历史批次");
        jdbc.update("UPDATE crm_store_master SET creation_source='UNKNOWN' WHERE tenant_id=? AND id=?",f.tenant,target);
        assertThat(store.detail(read,target).creationSource()).isEqualTo("UNKNOWN");
        jdbc.update("""
                INSERT INTO crm_store_event(id,tenant_id,store_id,object_type,object_id,event_type,actor_user_id,
                    occurred_at,after_data,reason,request_id,event_seq)
                SELECT 99221,tenant_id,id,'STORE',id,'FILE_IMPORTED',created_by,created_at,
                       JSON_OBJECT('sourceBatches',JSON_ARRAY('AMAP_FILE_a123bc')),'历史建档','origin-test',1
                  FROM crm_store_master WHERE tenant_id=? AND id=?
                """,f.tenant,target);
        assertThat(store.detail(read,target).creationSource()).isEqualTo("AMAP");
        var publicRead = f.hangzhou("crm:pool:public-read","2");
        assertThat(store.companySearch(publicRead,"历史批次","330100",1)).singleElement().satisfies(row -> {
            assertThat(row.storeId()).isEqualTo(target);
            assertThat(row.creationSource()).isEqualTo("AMAP");
            assertThat(row.location().longitude()).isEqualByComparingTo("120.1234567");
            assertThat(row.location().coordinateSystem()).isEqualTo("GCJ02");
        });
        jdbc.update("UPDATE crm_store_master SET creation_source='MANUAL' WHERE tenant_id=? AND id=?",f.tenant,target);
        assertThat(store.detail(read,target).creationSource()).isEqualTo("MANUAL");
        assertThat(store.companySearch(publicRead,"历史批次","330100",1)).singleElement()
                .satisfies(row -> assertThat(row.creationSource()).isEqualTo("MANUAL"));
    }

    @Test void libraryAndSourceReadsNeedNoManagementOrEmployee(){
        enable();
        String source="crm:store:source-read";
        rights(null,Set.of(LIBRARY,source),Set.of());
        var contacts=new StoreContactService(pools,JdbcWecomStoreTest.contacts,java.time.Clock.systemUTC());
        String other=f.create("330105","测试公海");
        jdbc.update("UPDATE crm_store_summary SET deadline_at=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE tenant_id=? AND store_id=?",f.tenant,id);
        for(String store:List.of(id,other)){
            assertThat(pools.sources(store,"ALL")).isNotNull();
            assertThat(contacts.list(store,"ALL")).isEmpty();
            var summary=new WecomService(pools,JdbcWecomStoreTest.wecom,java.time.Clock.systemUTC());
            assertThat(summary.storeSummary(store,"ALL")).isNotNull();
        }
        rights("2",Set.of(LIBRARY,source),Set.of(source));
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        verify(refs,never()).access(MANAGE);
    }

    @Test void coverageSeparatesUnknownRowsFromMeasuredZero(){
        var scope=f.national("crm:coverage:read",null);
        var query=f.query("COVERAGE","330100");
        var store=JdbcStorePoolStoreTest.store;
        var empty=store.coverage(scope,query,Set.of());
        assertThat(empty.total()).isOne();
        assertThat(empty.cooperation().knownTotal()).isOne();
        assertThat(empty.cooperation().knownPositive()).isZero();
        assertThat(empty.cooperation().unknownCount()).isZero();
        for(var source:List.of(empty.visit(),empty.wecom())){
            assertThat(source.status()).isEqualTo("NOT_CONNECTED");
            assertThat(source.knownTotal()).isZero();
            assertThat(source.unknownCount()).isOne();
        }
        jdbc.update("""
                UPDATE crm_store_summary SET visit_data_status='COMPLETE',visit_synced_at=UTC_TIMESTAMP(),
                wecom_data_status='COMPLETE',order_data_status='COMPLETE',valid_visit_count=1,
                cooperation_status='COOPERATED' WHERE tenant_id=? AND store_id=?
                """,f.tenant,id);
        var complete=store.coverage(scope,query,Set.of());
        assertThat(complete.wecom().status()).isEqualTo("COMPLETE");
        assertThat(complete.visit().asOf()).isNotNull();
        assertThat(complete.wecom().knownPositive()).isZero();
        assertThat(complete.visit().knownPositive()).isOne();
        assertThat(complete.cooperation().knownPositive()).isOne();
        f.create("330105","测试未知");
        var partial=store.coverage(scope,query,Set.of());
        assertThat(partial.cooperation().status()).isEqualTo("COMPLETE");
        assertThat(partial.cooperation().knownTotal()).isEqualTo(2);
        assertThat(partial.cooperation().knownPositive()).isOne();
        for(var source:List.of(partial.visit(),partial.wecom())){
            assertThat(source.status()).isEqualTo("PARTIAL");
            assertThat(source.knownTotal()+source.unknownCount()).isEqualTo(partial.total());
            assertThat(source.knownPositive()).isLessThanOrEqualTo(source.knownTotal());
        }
    }

    @Test void flagsAndReadOnlyProbes(){
        assertThatThrownBy(()->pools.profile(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->pools.sources(id,"ALL")).isInstanceOf(AuthorizationDeniedException.class);
        enable();
        for(String v:List.of("PUBLIC","COOPERATED"))
            assertThatThrownBy(()->pools.sources(id,v)).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(pools.sources(id,"MINE").storeId()).isEqualTo(id);
        assertThatThrownBy(()->pools.sources(id,"TEAM")).isInstanceOf(AuthorizationDeniedException.class);
        rights("2",Set.of("crm:pool:private-read","crm:pool:team-read",LIBRARY,"crm:store:source-read"),Set.of());
        assertThat(pools.sources(id,"TEAM").storeId()).isEqualTo(id);
        statements.clear();
        var row=JdbcStorePoolStoreTest.store.detail(f.national("crm:pool:private-read","2"),id);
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
    private static final String HISTORY="crm:store:history-read",LIBRARY="crm:store:library-read",
            MANAGE="crm:store:manage",PRIVATE="crm:pool:private-read",TEAM="crm:pool:team-read";
    private static final Set<String> MULTI=Set.of(HISTORY,LIBRARY,MANAGE,PRIVATE,TEAM);

    private void rights(String employee,Set<String> permissions,Set<String> outside){
        doAnswer(call->{
            String action=call.getArgument(0);
            assertThat(permissions).contains(action);
            var a=f.national(action,employee).access();
            var grants=outside.contains(action)?List.of(new StoreAccessView.Grant("ALL",List.of(),false,false,
                    List.of(new StoreAccessView.Area(JdbcStorePoolStoreTest.VERSION,"320100")))):a.grants();
            return new StoreAccessView(a.tenantId(),a.userId(),action,a.version(),employee,a.employeeCode(),
                    a.employeeName(),a.departmentId(),permissions,grants,false,List.of());
        }).when(refs).access(anyString());
    }

    private StoreWorkService work(StoreVisitStore visits){
        return new StoreWorkService(pools,visits,null,lifecycle,java.time.Clock.systemUTC(),null,null,mock(SalesStoreHistory.class));
    }

    private JdbcStoreVisitStore visitStore(){
        var pool=JdbcStorePoolStoreTest.store;
        return new JdbcStoreVisitStore(jdbc,pool,new JdbcStoreLifecycleStore(jdbc,pool));
    }

    private String seedVisit(){
        String capture=UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO crm_visit(id,tenant_id,store_id,ownership_id,salesperson_id,visited_at,accepted_at,checkin_accepted_at,
                  checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,
                  request_id,created_at,updated_at,created_by,updated_by,capture_ref,status_code)
                SELECT store_id,tenant_id,store_id,current_ownership_id,'2',NOW(),NOW(),NOW(),120,30,'GCJ02',0,'{}','TEST',
                  ?,NOW(),NOW(),'test','test',?,'IN_PROGRESS' FROM crm_store_summary WHERE tenant_id=? AND store_id=?
                """,UUID.randomUUID().toString(),capture,f.tenant,id);
        return capture;
    }

    @Test void publicStoreWithVisitRejectsLibraryOnlyAndPublicOrCooperationHistory() throws Exception {
        String capture=seedVisit();
        var pool=JdbcStorePoolStoreTest.store;
        var owner=f.hangzhou("crm:pool:release","2");
        var row=pool.detail(owner,id);
        f.inTx(()->{
            pool.release(owner,id,new com.rigour.merchant.api.v1.model.StoreModels.Release(
                    UUID.randomUUID().toString(),row.revision(),"退回公海"));
            return null;
        });
        assertThat(pool.detail(f.national("crm:pool:public-read","3"),id).poolType()).isEqualTo("PUBLIC");
        var visits=spy(visitStore());
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.rigour.merchant.api.StoreWorkController(work(visits)))
                .setControllerAdvice(new com.rigour.shared.core.web.GlobalExceptionHandler()).build();
        String url="/api/v1/crm/stores/"+id+"/visits/"+id+"/evidence-access";
        for(var permissions:List.of(Set.of(HISTORY,LIBRARY),Set.of(HISTORY,"crm:pool:public-read"),
                Set.of(HISTORY,"crm:store:cooperation-read"),Set.of(HISTORY,TEAM),Set.of(HISTORY,PRIVATE,TEAM))){
            rights("3",permissions,Set.of());
            var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                    .andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(response.getContentAsString()).contains("IAM_FORBIDDEN").doesNotContain(capture);
        }
        verify(visits,never()).evidenceCapture(any(),anyString(),anyString());
        verifyNoInteractions(lifecycle);
    }

    @Test void managementAndTeamCanMissWithoutMaskingValidTeamOrMine(){
        var capture=seedVisit();
        var service=work(visitStore());
        // The store belongs to employee 2 in Hangzhou. The restricted grants cover Nanjing only.
        rights("3",MULTI,Set.of(LIBRARY,MANAGE));
        assertThat(service.evidenceAccess(id,id)).isEqualTo(capture);
        verify(refs,times(2)).access(TEAM);
        verify(refs,never()).access(PRIVATE);
        clearInvocations(refs);
        rights("2",MULTI,Set.of(MANAGE,TEAM));
        assertThat(service.evidenceAccess(id,id)).isEqualTo(capture);
        verify(refs,times(2)).access(PRIVATE);
        rights("3",MULTI,Set.of(MANAGE,TEAM));
        assertThatThrownBy(()->service.evidenceAccess(id,id)).isInstanceOf(AuthorizationDeniedException.class);
        rights("2",MULTI,Set.of(HISTORY));
        assertThatThrownBy(()->service.evidenceAccess(id,id)).isInstanceOf(AuthorizationDeniedException.class);
        clearInvocations(refs);
        rights("3",MULTI,Set.of());
        assertThat(service.evidenceAccess(id,id)).isEqualTo(capture);
        verify(refs,times(2)).access(MANAGE);
        verify(refs,never()).access(TEAM);
        verifyNoInteractions(lifecycle);
    }

    @Test void evidenceCannotCombineDifferentPolicyVersionsOrRestartAfterRevocation(){
        rights("2",MULTI,Set.of());
        var visits=mock(StoreVisitStore.class);
        var service=work(visits);
        var a=f.national(MANAGE,"2").access();
        var changed=new StoreAccessView(a.tenantId(),a.userId(),MANAGE,a.version()+1,"2",a.employeeCode(),
                a.employeeName(),a.departmentId(),MULTI,a.grants(),false,List.of());
        doReturn(changed).when(refs).access(MANAGE);
        assertThatThrownBy(()->service.evidenceAccess(id,id)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(visits);
        rights("2",MULTI,Set.of());
        when(visits.evidenceCapture(any(),eq(id),eq(id))).thenAnswer(call->{
            doThrow(new AuthorizationDeniedException(MANAGE)).when(refs).access(MANAGE);
            return "discarded";
        });
        assertThatThrownBy(()->service.evidenceAccess(id,id)).isInstanceOf(AuthorizationDeniedException.class);
        verify(visits).evidenceCapture(any(),eq(id),eq(id));
        verify(refs,never()).access(TEAM);
        verify(refs,never()).access(PRIVATE);
    }

    @Test void evidenceDoesNotRetryAnotherViewAfterReadOrFailedRecheck(){
        rights("2",MULTI,Set.of());
        var visits=mock(StoreVisitStore.class);
        when(visits.evidenceCapture(any(),eq(id),eq(id))).thenAnswer(call->{
            jdbc.update("UPDATE crm_store_master SET revision=revision+1 WHERE tenant_id=? AND id=?",f.tenant,id);
            return "discarded";
        });
        var service=work(visits);
        assertThatThrownBy(()->service.evidenceAccess(id,id)).isInstanceOf(AuthorizationDeniedException.class);
        verify(visits).evidenceCapture(any(),eq(id),eq(id));
        verify(refs,never()).access(TEAM);
        verify(refs,never()).access(PRIVATE);
    }

    @Test void mineRecordsAndContactsAreReadOnlyEvenWhenOverdue(){
        enable();
        jdbc.update("UPDATE crm_store_summary SET deadline_at=DATE_SUB(NOW(),INTERVAL 1 DAY) WHERE tenant_id=? AND store_id=?",f.tenant,id);
        var service=work(visitStore());
        var contacts=new StoreContactService(pools,new JdbcStoreContactStore(jdbc,JdbcStorePoolStoreTest.store),java.time.Clock.systemUTC());
        f.inTx(()->{
            jdbc.execute("SET TRANSACTION READ ONLY");
            assertThat(pools.profile(id,"MINE").storeId()).isEqualTo(id);
            assertThat(pools.sources(id,"MINE").status()).isEqualTo("NOT_CONNECTED");
            assertThat(pools.sources(id,"ALL").status()).isEqualTo("NOT_CONNECTED");
            assertThat(service.visits(id,"MINE")).isEmpty();
            assertThat(pools.ownerships(id,"MINE")).isNotEmpty();
            assertThat(pools.events(id,"MINE")).isNotEmpty();
            assertThat(contacts.list(id,"MINE")).isEmpty();
            return null;
        });
        verifyNoInteractions(lifecycle);
    }
}
