package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.application.port.out.StorePoiClient;
import com.rigour.merchant.api.v1.model.PunchStoreReferences;
import com.rigour.merchant.application.port.out.StorePoolStore.AddressCandidate;
import com.rigour.merchant.application.service.LeadMapCheck;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.port.out.StoreReferenceClient;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.merchant.api.StoreLeadPhotoController;
import com.rigour.merchant.api.StorePoolController;
import com.rigour.merchant.infrastructure.integration.LocalStorefrontRecognition;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.ObjectMapper;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.springframework.mock.web.MockMultipartFile;
import com.rigour.shared.core.exception.RequestValidationException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.application.service.StorefrontPhoto;
import com.rigour.merchant.application.port.out.StorefrontRecognition.Decision;
import com.rigour.merchant.application.port.out.StorefrontRecognition.Result;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

class JdbcStorePoolStoreTest {
    static final MySQLContainer<?> MYSQL=new MySQLContainer<>("mysql:8.4").withCommand("--max-allowed-packet=64M");
    static JdbcTemplate jdbc;
    static JdbcStorePoolStore store;
    static TransactionTemplate tx;
    String tenant;
    static final String VERSION="TEST-2026";
    static final AdminDivisionCatalog CATALOG=new AdminDivisionCatalog(VERSION,"isolated test fixture","test-only",List.of(
            new AdminDivisionCatalog.Node("330000","浙江省","PROVINCE",null,"EAST"),
            new AdminDivisionCatalog.Node("330100","杭州市","PREFECTURE","330000",null),
            new AdminDivisionCatalog.Node("330105","拱墅区","COUNTY","330100",null),
            new AdminDivisionCatalog.Node("330106","西湖区","COUNTY","330100",null),
            new AdminDivisionCatalog.Node("330200","宁波市","PREFECTURE","330000",null),
            new AdminDivisionCatalog.Node("330203","海曙区","COUNTY","330200",null),
            new AdminDivisionCatalog.Node("320000","江苏省","PROVINCE",null,"EAST"),
            new AdminDivisionCatalog.Node("320100","南京市","PREFECTURE","320000",null),
            new AdminDivisionCatalog.Node("320102","玄武区","COUNTY","320100",null),
            new AdminDivisionCatalog.Node("110000","北京市","PROVINCE",null,"NORTH"),
            new AdminDivisionCatalog.Node("110101","东城区","COUNTY","110000",null),
            new AdminDivisionCatalog.Node("440000","广东省","PROVINCE",null,"SOUTH"),
            new AdminDivisionCatalog.Node("441900","东莞市","PREFECTURE","440000",null),
            new AdminDivisionCatalog.Node("420000","湖北省","PROVINCE",null,"CENTRAL"),
            new AdminDivisionCatalog.Node("429004","仙桃市","COUNTY","420000",null),
            new AdminDivisionCatalog.Node("620000","甘肃省","PROVINCE",null,"NORTHWEST"),
            new AdminDivisionCatalog.Node("620100","兰州市","PREFECTURE","620000",null),
            new AdminDivisionCatalog.Node("620102","城关区","COUNTY","620100",null)));
    @BeforeAll static void setup(){
        String url=System.getenv("CRM_STORE_TEST_JDBC_URL");
        if(url!=null&&!url.matches("jdbc:mysql://[^/]+/crm_map_test_[a-f0-9]+(?:\\?.*)?"))throw new IllegalArgumentException("Only isolated crm_map_test schemas are allowed");
        if(url==null)MYSQL.start();
        var ds=url==null?new DriverManagerDataSource(MYSQL.getJdbcUrl()+"?connectionTimeZone=UTC",MYSQL.getUsername(),MYSQL.getPassword()):
                new DriverManagerDataSource(url,System.getenv("CRM_STORE_TEST_DB_USER"),System.getenv("CRM_STORE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).locations("classpath:db/migration", "classpath:db/bootstrap")
                .baselineOnMigrate(false).outOfOrder(false).cleanDisabled(true).load().migrate();
        jdbc=new JdbcTemplate(ds);store=new JdbcStorePoolStore(jdbc);tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
    }
    @AfterAll static void stopContainer(){if(MYSQL.isRunning())MYSQL.stop();}
    @BeforeEach void tenant(){tenant=UUID.randomUUID().toString();inTx(()->{store.publishPolicy(national("crm:store:manage","1"),new com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Publish(0,UUID.randomUUID().toString(),24,7,60,48,60,24,"测试初始规则"));return null;});}
    <T>T inTx(Supplier<T> operation){return tx.execute(status->operation.get());}
    StoreAccessView.Grant nationalGrant(){return new StoreAccessView.Grant("ALL",List.of(),false,true,List.of());}
    StoreAccessView.Grant self(String city){return new StoreAccessView.Grant("SELF",List.of("10"),false,false,List.of(new StoreAccessView.Area(VERSION,city)));}
    StoreScope scope(String action,String employee,List<StoreAccessView.Grant> grants,boolean limited,List<StoreAccessView.Area> ceiling,Map<String,List<String>> members){
        return new StoreScope(new StoreAccessView(tenant,"account-"+employee,action,1,employee,"E"+employee,"测试员工"+employee,"10",Set.of(action),grants,limited,ceiling),CATALOG,members);
    }
    StoreScope national(String action,String employee){return scope(action,employee,List.of(nationalGrant()),false,List.of(),Map.of());}
    StoreScope hangzhou(String action,String employee){return scope(action,employee,List.of("crm:lead:review".equals(action)
            ? new StoreAccessView.Grant("ALL",List.of(),false,false,List.of(new StoreAccessView.Area(VERSION,"330100"))) : self("330100")),false,List.of(),Map.of());}
    Query query(String view,String city){return new Query(view,null,null,null,city,null,null,null,null,null,null,20);}
    static final StorefrontPhoto SIGN_PHOTO = new StorefrontPhoto("image/png", new byte[]{1,2,3});
    static final Result MATCHED = new Result(Decision.MATCH, "门头店名一致");
    LeadMapCheck verified(LeadCommand c) {
        // These lifecycle tests exercise the manual queue for ambiguous fixtures.
        if (!LeadMapCheck.detailedAddress(c.address(),c.name())) return new LeadMapCheck(null,"地图有多个候选",true);
        String id = c.requestId().replace("-","");
        return new LeadMapCheck(new Poi(id,c.name(),c.address(),null,null,c.areaCode(),c.longitude(),c.latitude()),"高德唯一匹配",false);
    }
    Lead submitRecognized(StoreScope scope, LeadCommand command) {
        return store.submit(scope, command, SIGN_PHOTO, MATCHED, verified(command));
    }
    Lead resubmitRecognized(StoreScope scope, String id, Resubmit command) {
        return store.resubmit(scope, id, command, null, false, MATCHED, verified(command.proposal()));
    }
    String create(String area,String name){
        var admin=national("crm:lead:review","1");
        var lead=inTx(()->submitRecognized(national("crm:lead:create","9"),new LeadCommand(UUID.randomUUID().toString(),name,"测试地址"+name,area,new BigDecimal("120.1234567"),new BigDecimal("30.1234567"),"0571-00000000")));
        if ("APPROVED".equals(lead.status())) return lead.resultStoreId();
        return inTx(()->store.review(admin,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),true,"隔离测试已知独立门店",null,true))).resultStoreId();
    }
    @Test void directorySortsAcrossPagesByTimeChineseLabelsAndOwnerName() {
        var scope=national("crm:store:library-read","1");
        String a=create("330105","北门店"), b=create("320102","东门店"), c=create("330203","南门店");
        claim(a,national("crm:pool:claim","3"));
        claim(b,national("crm:pool:claim","2"));
        jdbc.update("UPDATE crm_store_master SET created_at='2026-01-01',updated_at='2026-02-01' WHERE tenant_id=?",tenant);
        jdbc.update("UPDATE crm_store_master SET created_at='2026-01-02' WHERE tenant_id=? AND id=?",tenant,a);
        jdbc.update("UPDATE crm_store_master SET updated_at='2026-02-02' WHERE tenant_id=? AND id=?",tenant,b);
        var names=Map.of("E3","陈明","E2","王强");
        assertThat(store.listOwnerCodes(scope,query("ALL",null),Set.of())).containsExactlyInAnyOrder("E3","E2");
        for(var field:List.of("name","province","city","county","ownerName","createdAt","updatedAt")) {
            for(var direction:List.of("asc","desc")) {
                var ids=new ArrayList<String>();
                String cursor=null;
                do {
                    var query=new Query("ALL",null,null,null,null,null,null,null,null,null,cursor,1,null,null,null,null,null,null,null,field,direction);
                    var page=store.list(scope,query,Set.of(),names);
                    assertThat(page.total()).isEqualTo(3);
                    assertThat(page.items()).hasSize(1);
                    assertThat(ids).doesNotContain(page.items().getFirst().id());
                    ids.add(page.items().getFirst().id());cursor=page.nextCursor();
                } while(cursor!=null);
                assertThat(ids).containsExactlyInAnyOrder(a,b,c);
                boolean asc=direction.equals("asc");
                switch(field) {
                    case "name" -> assertThat(ids).containsExactlyElementsOf(asc?List.of(a,b,c):List.of(c,b,a));
                    case "province" -> assertThat(ids.get(asc?0:2)).isEqualTo(b);
                    case "city" -> assertThat(ids).containsExactlyElementsOf(asc?List.of(a,b,c):List.of(c,b,a));
                    case "county" -> assertThat(ids).containsExactlyElementsOf(asc?List.of(a,c,b):List.of(b,c,a));
                    case "ownerName" -> assertThat(ids).containsExactlyElementsOf(asc?List.of(a,b,c):List.of(b,a,c));
                    case "createdAt" -> assertThat(ids.get(asc?2:0)).isEqualTo(a);
                    case "updatedAt" -> assertThat(ids.get(asc?2:0)).isEqualTo(b);
                }
            }
        }
    }
    private ReviewFilter historyFilter(String status){
        return new ReviewFilter(1,20,null,status,null,null,null,null);
    }
    private Correction correction(long revision){return new Correction(UUID.randomUUID().toString(),revision,"核对后纠正误操作");}
    private void revoke(StoreScope scope,ReviewEntry entry,Correction c){
        inTx(()->{store.revokeReview(scope,entry.lead().id(),entry.eventId(),c);return null;});
    }
    @Test void revokeNewAdmissionOnceAndKeepEveryDecisionAfterResubmission(){
        var creator=hangzhou("crm:lead:create","2");
        var reviewer=hangzhou("crm:lead:review","1");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),"纠错新店","短地址","330105",BigDecimal.ONE,BigDecimal.ONE,null);
        var first=inTx(()->submitRecognized(creator,proposal));
        var rejected=inTx(()->store.review(reviewer,first.id(),new Review(UUID.randomUUID().toString(),first.revision(),false,"补资料")));
        var updated=new LeadCommand(UUID.randomUUID().toString(),proposal.name(),"杭州滨河路58号","330105",BigDecimal.ONE,BigDecimal.ONE,null);
        var approved=inTx(()->resubmitRecognized(creator,first.id(),new Resubmit(rejected.revision(),updated)));
        var entry=store.reviewHistory(reviewer,historyFilter("APPROVED")).items().getFirst();
        assertThat(entry.admission()).isEqualTo("CREATED");
        assertThat(entry.currentApproval()).isTrue();
        var cmd=correction(approved.revision());
        revoke(reviewer,entry,cmd);revoke(reviewer,entry,cmd);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_identity WHERE tenant_id=? AND store_id=?",Integer.class,tenant,approved.resultStoreId())).isZero();
        assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(after_data,'$.poiId')) FROM crm_store_event WHERE tenant_id=? AND id=?",String.class,tenant,entry.eventId())).isEqualTo(updated.requestId().replace("-",""));
        assertThat(store.leads(reviewer,true,1,20,null,null).items()).extracting(Lead::id).containsExactly(first.id());
        assertThat(store.list(national("crm:pool:public-read","2"),query("PUBLIC",null)).items()).isEmpty();
        assertThat(store.leadEvents(reviewer,first.id())).extracting(Event::type)
                .containsExactly("SUBMITTED","REJECTED","RESUBMITTED","APPROVED","APPROVAL_REVOKED");
        assertThat(store.reviewHistory(reviewer,historyFilter(null)).total()).isEqualTo(3);
        assertThat(store.reviewHistory(reviewer,historyFilter("APPROVED")).items().getFirst().currentApproval()).isFalse();
        var pending=store.leads(reviewer,true,1,20,null,null).items().getFirst();
        inTx(()->store.review(reviewer,pending.id(),new Review(UUID.randomUUID().toString(),pending.revision(),true,"重新通过",null,true)));
        assertThatThrownBy(()->revoke(reviewer,entry,correction(approved.revision()))).isInstanceOf(StateConflictException.class);
    }
    @Test void revokeLinkKeepsExistingBusinessAndHonoursHistoryScope(){
        var existing=admit(poi("B_LINK","已有门店","杭州路68号"));
        claim(existing.storeId(),national("crm:pool:claim","2"));
        var reviewer=national("crm:lead:review","1");
        var proposed=inTx(()->submitRecognized(national("crm:lead:create","3"),new LeadCommand(UUID.randomUUID().toString(),
                "人工关联店","短地址","330105",BigDecimal.ONE,BigDecimal.ONE,null)));
        var approved=inTx(()->store.review(reviewer,proposed.id(),new Review(UUID.randomUUID().toString(),proposed.revision(),true,"核实同店",existing.storeId(),false)));
        var filter=new ReviewFilter(1,10,"人工","APPROVED","account-3","account-1",null,null);
        var entry=store.reviewHistory(reviewer,filter).items().getFirst();
        assertThat(entry.admission()).isEqualTo("LINKED");
        var outside=scope("crm:lead:review","1",List.of(self("620100")),false,List.of(),Map.of());
        assertThat(store.reviewHistory(outside,filter).total()).isZero();
        assertThatThrownBy(()->revoke(outside,entry,correction(approved.revision()))).isInstanceOf(AuthorizationDeniedException.class);
        revoke(reviewer,entry,correction(approved.revision()));
        var original=store.detail(national("crm:store:library-read","2"),existing.storeId());
        assertThat(original.recordStatus()).isEqualTo("ACTIVE");
        assertThat(original.ownerEmployeeId()).isEqualTo("2");
    }
    @Test void activeAccountPreventsDeletionEvenWithNoOrdersButRevokedAuditDoesNotBlockIt(){
        String id=create("330105","已归店未成交");
        var manager=national("crm:store:manage","1");
        var original=store.detail(manager,id);
        var removal=correction(original.revision());
        jdbc.update("""
                INSERT INTO crm_source_store_link(tenant_id,id,connector_id,source_system,binding_id,source_object_id,
                  source_code,customer_id,customer_code,historical_codes,store_id,branch_key,run_id,match_source_id,
                  evidence_version,effective_from,effective_to,status,revision,approved_by,approved_at,approval_reason)
                VALUES(?,UUID(),UUID_TO_BIN(UUID()),'DINGHUOBAO',UUID_TO_BIN(UUID()),'0017','D-18',12,'C-11',
                  JSON_ARRAY(),?,'',UUID(),NULL,REPEAT('a',64),0,253402300799999,'ACTIVE',1,UUID(),NOW(),'测试')
                """,tenant,id);
        assertThat(store.storeImpact(manager,id).business()).contains("已关联订货宝客户");
        assertThatThrownBy(()->inTx(()->{store.archive(manager,id,false,removal);return null;}))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("已关联订货宝客户");
        assertThat(store.detail(manager,id).recordStatus()).isEqualTo("ACTIVE");
        jdbc.update("UPDATE crm_source_store_link SET status='REVOKED',revision=revision+1 WHERE tenant_id=? AND store_id=?",tenant,id);
        assertThat(store.storeImpact(manager,id).business()).isEmpty();
        inTx(()->{store.archive(manager,id,false,removal);return null;});
        assertThat(store.detail(national("crm:store:library-read","1"),id).recordStatus()).isEqualTo("DELETED");
    }

    @Test void archiveRestorePreservesIdentityAndRejectsUsedStoresAndStaleRevisions(){
        String id=create("330105","单独删除测试店");
        var manager=national("crm:store:manage","1");
        var library=national("crm:store:library-read","1");
        var original=store.detail(manager,id);
        var removal=correction(original.revision());
        inTx(()->{store.archive(manager,id,false,removal);store.archive(manager,id,false,removal);return null;});
        assertThat(store.list(library,query("ALL",null)).items()).isEmpty();
        assertThat(store.detail(library,id).recordStatus()).isEqualTo("DELETED");
        assertThat(store.list(library,workQuery("ALL",null,"DELETED",null,null)).items()).extracting(Row::id).containsExactly(id);
        assertThatThrownBy(()->inTx(()->{store.archive(manager,id,true,correction(original.revision()));return null;})).isInstanceOf(StateConflictException.class);
        var restore=correction(store.detail(library,id).revision());
        inTx(()->{store.archive(manager,id,true,restore);return null;});
        assertThat(store.detail(manager,id).recordStatus()).isEqualTo("ACTIVE");
        claim(id,national("crm:pool:claim","2"));
        var entry=store.reviewHistory(national("crm:lead:review","1"),historyFilter("APPROVED")).items().getFirst();
        assertThatThrownBy(()->revoke(national("crm:lead:review","1"),entry,correction(entry.lead().revision())))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("客户归属");
        assertThat(store.storeImpact(manager,id).business()).contains("客户归属 1 条");
        assertThatThrownBy(()->inTx(()->{store.archive(manager,id,false,correction(store.detail(manager,id).revision()));return null;}))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("客户归属");
    }
    void claim(String id,StoreScope scope){long revision=store.detail(scope,id).revision();inTx(()->{store.claim(scope,id,new Claim(UUID.randomUUID().toString(),revision));return null;});}

    Query workQuery(String view,String pool,String status,String phase,String protection){
        return new Query(view,null,null,null,null,null,null,null,null,null,null,20,null,pool,status,phase,protection);
    }
    @Test void similarProposalOnlyShowsAuthorizedPublicStoresFromTheSelectedCounty() throws Exception {
        var refs=mock(StoreReferenceClient.class);
        var maps=mock(StorePoiClient.class);
        var permissions=Set.of("crm:lead:create","crm:pool:public-read");
        when(refs.access("crm:lead:create")).thenReturn(new StoreAccessView(tenant,"account-2","crm:lead:create",1,
                "2","E2","测试员工","10",permissions,List.of(self("330100")),false,List.of()));
        when(refs.divisions()).thenReturn(CATALOG);
        var service=new StorePoolService(refs,null,store,maps,null,null);
        create("330105","星球");
        create("330105","星球俱乐部");
        create("330105","星球台球");
        create("330105","星球台球俱乐部");
        create("330105","星球超市");
        create("330105","火星球台球");
        create("330106","星球台球俱乐部（邻区店）");
        var held=create("330105","星球台球（已认领店）");
        claim(held,national("crm:pool:claim","3"));
        var mvc=MockMvcBuilders.standaloneSetup(new StorePoolController(service)).build();
        var response=mvc.perform(get("/api/v1/crm/stores/intake/similar")
                .param("name"," 星球台球俱乐部 ").param("areaCode","330105"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        var mapper=new ObjectMapper();
        var rows=mapper.treeToValue(mapper.readTree(response.getContentAsByteArray()).get("data"),SearchMatch[].class);
        assertThat(rows).extracting(SearchMatch::name).containsExactlyInAnyOrder("星球","星球台球","星球俱乐部","星球台球俱乐部");
        assertThat(rows[0].name()).isEqualTo("星球台球俱乐部");
        assertThat(rows).allMatch(row->"PUBLIC".equals(row.state()) && row.storeId()!=null);
        assertThat(store.similarStores(national("crm:lead:create","2"),"330105",List.of("星球"))).isEmpty();
        assertThatThrownBy(()->service.similarStores("星球","330100")).isInstanceOf(com.rigour.shared.core.exception.RequestValidationException.class);
        assertThatThrownBy(()->service.similarMap("星球","330203")).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        org.mockito.Mockito.verifyNoInteractions(maps);
    }
    @Test void companyDirectoryLookupAndPendingLeadsUseScopedBrandMatchesBeforePagination() {
        var reader=hangzhou("crm:pool:public-read","2");
        var creator=hangzhou("crm:lead:create","2");
        var iron=create("330105","小铁24h自助台球（西门店）");
        create("330105","小铁便利店");
        create("330203","小铁台球（宁波店）");
        var digits=create("330105","肆玖桌球");
        create("330105","149台球");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),"四十九自助台球","短地址","330105",BigDecimal.ONE,BigDecimal.ONE,null);
        inTx(()->submitRecognized(creator,proposal));
        assertThat(store.companySearch(reader,"小铁台球","330100",1)).extracting(SearchMatch::storeId).containsExactly(iron);
        assertThat(store.companySearch(reader,"小铁台球","330100",2)).isEmpty();
        assertThat(store.companySearch(reader,"49台球","330100",1)).extracting(SearchMatch::state)
                .containsExactlyInAnyOrder("PUBLIC","PENDING");
        assertThat(store.lookup(creator,"小铁台球","330100")).extracting(StoreMatch::id).containsExactly(iron);
        assertThat(store.lookup(creator,"49台球","330100")).extracting(StoreMatch::id).containsExactly(digits);
        claim(digits,national("crm:pool:claim","3"));
        assertThat(store.lookup(creator,"49台球","330100")).isEmpty();
        assertThat(store.companySearch(reader,"49台球","330100",1)).extracting(SearchMatch::state)
                .containsExactlyInAnyOrder("HELD","PENDING");
        assertThat(store.companySearch(reader,"49台球","330100",1)).allMatch(row -> row.location() == null && row.publicCard() == null);
    }
    @Test void privateStoreWithoutMapIdentityReturnsOwnershipButNoDetailId() {
        String id=create("330105","桥边测试门店");
        var reader=hangzhou("crm:pool:public-read","2");
        assertThat(store.companySearch(reader,"桥边","330100",1)).singleElement().satisfies(m->{
            assertThat(m.storeId()).isEqualTo(id); assertThat(m.state()).isEqualTo("PUBLIC");
            assertThat(m.location().areaCode()).isEqualTo(m.areaCode());
            assertThat(m.location().coordinateSystem()).isEqualTo("GCJ02");
            assertThat(m.location().longitude()).isEqualByComparingTo("120.1234567");
            assertThat(m.location().latitude()).isEqualByComparingTo("30.1234567");
            var detail = store.detail(reader, id);
            assertThat(m.publicCard()).isEqualTo(new PublicCard(detail.revision(), detail.businessStatus(),
                    detail.cooldownUntil(), detail.claimBlockedReason(), detail.provinceName(), detail.cityName(), detail.countyName()));
        });
        assertThat(store.companySearch(hangzhou("crm:lead:create","2"),"桥边","330100",1))
                .singleElement().satisfies(m -> {assertThat(m.storeId()).isNull(); assertThat(m.location()).isNull();assertThat(m.publicCard()).isNull();});
        claim(id,national("crm:pool:claim","3"));
        assertThat(store.companySearch(reader,"桥边","330100",1)).singleElement().satisfies(m->{
            assertThat(m.state()).isEqualTo("HELD"); assertThat(m.storeId()).isNull(); assertThat(m.poiId()).isNull();
            assertThat(m.location()).isNull();
            assertThat(m.ownership().ownerCode()).isNotBlank(); assertThat(m.ownership().deadlineAt()).isNotNull();
        });
        assertThat(store.companySearch(reader,"桥边","330106",1)).isEmpty();
    }
    @Test void reviewerMayHandleDescendantSubmissionsButNotOwnSiblingOrUnknownLegacyDepartment() {
        var creator=hangzhou("crm:lead:create","2");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),"组织核验店","短地址","330105",BigDecimal.ONE,BigDecimal.ONE,null);
        var lead=inTx(()->submitRecognized(creator,proposal));
        var team=new StoreAccessView.Grant("DEPARTMENT",List.of("9","10","11"),false,false,List.of());
        var parent=scope("crm:lead:review","1",List.of(team),false,List.of(),Map.of());
        var sibling=scope("crm:lead:review","3",List.of(new StoreAccessView.Grant("DEPARTMENT",List.of("12"),false,false,List.of())),false,List.of(),Map.of());
        var self=scope("crm:lead:review","2",List.of(team),false,List.of(),Map.of());
        for (var denied : List.of(self,sibling)) {
            assertThat(store.leads(denied,true,1,20,null,null).items()).isEmpty();
            assertThatThrownBy(()->store.storefrontPhoto(denied,lead.id())).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->store.leadEvents(denied,lead.id())).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(()->inTx(()->store.review(denied,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),false,"需核验")))).isInstanceOf(AuthorizationDeniedException.class);
        }
        assertThat(store.leads(parent,true,1,20,null,null).items()).extracting(Lead::id).containsExactly(lead.id());
        assertThat(store.storefrontPhoto(parent,lead.id())).isNotNull();
        jdbc.update("UPDATE crm_store_lead SET submitter_department_id=NULL WHERE tenant_id=? AND id=?",tenant,lead.id());
        assertThat(store.leads(parent,true,1,20,null,null).items()).isEmpty();
        assertThat(store.leads(national("crm:lead:review","1"),true,1,20,null,null).items()).hasSize(1);
    }

    @Test void intakeMatchReusesExactStoreAndNeverDisclosesAnotherOwnersId() {
        String id=create("330105","开发查重店");
        var own=national("crm:lead:create","2");
        var access=own.access();
        var readable=new StoreScope(new StoreAccessView(access.tenantId(),access.userId(),access.action(),1,"2","E2","销售","10",Set.of("crm:lead:create","crm:pool:public-read","crm:pool:private-read"),access.grants(),false,List.of()),CATALOG,Map.of());
        var poi=new Poi("BNEW","开发查重店","测试地址开发查重店",null,"080113","330105",new BigDecimal("120.1"),new BigDecimal("30.1"));
        assertThat(store.intakeCandidates(readable,List.of(poi)).getFirst().storeId()).isEqualTo(id);
        assertThat(store.intakeCandidates(readable,List.of(poi)).getFirst().state()).isEqualTo("PUBLIC");
        var mixed=store.intakeCandidates(readable,List.of(poi,new Poi("B02","不重复","不同地址",null,"080113","330105",new BigDecimal("120.1"),new BigDecimal("30.1")),new Poi("B03",poi.name(),"改地址",null,"080113",poi.areaCode(),poi.longitude(),poi.latitude())));
        assertThat(mixed).extracting(IntakeCandidate::state).containsExactly("PUBLIC","NEW","NEW");
        assertThat(mixed.get(0).creationSource()).isEqualTo("MANUAL");
        assertThat(mixed.get(2).storeId()).isNull();
        claim(id,national("crm:pool:claim","2"));
        assertThat(store.intakeCandidates(readable,List.of(poi)).getFirst().state()).isEqualTo("MINE");
        var hidden=store.intakeCandidates(national("crm:lead:create","3"),List.of(poi)).getFirst();
        assertThat(hidden.state()).isEqualTo("HELD");assertThat(hidden.storeId()).isNull();
        assertThat(hidden.ownership().deadlineAt().getEpochSecond()).isEqualTo(store.detail(readable,id).deadlineAt().getEpochSecond());
        assertThat(store.intakeCandidates(readable,List.of(new Poi("B02","不重复","不同地址",null,"080113","330105",new BigDecimal("120.1"),new BigDecimal("30.1")))).getFirst().state()).isEqualTo("NEW");
    }
    @Test void intakeBatchDeduplicatesExactMatchesWithoutSendingOtherBranchesForReview() {
        var poi=poi("BDUAL","双键门店","独立地址");
        String id=admit(poi).storeId();
        var base=national("crm:lead:create","2").access();
        var scope=new StoreScope(new StoreAccessView(base.tenantId(),base.userId(),base.action(),1,"2","E2","销售","10",Set.of("crm:lead:create","crm:pool:public-read"),base.grants(),false,List.of()),CATALOG,Map.of());
        create("330106","西湖疑似店");
        var suspected=new Poi("BOTHER","西湖疑似店","新地址",null,"080113","330106",new BigDecimal("120.1"),new BigDecimal("30.1"));
        var rows=store.intakeCandidates(scope,List.of(poi,suspected));
        assertThat(rows).extracting(IntakeCandidate::state).containsExactly("PUBLIC","NEW");
        assertThat(rows.getFirst().storeId()).isEqualTo(id);
        assertThat(store.intakeCandidates(scope,List.of())).isEmpty();
        create("330105","另一精确店");
        var conflicting=new Poi(poi.id(),"另一精确店","测试地址另一精确店",null,poi.typeCode(),poi.areaCode(),poi.longitude(),poi.latitude());
        var conflict=store.intakeCandidates(scope,List.of(conflicting)).getFirst();
        assertThat(conflict.state()).isEqualTo("UNAVAILABLE");
        assertThat(conflict.storeId()).isNull();
        var sharedAddress=new Poi("BDISTINCT","别名新店",poi.address(),null,poi.typeCode(),poi.areaCode(),poi.longitude(),poi.latitude());
        assertThat(store.intakeCandidates(scope,List.of(sharedAddress)).getFirst().state()).isEqualTo("NEW");
        jdbc.update("UPDATE crm_store_identity SET status_code='INACTIVE' WHERE tenant_id=? AND store_id=?",tenant,id);
        var retired=store.intakeCandidates(scope,List.of(poi)).getFirst();
        assertThat(retired.state()).isEqualTo("UNAVAILABLE");
        assertThat(retired.storeId()).isNull();
    }
    @Test void leadDetailRequiresSameTenantSubmitterAndAuthorizedArea() {
        var creator=hangzhou("crm:lead:create","2");
        var lead=inTx(()->submitRecognized(creator,new LeadCommand(UUID.randomUUID().toString(),"本人提报","地址","330105",new BigDecimal("120.1"),new BigDecimal("30.1"),null)));
        assertThat(store.lead(hangzhou("crm:lead:read","2"),lead.id()).id()).isEqualTo(lead.id());
        assertThatThrownBy(()->store.lead(national("crm:lead:read","3"),lead.id())).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void recentSubmittedVisitIsVisibleWithoutPretendingItIsEffectiveAndResetsOnReclaim(){
        String id=create("330105","待核验门店");
        claim(id,national("crm:pool:claim","2"));
        var reader=national("crm:pool:private-read","2");
        var original=store.detail(reader,id);
        assertThat(original.lastSubmittedVisitAt()).isNull();
        jdbc.update("""
                INSERT INTO crm_visit(id,tenant_id,created_at,updated_at,created_by,updated_by,store_id,ownership_id,
                salesperson_id,status_code,visited_at,accepted_at,checkin_accepted_at,submitted_at,
                checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,request_id)
                VALUES(9001,?,NOW(6),NOW(6),'test','test',?,?,2,'SUBMITTED',NOW(6),NOW(6),NOW(6),NOW(6),120,30,'GCJ02',0,'{}','test','visit-test')
                """,tenant,id,original.currentOwnershipId());
        var pending=store.list(reader,query("PRIVATE",null)).items().getFirst();
        assertThat(pending.lastSubmittedVisitAt()).isNotNull();
        assertThat(pending.lastSubmittedVisitStatus()).isEqualTo("PROCESSING");
        assertThat(pending.lastVisitAt()).isNull();
        assertThat(pending.validVisitCount()).isEqualTo(original.validVisitCount());
        jdbc.update("UPDATE crm_visit SET status_code='INVALID' WHERE tenant_id=? AND id=9001",tenant);
        assertThat(store.detail(reader,id).lastSubmittedVisitStatus()).isEqualTo("INVALID");
        jdbc.update("UPDATE crm_visit SET submitted_at=NULL WHERE tenant_id=? AND id=9001",tenant);
        assertThat(store.detail(reader,id).lastSubmittedVisitAt()).isNull();
        jdbc.update("UPDATE crm_visit SET submitted_at=NOW(6) WHERE tenant_id=? AND id=9001",tenant);
        inTx(()->{store.release(national("crm:pool:release","2"),id,new Release(UUID.randomUUID().toString(),store.detail(reader,id).revision(),"重新分配"));return null;});
        claim(id,national("crm:pool:claim","3"));
        assertThat(store.detail(national("crm:pool:private-read","3"),id).lastSubmittedVisitAt()).isNull();
    }

    @Test void libraryIncludesInactiveArchivesButOperationalViewsAndClaimsDoNot(){
        String publicId=create("330105","公海档案"),privateId=create("330105","私海档案"),closed=create("330105","停业档案");
        claim(privateId,hangzhou("crm:pool:claim","2"));
        jdbc.update("UPDATE crm_store_master SET record_status='CLOSED' WHERE tenant_id=? AND id=?",tenant,closed);
        jdbc.update("UPDATE crm_store_summary SET record_status='CLOSED' WHERE tenant_id=? AND store_id=?",tenant,closed);
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED' WHERE tenant_id=? AND store_id=?",tenant,publicId);
        for(String action:List.of("crm:store:library-read","crm:store:manage")) {
            var admin=national(action,"1");
            assertThat(store.list(admin,query("ALL",null)).total()).isEqualTo(3);
            assertThat(store.list(admin,workQuery("ALL","PRIVATE",null,null,null)).items()).extracting(Row::id).containsExactly(privateId);
            var closedQuery=workQuery("ALL",null,"CLOSED",null,null);
            assertThat(store.list(admin,closedQuery).items()).extracting(Row::id).containsExactly(closed);
            assertThat(store.map(admin,closedQuery,Set.of(),new MapWindow(null,null,null,null,4d)).total()).isEqualTo(1);
            assertThat(store.detail(admin,closed).claimBlockedReason()).contains("非正常");
        }
        assertThat(store.list(national("crm:pool:public-read","2"),query("PUBLIC",null)).items()).extracting(Row::id).containsExactly(publicId);
        assertThat(store.list(national("crm:store:cooperation-read","2"),query("COOPERATED",null)).items()).extracting(Row::id).containsExactly(publicId);
        assertThatThrownBy(()->claim(closed,hangzhou("crm:pool:claim","2"))).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(store.list(hangzhou("crm:pool:private-read","2"),query("MINE",null)).items()).extracting(Row::id).containsExactly(privateId);
    }
    @Test void privateFollowupFiltersSeparateDeadlinesAndReviewHoldsAndRespectOwnership(){
        String soon=create("330105","即将到期"),overdue=create("330105","已到期"),held=create("330105","核验中"),other=create("330105","同城他人私海");
        for(String id:List.of(soon,overdue,held))claim(id,hangzhou("crm:pool:claim","2"));
        claim(other,hangzhou("crm:pool:claim","3"));
        jdbc.update("UPDATE crm_store_summary SET phase='FOLLOW_UP',deadline_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 2 HOUR) WHERE tenant_id=? AND store_id=?",tenant,soon);
        jdbc.update("UPDATE crm_store_summary SET deadline_at=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 HOUR) WHERE tenant_id=? AND store_id IN (?,?)",tenant,overdue,held);
        jdbc.update("UPDATE crm_store_ownership SET hold_reason='PENDING_REVIEW' WHERE tenant_id=? AND store_id=? AND ended_at IS NULL",tenant,held);
        var scope=hangzhou("crm:pool:private-read","2");
        assertThat(store.list(scope,workQuery("MINE",null,null,"FOLLOW_UP","DUE_SOON")).items()).extracting(Row::id).containsExactly(soon);
        assertThat(store.list(scope,workQuery("MINE",null,null,null,"OVERDUE")).items()).extracting(Row::id).containsExactly(overdue);
        assertThat(store.list(scope,workQuery("MINE",null,null,null,"HELD")).items()).extracting(Row::id).containsExactly(held);
        assertThat(store.list(scope,workQuery("MINE","PUBLIC",null,null,null)).total()).isZero();
        assertThat(store.map(scope,workQuery("MINE",null,null,null,"DUE_SOON"),Set.of(),new MapWindow(null,null,null,null,4d)).total()).isEqualTo(1);
    }

    @Test void nationwideAndCityScopesFilterRowsCountsDetailsAndOptions(){
        String hz=create("330105","杭州门店"),lz=create("620102","兰州门店");
        var all=store.list(national("crm:pool:public-read","1"),query("PUBLIC",null));assertThat(all.total()).isEqualTo(2);
        var user=hangzhou("crm:pool:public-read","2");
        assertThat(store.list(user,query("PUBLIC",null)).items()).extracting(Row::id).containsExactly(hz);
        assertThat(store.list(user,query("PUBLIC","620100")).total()).isZero();
        assertThatThrownBy(()->store.detail(user,lz)).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(user.context().scopeLabel()).isEqualTo("杭州市");
        assertThat(user.context().areas()).extracting(Area::code).doesNotContain("620000","620100","620102");
        assertThat(national("crm:pool:public-read","1").context().national()).isTrue();
    }
    @Test void personalCeilingCannotBeRemovedByClearingFiltersOrNationalRole(){
        create("330105","杭州");create("620102","兰州");
        var capped=scope("crm:pool:public-read","1",List.of(nationalGrant()),true,List.of(new StoreAccessView.Area(VERSION,"330100")),Map.of());
        assertThat(store.list(capped,query("PUBLIC",null)).total()).isEqualTo(1);
        assertThat(capped.context().national()).isFalse();
        var empty=scope("crm:pool:public-read","1",List.of(nationalGrant()),true,List.of(),Map.of());
        assertThat(store.list(empty,query("PUBLIC",null)).total()).isZero();
    }
    @Test void selfHangzhouAndTeamNanjingDoNotBecomeTeamHangzhou(){
        String hz=create("330105","杭州团队店"),nj=create("320102","南京团队店");
        claim(hz,national("crm:pool:claim","2"));claim(nj,national("crm:pool:claim","2"));
        var team=new StoreAccessView.Grant("DEPARTMENT",List.of("20"),false,false,List.of(new StoreAccessView.Area(VERSION,"320100")));
        var user=scope("crm:pool:team-read","1",List.of(self("330100"),team),false,List.of(),Map.of("20:false",List.of("E2")));
        assertThat(store.list(user,query("TEAM",null)).items()).extracting(Row::id).containsExactly(nj);
        assertThatThrownBy(()->store.detail(user,hz)).isInstanceOf(AuthorizationDeniedException.class);
    }
    @Test void publicReadCannotFetchOwnedStoreEvenWhenOwnerMatches(){
        String id=create("330105","私海可见性");claim(id,hangzhou("crm:pool:claim","2"));
        assertThatThrownBy(()->store.detail(hangzhou("crm:pool:public-read","2"),id)).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(store.detail(hangzhou("crm:pool:private-read","2"),id).poolType()).isEqualTo("PRIVATE");
    }
    @Test void simultaneousClaimsHaveExactlyOneWinnerAndNoOrphanedSummary()throws Exception{
        String id=create("330105","并发认领");var start=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)){
            var results=new ArrayList<Future<Boolean>>();
            for(String owner:List.of("2","3"))results.add(executor.submit(()->{start.await();try{inTx(()->{store.claim(hangzhou("crm:pool:claim",owner),id,new Claim(UUID.randomUUID().toString(),1));return null;});return true;}catch(StateConflictException | AuthorizationDeniedException e){return false;}}));
            start.countDown();int wins=0;for(var r:results)if(r.get(15,TimeUnit.SECONDS))wins++;assertThat(wins).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_ownership WHERE tenant_id=? AND store_id=? AND ended_at IS NULL",Integer.class,tenant,id)).isEqualTo(1);
        assertThat(store.list(national("crm:pool:public-read","1"),query("PUBLIC",null)).total()).isZero();
    }
    @Test void releasePreservesCooperationAndOldOwnershipButBlocksSameEmployeeFor48Hours(){
        String id=create("330105","合作老客户");var a=hangzhou("crm:pool:claim","2");claim(id,a);
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED',customer_tier='C',activity_status='DORMANT',last_order_at='2025-01-01 00:00:00' WHERE tenant_id=? AND store_id=?",tenant,id);
        var own=store.detail(a,id);
        inTx(()->{store.release(hangzhou("crm:pool:release","2"),id,new Release(UUID.randomUUID().toString(),own.revision(),"主动退回"));return null;});
        var publicRow=store.detail(a,id);
        assertThat(publicRow.cooperationStatus()).isEqualTo("COOPERATED");assertThat(publicRow.customerTier()).isEqualTo("C");assertThat(publicRow.claimBlockedReason()).isEqualTo("本人冷却中");
        var same = store.companySearch(hangzhou("crm:pool:public-read","2"),"合作老客户","330100",1).getFirst().publicCard();
        assertThat(same.claimBlockedReason()).isEqualTo(publicRow.claimBlockedReason());
        assertThat(same.cooldownUntil()).isEqualTo(publicRow.cooldownUntil());
        assertThat(store.companySearch(hangzhou("crm:pool:public-read","3"),"合作老客户","330100",1)
                .getFirst().publicCard().claimBlockedReason()).isNull();
        assertThatThrownBy(()->inTx(()->{store.claim(a,id,new Claim(UUID.randomUUID().toString(),publicRow.revision()));return null;})).isInstanceOf(StateConflictException.class);
        var b=hangzhou("crm:pool:claim","3");claim(id,b);
        var history=store.ownerships(b,id);assertThat(history).hasSize(2);assertThat(history.getFirst().phase()).isEqualTo("FIRST_VISIT");assertThat(history.get(1).ownerEmployeeId()).isEqualTo("2");
        assertThat(jdbc.queryForObject("SELECT TIMESTAMPDIFF(HOUR,ended_at,cooldown_until) FROM crm_store_ownership WHERE tenant_id=? AND store_id=? AND owner_employee_id=2",Integer.class,tenant,id)).isEqualTo(48);
    }
    @Test void retryingAClaimIsIdempotentAndCannotReuseAnotherStoreRequest(){
        String id=create("330105","幂等门店"),other=create("330105","另一门店");var scope=hangzhou("crm:pool:claim","2");var c=new Claim(UUID.randomUUID().toString(),1);
        inTx(()->{store.claim(scope,id,c);return null;});inTx(()->{store.claim(scope,id,c);return null;});
        assertThat(store.ownerships(scope,id)).hasSize(1);
        assertThatThrownBy(()->inTx(()->{store.claim(scope,other,c);return null;})).isInstanceOf(StateConflictException.class);
    }
    @Test void locationCorrectionUpdatesProjectionAndRetainsOwnershipWithPoiHistory() {
        String id=create("330105","地区纠错");claim(id,national("crm:pool:claim","2"));
        var scope=national("crm:store:manage","1");var old=store.detail(scope,id);
        var location=new Location("620102",new BigDecimal("103.82"),new BigDecimal("36.06"),"GCJ02");
        inTx(()->{store.update(scope,id,new Update(old.revision(),UUID.randomUUID().toString(),old.name(),"核实地址",old.publicPhone(),null,"纠正错误地区",location,"BTEST001"));return null;});
        var after=store.detail(scope,id);
        assertThat(after.areaCode()).isEqualTo("620102");
        assertThat(after.regionCode()).isEqualTo("NORTHWEST");
        assertThat(after.provinceName()).isEqualTo("甘肃省");
        assertThat(after.cityName()).isEqualTo("兰州市");
        assertThat(after.longitude()).isEqualByComparingTo("103.82");
        assertThat(after.ownerEmployeeId()).isEqualTo(old.ownerEmployeeId());
        assertThat(after.currentOwnershipId()).isEqualTo(old.currentOwnershipId());
        assertThat(after.primaryPoi()).isEqualTo("BTEST001");
        assertThat(store.list(scope,query("ALL","330100")).total()).isZero();
        assertThat(store.list(scope,query("ALL","620100")).total()).isEqualTo(1);
        var event=store.events(scope,id).getFirst();
        assertThat(event.beforeData()).contains("330105");
        assertThat(event.afterData()).contains("620102","103.82","BTEST001","GCJ02");
        inTx(()->{store.update(scope,id,new Update(after.revision(),UUID.randomUUID().toString(),after.name(),after.address(),null,null,"更正POI",location,"BTEST002"));return null;});
        assertThat(jdbc.queryForObject("SELECT status_code FROM crm_store_identity WHERE tenant_id=? AND external_id='BTEST001'",String.class,tenant)).isEqualTo("INACTIVE");
        assertThat(store.detail(scope,id).primaryPoi()).isEqualTo("BTEST002");
    }
    @Test void duplicatePoiRollsBackLocationAndPreservesBothStores() {
        String first=create("330105","已匹配门店"),second=create("330105","待匹配门店");
        var scope=national("crm:store:manage","1");var a=store.detail(scope,first);var b=store.detail(scope,second);
        var location=new Location("330105",new BigDecimal("120.1"),new BigDecimal("30.2"),"GCJ02");
        inTx(()->{store.update(scope,first,new Update(a.revision(),UUID.randomUUID().toString(),a.name(),a.address(),null,null,"确认",location,"BTESTDUP"));return null;});
        var otherLocation=new Location("620102",new BigDecimal("103.8"),new BigDecimal("36.0"),"GCJ02");
        assertThatThrownBy(()->inTx(()->{store.update(scope,second,new Update(b.revision(),UUID.randomUUID().toString(),"不应保存","新地址",null,null,"重复测试",otherLocation,"BTESTDUP"));return null;}))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("已关联");
        var unchanged=store.detail(scope,second);
        assertThat(unchanged.name()).isEqualTo(b.name());assertThat(unchanged.areaCode()).isEqualTo(b.areaCode());
        assertThat(unchanged.revision()).isEqualTo(b.revision());assertThat(unchanged.primaryPoi()).isNull();
        assertThat(store.detail(scope,first).primaryPoi()).isEqualTo("BTESTDUP");
    }
    @Test void profileChangesPersistActorsTimestampsAndBeforeAfterEvidence(){
        String id=create("330105","原名称");var scope=national("crm:store:manage","1");var before=store.detail(scope,id);
        inTx(()->{store.update(scope,id,new Update(before.revision(),UUID.randomUUID().toString(),"新名称","新地址","0571-12345678",null,"实地核实更名"));return null;});
        var after=store.detail(scope,id);assertThat(after.name()).isEqualTo("新名称");assertThat(after.createdAt()).isEqualTo(before.createdAt());assertThat(after.createdBy()).isEqualTo("account-1");
        assertThat(after.updatedAt()).isNotNull();assertThat(after.revision()).isEqualTo(before.revision()+1);
        var event=store.events(scope,id).getFirst();assertThat(event.beforeData()).contains("原名称");assertThat(event.afterData()).contains("新名称");assertThat(event.reason()).isEqualTo("实地核实更名");
    }
    @Test void duplicateManualStoreCannotBeAdmittedAgain(){
        create("330105","重复门店");
        assertThat(inTx(()->store.submit(national("crm:lead:create","1"),new LeadCommand(UUID.randomUUID().toString(),"重复门店","测试地址重复门店","330105",BigDecimal.ONE,BigDecimal.ONE,null),SIGN_PHOTO,MATCHED,LeadMapCheck.missing())).status()).isEqualTo("REJECTED");
    }
    @Test void differentTenantsAndUnknownAdministrativeVersionsAreDenied(){
        String id=create("330105","租户门店");tenant=UUID.randomUUID().toString();
        assertThat(store.list(national("crm:pool:public-read","1"),query("PUBLIC",null)).total()).isZero();
        assertThatThrownBy(()->store.detail(national("crm:pool:public-read","1"),id)).isInstanceOf(AuthorizationDeniedException.class);
        var stale=scope("crm:pool:public-read","1",List.of(new StoreAccessView.Grant("SELF",List.of(),false,false,List.of(new StoreAccessView.Area("OLD","330100")))),false,List.of(),Map.of());
        assertThat(stale.context().areas()).isEmpty();
    }
    private PunchStoreReferences.Point punchAt(Instant when) {
        return new PunchStoreReferences.Point(UUID.randomUUID(), new BigDecimal("120.1234567"),
                new BigDecimal("30.1234567"), BigDecimal.TEN, when);
    }

    @Test void punchReferencesCombineOnlyVisiblePublicAndOwnStoresWithinTenantAndArea() {
        create("330105","可见公海");
        create("330203","异地公海");
        String mine=create("330105","本人私海"), other=create("330105","他人私海");
        claim(mine,hangzhou("crm:pool:claim","2"));
        claim(other,hangzhou("crm:pool:claim","3"));
        var point=punchAt(Instant.now().plusSeconds(60));
        var pub=hangzhou("crm:pool:public-read","2");
        var own=hangzhou("crm:pool:private-read","2");
        assertThat(store.punchCandidates(Map.of("PUBLIC",pub),point))
                .extracting(AddressCandidate::name).containsExactly("可见公海");
        assertThat(store.punchCandidates(Map.of("MINE",own),point))
                .extracting(AddressCandidate::name).containsExactly("本人私海");
        assertThat(store.punchCandidates(Map.of("PUBLIC",pub,"MINE",own),point))
                .extracting(AddressCandidate::name).containsExactlyInAnyOrder("可见公海","本人私海");
        var limited=scope("crm:store:library-read","2",List.of(nationalGrant()),true,
                List.of(new StoreAccessView.Area(VERSION,"330100")),Map.of());
        assertThat(store.punchCandidates(Map.of("ALL",limited),point)).extracting(AddressCandidate::name)
                .containsExactlyInAnyOrder("可见公海","本人私海","他人私海");
        tenant=UUID.randomUUID().toString();
        assertThat(store.punchCandidates(Map.of("ALL",national("crm:store:library-read","2")),point)).isEmpty();
    }

    @Test void punchReferencesCheckLivePrivateOwnershipForBothPersonalAndTeamViews() {
        String id=create("330105","归属变更门店");
        claim(id,hangzhou("crm:pool:claim","2"));
        var mine=Map.of("MINE",hangzhou("crm:pool:private-read","2"));
        var team=Map.of("TEAM",national("crm:pool:team-read","4"));
        var library=Map.of("ALL",national("crm:store:library-read","4"));
        var point=punchAt(Instant.now().plusSeconds(60));
        for (var view:List.of(mine,team)) assertThat(store.punchCandidates(view,point)).hasSize(1);
        jdbc.update("UPDATE crm_store_summary SET deadline_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE tenant_id=? AND store_id=?",tenant,id);
        for (var view:List.of(mine,team)) assertThat(store.punchCandidates(view,point)).isEmpty();
        jdbc.update("UPDATE crm_store_summary SET deadline_at=UTC_TIMESTAMP(6)+INTERVAL 1 HOUR WHERE tenant_id=? AND store_id=?",tenant,id);
        jdbc.update("UPDATE crm_store_ownership SET deadline_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE tenant_id=? AND store_id=?",tenant,id);
        for (var view:List.of(mine,team)) assertThat(store.punchCandidates(view,point)).isEmpty();
        assertThat(store.punchCandidates(library,point)).hasSize(1);
        jdbc.update("UPDATE crm_store_ownership SET hold_reason='PENDING_REVIEW' WHERE tenant_id=? AND store_id=?",tenant,id);
        for (var view:List.of(mine,team)) assertThat(store.punchCandidates(view,point)).hasSize(1);
        jdbc.update("UPDATE crm_store_ownership SET started_at=UTC_TIMESTAMP(6)+INTERVAL 1 HOUR WHERE tenant_id=? AND store_id=?",tenant,id);
        for (var view:List.of(mine,team)) assertThat(store.punchCandidates(view,point)).isEmpty();
        jdbc.update("""
                UPDATE crm_store_ownership SET started_at=UTC_TIMESTAMP(6)-INTERVAL 2 HOUR,
                    ended_at=UTC_TIMESTAMP(6),end_reason='RELEASED',hold_reason=NULL,
                    deadline_at=UTC_TIMESTAMP(6)+INTERVAL 1 HOUR WHERE tenant_id=? AND store_id=?
                """,tenant,id);
        for (var view:List.of(mine,team)) assertThat(store.punchCandidates(view,point)).isEmpty();
    }

    @Test void punchReferencesRejectFutureArchivedClosedAndStaleAreaRecordsEvenForTheLibrary() {
        var views=Map.of("ALL",national("crm:store:library-read","1"));
        String id=create("330105","状态核验门店");
        Instant created=Instant.parse("2026-12-01T05:00:00Z");
        jdbc.update("UPDATE crm_store_master SET created_at=? WHERE tenant_id=? AND id=?",java.sql.Timestamp.from(created),tenant,id);
        assertThat(store.punchCandidates(views,punchAt(created.minusSeconds(1)))).isEmpty();
        var point=punchAt(created);
        assertThat(store.punchCandidates(views,point)).hasSize(1);
        jdbc.update("UPDATE crm_store_master SET record_status='SUSPENDED' WHERE tenant_id=? AND id=?",tenant,id);
        assertThat(store.punchCandidates(views,point)).isEmpty();
        jdbc.update("UPDATE crm_store_master SET record_status='ACTIVE',business_status='TEMP_CLOSED' WHERE tenant_id=? AND id=?",tenant,id);
        assertThat(store.punchCandidates(views,point)).isEmpty();
        jdbc.update("UPDATE crm_store_master SET business_status='OPEN' WHERE tenant_id=? AND id=?",tenant,id);
        jdbc.update("UPDATE crm_store_summary SET business_status='CLOSED' WHERE tenant_id=? AND store_id=?",tenant,id);
        assertThat(store.punchCandidates(views,point)).isEmpty();
        jdbc.update("UPDATE crm_store_summary SET business_status='OPEN',admin_area_version='OLD' WHERE tenant_id=? AND store_id=?",tenant,id);
        assertThat(store.punchCandidates(views,point)).isEmpty();
    }

    @Test void punchSearchKeepsRawGpsWithinConversionMarginButDoesNotExpandTheMapCoordinateWindow() {
        String gps=create("110101","原始定位店");
        create("110101","地图坐标店");
        jdbc.update("UPDATE crm_store_master SET longitude=116.397128,latitude=39.916527 WHERE tenant_id=?",tenant);
        jdbc.update("UPDATE crm_store_master SET coordinate_system='WGS84' WHERE tenant_id=? AND id=?",tenant,gps);
        var point=new PunchStoreReferences.Point(UUID.randomUUID(),new BigDecimal("116.403372"),
                new BigDecimal("39.917931"),BigDecimal.TEN,Instant.now().plusSeconds(60));
        var views=Map.of("PUBLIC",national("crm:pool:public-read","2"));
        assertThat(store.punchCandidates(views,point)).singleElement().satisfies(c -> {
            assertThat(c.name()).isEqualTo("原始定位店");
            assertThat(c.system()).isEqualTo("WGS84");
            assertThat(c.longitude()).isEqualByComparingTo("116.397128");
        });
    }

    @Test void mapCountsEveryStoreBeyondListPaginationAndDrillsIntoCoincidentStores(){
        for(int i=0;i<105;i++)create("330105","重合门店"+i);
        var scope=national("crm:pool:public-read","1");
        var query=query("PUBLIC",null);
        assertThat(store.list(scope,query).items()).hasSize(20);
        var map=store.map(scope,query,Set.of(),new MapWindow(null,null,null,null,4d));
        assertThat(map.total()).isEqualTo(105);assertThat(map.located()).isEqualTo(105);assertThat(map.visible()).isEqualTo(105);
        assertThat(map.points()).hasSize(1);var point=map.points().getFirst();assertThat(point.count()).isEqualTo(105);assertThat(point.storeId()).isNull();
        var b=point.bounds();var window=new MapWindow(b.west(),b.south(),b.east(),b.north(),20d);
        var first=store.mapStores(scope,query,Set.of(),window,point.coordinateSystem());
        assertThat(first.total()).isEqualTo(105);assertThat(first.items()).hasSize(20);assertThat(first.nextCursor()).isNotNull();
        var nextQuery=new Query("PUBLIC",null,null,null,null,null,null,null,null,null,first.nextCursor(),20);
        var next=store.mapStores(scope,nextQuery,Set.of(),window,point.coordinateSystem());
        assertThat(next.items()).hasSize(20);assertThat(next.items()).extracting(Row::id).doesNotContainAnyElementsOf(first.items().stream().map(Row::id).toList());
        assertThat(store.map(scope,nextQuery,Set.of(),window).visible()).isEqualTo(105);
    }
    @Test void administrativeLevelsKeepOneNamedPointPerAreaAndWholeAreaCountsWhenPanning(){
        create("330105","杭州北店");create("330106","杭州西店");String nb=create("330203","宁波店");create("320102","南京店");
        jdbc.update("UPDATE crm_store_master SET longitude=121.55,latitude=29.87 WHERE id=?",nb);
        var scope=national("crm:pool:public-read","1");var q=query("PUBLIC",null);
        var province=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,5d));
        assertThat(province.points()).extracting(MapPoint::name).containsExactlyInAnyOrder("浙江省","江苏省");
        assertThat(province.points().stream().filter(p->"浙江省".equals(p.name())).findFirst().orElseThrow().count()).isEqualTo(3);
        var city=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,8d));
        assertThat(city.points()).extracting(MapPoint::name).containsExactlyInAnyOrder("杭州市","宁波市","南京市");
        var county=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,11d));
        assertThat(county.points()).extracting(MapPoint::name).containsExactlyInAnyOrder("拱墅区","西湖区","海曙区","玄武区");
        var cropped=store.map(scope,q,Set.of(),new MapWindow(120.12,30.12,120.13,30.13,5d));
        assertThat(cropped.points().stream().filter(p->"浙江省".equals(p.name())).findFirst().orElseThrow().count()).isEqualTo(3);
        var restricted=store.map(hangzhou("crm:pool:public-read","2"),q,Set.of(),new MapWindow(null,null,null,null,5d));
        assertThat(restricted.points()).hasSize(1);assertThat(restricted.points().getFirst().count()).isEqualTo(2);
    }
    @Test void specialAdministrativeHierarchiesAndMixedCoordinateSystemsDoNotSplitAreaCounts(){
        String bj=create("110101","北京店"),dg=create("441900","东莞店"),xt=create("429004","仙桃店");
        jdbc.update("UPDATE crm_store_master SET longitude=116.4,latitude=39.9 WHERE id=?",bj);
        jdbc.update("UPDATE crm_store_master SET longitude=113.7,latitude=23 WHERE id=?",dg);
        jdbc.update("UPDATE crm_store_master SET longitude=113.4,latitude=30.3 WHERE id=?",xt);
        String gcj=create("330105","杭州GCJ店"),gps=create("330105","杭州GPS店");
        jdbc.update("UPDATE crm_store_master SET longitude=119,latitude=29,coordinate_system='WGS84' WHERE id=?",gps);
        var scope=national("crm:pool:public-read","1");var q=query("PUBLIC",null);
        var city=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,8d));
        assertThat(city.points()).extracting(MapPoint::name).containsExactlyInAnyOrder("北京市","东莞市","仙桃市","杭州市");
        var hangzhou=city.points().stream().filter(p->"330100".equals(p.areaCode())).findFirst().orElseThrow();
        assertThat(hangzhou.count()).isEqualTo(2);assertThat(hangzhou.coordinateSystem()).isEqualTo("GCJ02");
        assertThat(hangzhou.longitude()).isEqualTo(120.1234567);assertThat(hangzhou.storeId()).isNull();
        var county=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,11d));
        assertThat(county.points()).extracting(MapPoint::name).containsExactlyInAnyOrder("东城区","东莞市","仙桃市","拱墅区");
        assertThat(county.points().stream().filter(p->"441900".equals(p.areaCode())).findFirst().orElseThrow().areaLevel()).isEqualTo("PREFECTURE");
        var street=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,13d));
        assertThat(street.level()).isEqualTo("STORE");assertThat(street.points()).extracting(MapPoint::storeId).contains(gcj,gps);
    }
    @Test void mapSharesCityOwnershipTenantAndGeographicCeilingPermissions(){
        String hz=create("330105","杭州地图"),lz=create("620102","兰州地图");
        var window=new MapWindow(null,null,null,null,4d);
        var scope=hangzhou("crm:pool:public-read","2");
        assertThat(store.map(scope,query("PUBLIC",null),Set.of(),window).total()).isEqualTo(1);
        assertThat(store.map(scope,query("PUBLIC","620100"),Set.of(),window).points()).isEmpty();
        claim(hz,national("crm:pool:claim","3"));
        assertThat(store.map(scope,query("PUBLIC",null),Set.of(),window).total()).isZero();
        assertThat(store.map(hangzhou("crm:pool:private-read","2"),query("MINE",null),Set.of(),window).total()).isZero();
        assertThat(store.map(hangzhou("crm:pool:private-read","3"),query("MINE",null),Set.of(),new MapWindow(null,null,null,null,16d)).points().getFirst().storeId()).isEqualTo(hz);
        var capped=scope("crm:pool:public-read","2",List.of(nationalGrant()),true,List.of(new StoreAccessView.Area(VERSION,"330100")),Map.of());
        assertThat(store.map(capped,query("PUBLIC",null),Set.of(),window).total()).isZero();
        tenant=UUID.randomUUID().toString();
        assertThat(store.map(national("crm:pool:public-read","1"),query("PUBLIC",null),Set.of(),window).total()).isZero();
    }
    @Test void mapFiltersTypesWithoutLosingMissingLocationsAndCountsCooperationSeparately(){
        String a=create("330105","有类型"),b=create("330105","位置待完善"),c=create("330105","未分类");
        jdbc.update("UPDATE crm_store_master SET store_type_code='BILLIARDS' WHERE id IN (?,?)",a,b);
        jdbc.update("UPDATE crm_store_master SET longitude=NULL,latitude=NULL,coordinate_system=NULL WHERE id=?",b);
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED' WHERE store_id=?",a);
        var scope=national("crm:pool:public-read","1");
        var q=new Query("PUBLIC",null,null,null,null,null,null,null,null,null,null,20,"SPORTS");
        var map=store.map(scope,q,Set.of("SPORTS","BILLIARDS"),new MapWindow(null,null,null,null,4d));
        assertThat(map.total()).isEqualTo(2);assertThat(map.located()).isEqualTo(1);assertThat(map.visible()).isEqualTo(2);
        assertThat(map.points().getFirst().cooperatedCount()).isEqualTo(1);assertThat(map.points().getFirst().privateCount()).isZero();
        assertThat(store.list(scope,q,Set.of("SPORTS","BILLIARDS")).total()).isEqualTo(map.total());
        var unclassified=new Query("PUBLIC",null,null,null,null,null,null,null,null,null,null,20,"__UNCLASSIFIED__");
        assertThat(store.map(scope,unclassified,Set.of(),new MapWindow(null,null,null,null,16d)).points().getFirst().storeId()).isEqualTo(c);
    }
    @Test void viewportAndZoomRefineClustersWithoutTruncatingAnyMatchingStore(){
        for(int i=0;i<50;i++){
            String id=create("330105","分散门店"+i);
            jdbc.update("UPDATE crm_store_master SET longitude=?,latitude=? WHERE id=?",120+i*.001,30+i*.001,id);
        }
        var scope=national("crm:pool:public-read","1");var q=query("PUBLIC",null);
        var overview=store.map(scope,q,Set.of(),new MapWindow(null,null,null,null,4d));
        var street=store.map(scope,q,Set.of(),new MapWindow(120d,30d,120.01,30.01,18d));
        assertThat(overview.visible()).isEqualTo(50);assertThat(street.total()).isEqualTo(50);assertThat(street.visible()).isEqualTo(11);
        assertThat(street.points()).hasSize(11);assertThat(street.points()).allMatch(p->p.storeId()!=null&&p.count()==1);
        assertThat(store.map(scope,q,Set.of(),new MapWindow(100d,20d,101d,21d,10d)).visible()).isZero();
    }
    @Test void gpsBorderPointsRetainTheirCoordinateSystemAndDoNotDisappearBeforeConversion(){
        String id=create("330105","GPS门店");
        jdbc.update("UPDATE crm_store_master SET longitude=119.995,latitude=30,coordinate_system='WGS84' WHERE id=?",id);
        var map=store.map(national("crm:pool:public-read","1"),query("PUBLIC",null),Set.of(),new MapWindow(120d,29.99,120.01,30.01,18d));
        assertThat(map.visible()).isEqualTo(1);assertThat(map.points().getFirst().coordinateSystem()).isEqualTo("WGS84");
        assertThat(map.points().getFirst().longitude()).isEqualTo(119.995);
    }
    Poi poi(String id,String name,String address) {
        return new Poi(id,name,address,"0571-00000000","080113","330105",new BigDecimal("120.15"),new BigDecimal("30.28"));
    }
    Admission admit(Poi poi) {
        return inTx(()->store.admitCandidate(national("crm:lead:create","1"),new AmapAdmission(UUID.randomUUID().toString(),poi.id()),poi,"POI_080113"));
    }
    void changeStatus(String id,StoreScope scope,String status,boolean management) {
        long revision=store.detail(scope,id).revision();
        inTx(()->{store.businessStatus(scope,id,new BusinessStatusChange(UUID.randomUUID().toString(),revision,status,"隔离测试现场核实",management));return null;});
    }
    @Test void signedCandidatesGoStraightToPublicAndKeepTheirSourceAfterClaimWithoutExtraProviderRequests() throws Exception {
        var references=mock(StoreReferenceClient.class);
        var maps=mock(StorePoiClient.class);
        var scope=national("crm:lead:create","1");
        when(references.access("crm:lead:create")).thenReturn(scope.access());
        when(references.divisions()).thenReturn(CATALOG);
        when(references.storeTypeCodes(tenant)).thenReturn(Set.of("POI_080113"));
        var trust=new com.rigour.shared.context.ContextTrustProperties();
        trust.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        var tickets=new com.rigour.merchant.application.service.StoreCandidateTickets(new ObjectMapper(),java.time.Clock.systemUTC(),trust);
        var service=new StorePoolService(references,null,store,maps,null,null,tickets);
        var a=poi("SAME01","东西台球","文一路17号");
        var t=new Poi(a.id(),a.name(),"文一路26号",null,"180203",a.areaCode(),a.longitude(),a.latitude(),"TIANDITU");
        when(maps.discover(tenant,"东西台球","330105",null,null,null)).thenReturn(List.of(a),List.of(t));
        String prior=null;
        var mvc=MockMvcBuilders.standaloneSetup(new StorePoolController(service)).build();
        var mapper=new ObjectMapper();
        String base="/api/v1/crm/stores/intake";
        for (var source : List.of("AMAP","TIANDITU")) {
            boolean app="AMAP".equals(source);
            var response=mvc.perform(get(base+(app?"/discover":"/poi-candidates"))
                    .param("keyword","东西台球").param("areaCode","330105")
                    .param("ownership","true").param("allowBackup","true"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
            var data=mapper.readTree(response.getContentAsByteArray()).get("data");
            var hits=app ? data.get("items") : data;
            assertThat(hits.size()).isOne();
            if(app) assertThat(hits.get(0).get("state").asString()).isEqualTo("NEW");
            var hit=mapper.treeToValue(app ? hits.get(0).get("poi") : hits.get(0),Poi.class);
            assertThat(hit.ticket()).isNotBlank();
            assertThat(hit.provider()).isEqualTo(source);
            if (prior!=null) {
                String used=prior;
                assertThatThrownBy(()->inTx(()->service.admitMap(new MapAdmission(used,hit.ticket()))))
                        .isInstanceOf(StateConflictException.class);
            }
            var command=new MapAdmission(UUID.randomUUID().toString(),hit.ticket());
            prior=command.requestId();
            var admitted=inTx(()->{
                try {
                    var responseBody=mvc.perform(post(base+"/map").contentType("application/json")
                                    .content(mapper.writeValueAsBytes(command)))
                            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
                    return mapper.treeToValue(mapper.readTree(responseBody).get("data"),Admission.class);
                } catch (Exception error) { throw new AssertionError(error); }
            });
            assertThat(inTx(()->service.admitMap(command))).isEqualTo(admitted);
            var publicScope=national("crm:pool:public-read","2");
            var row=store.detail(publicScope,admitted.storeId());
            assertThat(row.poolType()).isEqualTo("PUBLIC");
            assertThat(row.creationSource()).isEqualTo(source);
            assertThat(row.primaryPoi()).isEqualTo("AMAP".equals(source) ? a.id() : null);
            assertThat(row.storeTypeCode()).isEqualTo("AMAP".equals(source) ? "POI_080113" : null);
            assertThat(store.companySearch(publicScope,a.name(),"330105",1)).anyMatch(m->
                    admitted.storeId().equals(m.storeId()) && m.creationSource().equals(source));
            assertThat(store.intakeCandidates(publicScope,List.of(hit)).getFirst().storeId()).isEqualTo(admitted.storeId());
            claim(admitted.storeId(),national("crm:pool:claim","2"));
            var mine=store.detail(national("crm:pool:private-read","2"),admitted.storeId());
            assertThat(mine.poolType()).isEqualTo("PRIVATE");
            assertThat(mine.creationSource()).isEqualTo(source);
            assertThatThrownBy(()->inTx(()->service.admitMap(new MapAdmission(UUID.randomUUID().toString(),hit.ticket()))))
                    .isInstanceOf(StateConflictException.class);
        }
        var duplicate=new Poi("OTHER",a.name(),a.address(),null,null,a.areaCode(),a.longitude(),a.latitude(),"TIANDITU");
        var same=store.intakeCandidates(national("crm:pool:private-read","2"),List.of(duplicate)).getFirst();
        var prefixed=new Poi("OTHER2",a.name(),"浙江省杭州市拱墅区"+a.address(),null,null,a.areaCode(),a.longitude(),a.latitude(),"TIANDITU");
        var candidates=store.intakeCandidates(national("crm:pool:private-read","2"),Collections.nCopies(20,prefixed));
        assertThat(candidates).hasSize(20).allMatch(m->same.storeId().equals(m.storeId())
                && "AMAP".equals(m.creationSource()) && "TIANDITU".equals(m.poi().provider()));
        var hidden=store.intakeCandidates(national("crm:pool:private-read","3"),List.of(prefixed)).getFirst();
        assertThat(hidden.storeId()).isNull();
        assertThat(hidden.creationSource()).isNull();
        assertThatThrownBy(()->inTx(()->store.admitCandidate(scope,new AmapAdmission(UUID.randomUUID().toString(),"OTHER2","TIANDITU"),prefixed,null)))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("原档案");
        assertThat(same.state()).isEqualTo("MINE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE tenant_id=?",Integer.class,tenant)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(2);
        org.mockito.Mockito.verify(maps,org.mockito.Mockito.times(2)).discover(tenant,"东西台球","330105",null,null,null);
        org.mockito.Mockito.verifyNoMoreInteractions(maps);
    }

    @Test void amapAdmissionPersistsCanonicalFieldsWithoutClaimAndIsIdempotent() {
        var scope=national("crm:lead:create",null);var poi=poi("BINTAKE01","高德核实门店","湖墅南路100号");
        var command=new AmapAdmission(UUID.randomUUID().toString(),poi.id());
        var result=inTx(()->store.admitCandidate(scope,command,poi,"POI_080113"));
        assertThat(inTx(()->store.admitCandidate(scope,command,poi,"POI_080113"))).isEqualTo(result);
        var row=store.detail(national("crm:store:library-read","1"),result.storeId());
        assertThat(row.name()).isEqualTo(poi.name());assertThat(row.address()).isEqualTo(poi.address());
        assertThat(row.primaryPoi()).isEqualTo(poi.id());assertThat(row.storeTypeCode()).isEqualTo("POI_080113");
        assertThat(row.publicPhone()).isEqualTo(poi.publicPhone());assertThat(row.longitude()).isEqualByComparingTo(poi.longitude());
        assertThat(row.coordinateSystem()).isEqualTo("GCJ02");assertThat(row.businessStatus()).isEqualTo("UNKNOWN");
        assertThat(row.poolType()).isEqualTo("PUBLIC");assertThat(row.ownerEmployeeId()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_ownership WHERE tenant_id=? AND store_id=?",Integer.class,tenant,row.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_event WHERE tenant_id=? AND store_id=? AND event_type='AMAP_ADMITTED'",Integer.class,tenant,row.id())).isEqualTo(1);
        assertThatThrownBy(()->admit(poi("BINTAKE01","另一个名称","另一个地址"))).isInstanceOf(StateConflictException.class).hasMessageContaining("POI");
    }
    @Test void coincidentCoordinatesAloneDoNotMakeDifferentStoresDuplicates() {
        var first=admit(poi("BCOORD01","北岸台球俱乐部","同一商场一层101"));
        var second=admit(poi("BCOORD02","星辰运动空间","同一商场二层201"));
        assertThat(second.storeId()).isNotEqualTo(first.storeId());
        assertThat(store.list(national("crm:store:library-read","1"),query("ALL",null)).total()).isEqualTo(2);
    }
    @Test void completeLibraryDedupIncludesPrivateAndClosedStoresWithoutLeakingIdentity() {
        var original=admit(poi("BDUP001","精 准（台球）","中 山 路 1 号"));
        claim(original.storeId(),hangzhou("crm:pool:claim","2"));
        var caller=hangzhou("crm:lead:create","3");
        assertThat(store.lookup(caller,"精","330100")).isEmpty();
        var c=new LeadCommand(UUID.randomUUID().toString(),"精准(台球)","中山路1号","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","WGS84");
        assertThat(inTx(()->submitRecognized(caller,c)).reviewReason()).contains("其他业务员").doesNotContain(original.storeId());
        changeStatus(original.storeId(),hangzhou("crm:store:status-write","2"),"CLOSED",false);
        var retry = new LeadCommand(UUID.randomUUID().toString(),c.name(),c.address(),c.areaCode(),c.longitude(),c.latitude(),c.publicPhone(),c.storeTypeCode(),c.coordinateSystem());
        assertThat(inTx(()->submitRecognized(caller,retry)).reviewReason()).contains("不可作业");
        assertThat(store.list(national("crm:pool:public-read","3"),query("PUBLIC",null)).total()).isZero();
        assertThat(store.list(national("crm:store:library-read","1"),query("ALL",null)).total()).isEqualTo(1);
    }
    @Test void pendingManualSubmissionCannotBeDuplicatedOrSilentlyChangeOnRetry() {
        var scope=national("crm:lead:create",null);
        var c=new LeadCommand(UUID.randomUUID().toString(),"手动新球馆","新地址","330105",BigDecimal.ONE,BigDecimal.ONE,"123","POI_080113","WGS84");
        var first=inTx(()->submitRecognized(scope,c));
        assertThat(inTx(()->submitRecognized(scope,c)).id()).isEqualTo(first.id());
        assertThat(store.leads(scope,false,1,20,null,null).items()).extracting(Lead::id).containsExactly(first.id());
        assertThat(store.list(national("crm:store:library-read","1"),query("ALL",null)).total()).isZero();
        assertThatThrownBy(()->inTx(()->submitRecognized(scope,new LeadCommand(UUID.randomUUID().toString(),"手动新球馆","新地址","330105",BigDecimal.ONE,BigDecimal.ONE,"123","POI_080113","WGS84"))))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("待审核");
        assertThatThrownBy(()->inTx(()->submitRecognized(scope,new LeadCommand(c.requestId(),c.name(),c.address(),c.areaCode(),c.longitude(),c.latitude(),"456",c.storeTypeCode(),c.coordinateSystem()))))
                .isInstanceOf(StateConflictException.class);
    }
    @Test void invalidSubmissionStaysEditableAndSuccessfulRetryIsIdempotent() {
        var scope=national("crm:lead:create","2");
        var command=new LeadCommand(UUID.randomUUID().toString(),"张三台球俱乐部（万达店）","万达广场三层302号","330105",new BigDecimal("120.2"),new BigDecimal("30.2"),null,"POI_080113","GCJ02");
        var photo=new StorefrontPhoto("image/png",new byte[]{1,2,3});
        assertThatThrownBy(()->inTx(()->store.submit(scope,command,photo,null, LeadMapCheck.missing()))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->inTx(()->store.submit(scope,command,null,MATCHED, LeadMapCheck.missing()))).isInstanceOf(RequestValidationException.class);
        for (Decision decision : List.of(Decision.INVALID_NAME,Decision.UNAVAILABLE)) {
            assertThatThrownBy(()->inTx(()->store.submit(scope,command,photo,new Result(decision,"请核对门头"), LeadMapCheck.missing())))
                    .isInstanceOf(RequestValidationException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE tenant_id=?",Integer.class,tenant)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead_photo WHERE tenant_id=?",Integer.class,tenant)).isZero();
        var match=new Result(Decision.MATCH,"门头相符");
        var approved=inTx(()->store.submit(scope,command,photo,match, verified(command)));
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.reviewerUserId()).isEqualTo("STORE_AUTO_REVIEW");
        assertThat(store.detail(national("crm:store:library-read","1"),approved.resultStoreId()).poolType()).isEqualTo("PUBLIC");
        assertThat(inTx(()->store.submit(scope,command,photo,Result.unavailable("识别忙"), LeadMapCheck.missing()))).isEqualTo(approved);
        var duplicate=new LeadCommand(UUID.randomUUID().toString(),command.name(),command.address(),command.areaCode(),command.longitude(),command.latitude(),null,command.storeTypeCode(),command.coordinateSystem());
        var reader=scope.access();
        var publicReader=new StoreScope(new StoreAccessView(tenant,reader.userId(),reader.action(),1,"2","E2","提交人","10",Set.of("crm:pool:public-read"),reader.grants(),false,List.of()),CATALOG,Map.of());
        var rejected=inTx(()->store.submit(publicReader,duplicate,photo,match, LeadMapCheck.missing()));
        assertThat(rejected.status()).isEqualTo("REJECTED");
        assertThat(rejected.reviewReason()).contains("已经存在","公海");
        assertThat(rejected.isStorefrontReviewAvailable()).isFalse();
        assertThatThrownBy(() -> inTx(() -> store.requestStorefrontReview(publicReader, rejected.id(),
                new StorefrontReviewRequest(UUID.randomUUID().toString(), rejected.revision())))).isInstanceOf(StateConflictException.class);
        assertThat(rejected.resultStoreId()).isNull();
        claim(approved.resultStoreId(),hangzhou("crm:pool:claim","3"));
        var again=new LeadCommand(UUID.randomUUID().toString(),command.name(),command.address(),command.areaCode(),command.longitude(),command.latitude(),null,command.storeTypeCode(),command.coordinateSystem());
        var privateDuplicate=inTx(()->store.submit(publicReader,again,photo,match, LeadMapCheck.missing()));
        assertThat(privateDuplicate.reviewReason()).contains("其他业务员认领");
        assertThat(store.visibleDuplicateOwnerCode(hangzhou("crm:pool:team-read","2"),privateDuplicate.id())).isNull();
        assertThat(store.visibleDuplicateOwnerCode(national("crm:store:library-read","2"),privateDuplicate.id())).isEqualTo("E3");
        var nearby=new LeadCommand(UUID.randomUUID().toString(),"李四台球俱乐部",command.address(),command.areaCode(),command.longitude(),command.latitude(),null,command.storeTypeCode(),command.coordinateSystem());
        var pending=inTx(()->store.submit(scope,nearby,photo,match, verified(nearby)));
        assertThat(pending.status()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.reviewReason()).contains("疑似重复");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,tenant)).isOne();
        var neighbour=new LeadCommand(UUID.randomUUID().toString(),"李四台球俱乐部","万达广场三层301号",command.areaCode(),command.longitude(),command.latitude(),null,command.storeTypeCode(),command.coordinateSystem());
        assertThat(inTx(()->store.submit(scope,neighbour,photo,match, verified(neighbour))).status()).isEqualTo("APPROVED");
    }

    @Test void missingMapEvidenceRequestsOneCorrectionBeforeEscalation() {
        var creator=hangzhou("crm:lead:create","2");
        var c=new LeadCommand(UUID.randomUUID().toString(),"无地图球馆","文一路36号","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02");
        var first=inTx(()->store.submit(creator,c,SIGN_PHOTO,MATCHED,LeadMapCheck.missing()));
        assertThat(first.isStorefrontReviewAvailable()).isTrue();
        var corrected=new LeadCommand(UUID.randomUUID().toString(),c.name(),"文一路36号2楼",c.areaCode(),c.longitude(),c.latitude(),null,c.storeTypeCode(),"GCJ02");
        var pending=inTx(()->store.resubmit(creator,first.id(),new Resubmit(first.revision(),corrected),null,false,MATCHED,LeadMapCheck.missing()));
        assertThat(pending.status()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.reviewReason()).contains("补证后仍未核实");
    }

    @Test void matchedProviderIdUsesExistingStoreAndOnlyReturnsAnAuthorizedLink() {
        var poi=poi("BEXIST","星光台球","旧址河东路8号");
        var existing=admit(poi);
        var c=new LeadCommand(UUID.randomUUID().toString(),poi.name(),"新址河西路28号",poi.areaCode(),poi.longitude(),poi.latitude(),null,"POI_080113","GCJ02");
        var sign=SIGN_PHOTO;
        var check=new LeadMapCheck(new Poi(poi.id(),c.name(),c.address(),null,poi.typeCode(),c.areaCode(),c.longitude(),c.latitude()),"同一高德门店",false);
        var submitted=inTx(()->store.submit(hangzhou("crm:lead:create","2"),c,sign,MATCHED,check));
        assertThat(submitted.status()).isEqualTo("REJECTED");
        assertThat(submitted.resultStoreId()).isNull();
        var refs=mock(StoreReferenceClient.class);
        var reader=hangzhou("crm:lead:read","2").access();
        when(refs.divisions()).thenReturn(CATALOG);
        when(refs.access("crm:lead:read")).thenReturn(reader);
        var service=new StorePoolService(refs,mock(com.rigour.merchant.application.port.out.CrmEmployeeClient.class),store,null,null,null);
        assertThat(service.lead(submitted.id()).existingStoreId()).isNull();
        var allowed=new StoreAccessView(tenant,reader.userId(),reader.action(),1,"2","E2","销售","10",
                Set.of("crm:lead:read","crm:pool:public-read"),reader.grants(),false,List.of());
        when(refs.access("crm:lead:read")).thenReturn(allowed);
        when(refs.access("crm:pool:public-read")).thenReturn(hangzhou("crm:pool:public-read","2").access());
        var linked=service.lead(submitted.id());
        assertThat(linked.existingStoreView()).isEqualTo("PUBLIC");
        assertThat(linked.existingStoreId()).isEqualTo(existing.storeId());
        claim(existing.storeId(),hangzhou("crm:pool:claim","3"));
        assertThat(service.lead(submitted.id()).existingStoreId()).isNull();
    }

    @Test void unclearSignCanBeCorrectedOnSameLeadWithVerifiedMapChoice() {
        var creator=hangzhou("crm:lead:create","2");
        var initial=new LeadCommand(UUID.randomUUID().toString(),"星光台球","文一路36号","330105",
                new BigDecimal("120.1"),new BigDecimal("30.1"),null,"POI_080113","GCJ02");
        var unclear=new Result(Decision.UNREADABLE,"招牌模糊");
        var first=inTx(()->store.submit(creator,initial,SIGN_PHOTO,unclear,LeadMapCheck.missing()));
        assertThat(first.isStorefrontReviewAvailable()).isTrue();
        var fixed=new LeadCommand(UUID.randomUUID().toString(),initial.name(),initial.address(),initial.areaCode(),
                initial.longitude(),initial.latitude(),null,initial.storeTypeCode(),"GCJ02","B042");
        var map=new LeadMapCheck(new Poi("B042",fixed.name(),fixed.address(),null,null,fixed.areaCode(),fixed.longitude(),fixed.latitude()),"高德门店 B042",false);
        var change=new Resubmit(first.revision(),fixed);
        var approved=inTx(()->store.resubmit(creator,first.id(),change,null,false,unclear,map));
        assertThat(approved.id()).isEqualTo(first.id());
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.reviewReason()).contains("B042","原单补证");
        assertThat(store.storefrontPhoto(creator,first.id()).bytes()).containsExactly(SIGN_PHOTO.bytes());
        assertThat(inTx(()->store.resubmit(creator,first.id(),change,null,false,unclear,LeadMapCheck.missing()))).isEqualTo(approved);
        assertThat(store.detail(national("crm:store:library-read","1"),approved.resultStoreId()).primaryPoi()).isEqualTo("B042");
    }

    @Test void onlySubmitterCanSendAFailedSignToReviewWithItsOriginalEvidence() {
        var creator = hangzhou("crm:lead:create","2");
        var reviewer = national("crm:lead:review","1");
        var photo = new StorefrontPhoto("image/png", new byte[]{1,2,3});
        var c = new LeadCommand(UUID.randomUUID().toString(),"光年8号","登云路19号","330105",
                BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02");
        var rejected = inTx(() -> store.submit(creator,c,photo,new Result(Decision.UNREADABLE,"招牌文字未能完整核对"), LeadMapCheck.missing()));
        assertThat(rejected.isStorefrontReviewAvailable()).isTrue();
        assertThat(new ObjectMapper().valueToTree(rejected).get("storefrontReviewAvailable").asBoolean()).isTrue();
        assertThat(inTx(() -> store.submit(creator,c,photo,MATCHED, LeadMapCheck.missing()))).isEqualTo(rejected);
        assertThat(store.leads(reviewer,true,1,20,null,null).items()).isEmpty();
        var id = rejected.id();
        var request = new StorefrontReviewRequest(UUID.randomUUID().toString(),rejected.revision());
        assertThatThrownBy(() -> inTx(() -> store.requestStorefrontReview(hangzhou("crm:lead:create","3"),id,request)))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> inTx(() -> store.requestStorefrontReview(creator,id,
                new StorefrontReviewRequest(UUID.randomUUID().toString(),1)))).isInstanceOf(StateConflictException.class);
        var pending = inTx(() -> store.requestStorefrontReview(creator,id,request));
        assertThat(pending.isStorefrontReviewAvailable()).isFalse();
        assertThat(pending.reviewReason()).contains("申请门头人工审核","招牌文字未能完整核对");
        assertThat(store.leads(reviewer,true,1,20,null,null).items()).containsExactly(pending);
        assertThat(store.storefrontPhoto(reviewer,id).bytes()).containsExactly(photo.bytes());
        assertThat(inTx(() -> store.requestStorefrontReview(creator,id,request))).isEqualTo(pending);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,tenant)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_event WHERE tenant_id=? AND event_type='SIGN_REVIEW_REQUESTED'",Integer.class,tenant)).isOne();
        var returned = inTx(() -> store.review(reviewer,id,new Review(UUID.randomUUID().toString(),pending.revision(),false,"请补拍")));
        assertThat(returned.isStorefrontReviewAvailable()).isFalse();
        var change = new Resubmit(returned.revision(),new LeadCommand(UUID.randomUUID().toString(),c.name(),c.address(),
                c.areaCode(),c.longitude(),c.latitude(),null,c.storeTypeCode(),"GCJ02"));
        var failedAgain = inTx(() -> store.resubmit(creator,id,change,null,false,new Result(Decision.MISMATCH,"所填店名与照片不一致"), LeadMapCheck.missing()));
        assertThat(failedAgain.status()).isEqualTo("PENDING_REVIEW");
        assertThat(failedAgain.reviewReason()).contains("所填店名与照片不一致");
        var approved = inTx(() -> store.review(reviewer,id,new Review(UUID.randomUUID().toString(),failedAgain.revision(),true,"已核对原图和门牌")));
        assertThat(approved.resultStoreId()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,tenant)).isOne();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="CRM_STOREFRONT_SAMPLE_PHOTO",matches=".+")
    void suppliedPhotoRunsThroughRealOcrAdmissionAndManualReviewHttpEndpoints() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of(System.getenv("CRM_STOREFRONT_SAMPLE_PHOTO")));
        String name = Objects.requireNonNull(System.getenv("CRM_STOREFRONT_SAMPLE_NAME"));
        var creator = hangzhou("crm:lead:create","2");
        var reviewer = national("crm:lead:review","1");
        var refs = mock(StoreReferenceClient.class);
        when(refs.access("crm:lead:create")).thenReturn(creator.access());
        when(refs.access("crm:lead:review")).thenReturn(reviewer.access());
        when(refs.divisions()).thenReturn(CATALOG);
        when(refs.storeTypeCodes(tenant)).thenReturn(Set.of("POI_080113"));
        var mapper = new ObjectMapper();
        var ocr = new LocalStorefrontRecognition(mapper,System.getenv().getOrDefault("RIGOUR_STOREFRONT_OCR_PYTHON","python3"));
        var provider = mock(StorePoiClient.class);
        when(provider.searchPage(eq(tenant),anyString(),eq("330105"),eq(1))).thenReturn(new StorePoiClient.PoiPage(List.of(new Poi("B001",name,"登云路19号",null,"080113","330105",BigDecimal.ONE,BigDecimal.ONE)),1));
        var service = new StorePoolService(refs,null,store,provider,null,ocr);
        var mvc = MockMvcBuilders.standaloneSetup(new StoreLeadPhotoController(service,mapper),new StorePoolController(service)).build();
        var file = new MockMultipartFile("file","sign","application/octet-stream",bytes);
        String base = "/api/v1/crm/stores/leads";
        var c = new LeadCommand(UUID.randomUUID().toString(),name,"登云路19号","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02","B001");
        var confirmed = mapper.readTree(mvc.perform(multipart(base+"/with-photo").file(file).param("command",mapper.writeValueAsString(c)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).get("data");
        assertThat(confirmed.get("status").asString()).isEqualTo("APPROVED");
        assertThat(store.storefrontPhoto(creator,confirmed.get("id").asString()).bytes()).isEqualTo(bytes);
        var different = new LeadCommand(UUID.randomUUID().toString(),"别家快递站","登云路29号",c.areaCode(),c.longitude(),c.latitude(),null,c.storeTypeCode(),c.coordinateSystem());
        var rejected = mapper.readTree(mvc.perform(multipart(base+"/with-photo").file(file).param("command",mapper.writeValueAsString(different)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).get("data");
        String id = rejected.get("id").asString();
        assertThat(rejected.get("status").asString()).isEqualTo("PENDING_REVIEW");
        org.mockito.Mockito.verify(provider).searchPage(tenant,c.name(),c.areaCode(),1);
        org.mockito.Mockito.verifyNoMoreInteractions(provider);
        assertThat(store.leads(reviewer,true,1,20,null,null).items()).extracting(Lead::id).containsExactly(id);
        assertThat(store.storefrontPhoto(reviewer,id).bytes()).isEqualTo(bytes);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,tenant)).isOne();
    }

    @Test void storefrontPhotoTravelsWithProposalAndOnlyVisibleReviewersCanReadIt() throws Exception {
        var creator=hangzhou("crm:lead:create","2");
        var reviewer=national("crm:lead:review","1");
        var c=new LeadCommand(UUID.randomUUID().toString(),"门头测试","初次地址","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02");
        var refs=mock(StoreReferenceClient.class);
        when(refs.access("crm:lead:create")).thenReturn(creator.access());
        when(refs.access("crm:lead:review")).thenReturn(reviewer.access());
        when(refs.divisions()).thenReturn(CATALOG);
        when(refs.storeTypeCodes(tenant)).thenReturn(Set.of("POI_080113"));
        var offline = mock(StorePoiClient.class);
        when(offline.searchPage(anyString(),anyString(),anyString(),anyInt())).thenThrow(new com.rigour.shared.core.exception.BusinessException(com.rigour.shared.core.api.ErrorCode.SERVICE_UNAVAILABLE));
        var service=new StorePoolService(refs,null,store,offline,null, (name,photo) -> new Result(Decision.MATCH,"门头店名相符"));
        var json=new ObjectMapper();
        var mvc=MockMvcBuilders.standaloneSetup(
                new StoreLeadPhotoController(service,json),new StorePoolController(service)).build();
        var image=new BufferedImage(16,12,BufferedImage.TYPE_INT_RGB);
        var out=new ByteArrayOutputStream();
        ImageIO.write(image,"png",out);
        var png=out.toByteArray();
        var file=new MockMultipartFile("file","store.png","image/png",png);
        String base="/api/v1/crm/stores/leads";
        String body=mvc.perform(multipart(base+"/with-photo")
                        .file(file).param("command",json.writeValueAsString(c)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var data=json.readTree(body).get("data");
        assertThat(data.get("hasStorefrontPhoto").asBoolean()).isTrue();
        String id=data.get("id").asString();
        assertThat(service.submit(c,png).id()).isEqualTo(id);
        assertThatThrownBy(()->service.submit(c)).isInstanceOf(StateConflictException.class);
        assertThat(data.get("status").asString()).isEqualTo("PENDING_REVIEW");
        org.mockito.Mockito.verifyNoInteractions(offline);
        assertThat(store.leads(reviewer,true,1,10,null,null).items().getFirst().hasStorefrontPhoto()).isTrue();
        var response=mvc.perform(get(base+"/"+id+"/storefront-photo")
                        .param("review","true")).andReturn().getResponse();
        assertThat(response.getContentType()).isEqualTo("image/png");
        assertThat(response.getContentAsByteArray()).isEqualTo(png);
        assertThatThrownBy(()->store.storefrontPhoto(hangzhou("crm:lead:read","3"),id)).isInstanceOf(AuthorizationDeniedException.class);
        var outside=scope("crm:lead:review","3",List.of(self("330200")),false,List.of(),Map.of());
        assertThatThrownBy(()->store.storefrontPhoto(outside,id)).isInstanceOf(AuthorizationDeniedException.class);
        var rejected=inTx(()->store.review(reviewer,id,new Review(UUID.randomUUID().toString(),1,false,"补地址")));
        var history=mvc.perform(get(base+"/review-history").param("page","1").param("size","20")
                .param("status","REJECTED").param("from","2020-01-01").param("through","2099-12-31"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readTree(history).get("data").get("items").get(0).get("lead").get("id").asString()).isEqualTo(id);
        var fixed=new LeadCommand(UUID.randomUUID().toString(),c.name(),"核实地址","330105",BigDecimal.ONE,BigDecimal.ONE,null,c.storeTypeCode(),"GCJ02");
        var retained=inTx(()->service.resubmit(id,new Resubmit(rejected.revision(),fixed)));
        assertThat(retained.hasStorefrontPhoto()).isTrue();
        assertThat(store.storefrontPhoto(reviewer,id).bytes()).isEqualTo(png);
        var again=inTx(()->store.review(reviewer,id,new Review(UUID.randomUUID().toString(),retained.revision(),false,"补拍")));
        var update=new LeadCommand(UUID.randomUUID().toString(),c.name(),fixed.address(),"330105",BigDecimal.ONE,BigDecimal.ONE,null,c.storeTypeCode(),"GCJ02");
        var replacement=new Resubmit(again.revision(),update);
        out.reset();
        ImageIO.write(image,"jpeg",out);
        var jpg=out.toByteArray();
        inTx(()->service.resubmit(id,replacement,jpg));
        assertThat(store.storefrontPhoto(reviewer,id).bytes()).isEqualTo(jpg);
        assertThatThrownBy(()->inTx(()->service.resubmit(id,replacement,png))).isInstanceOf(StateConflictException.class);
        var withPhoto = store.lead(creator,id);
        var returned = inTx(() -> store.review(reviewer,id,new Review(UUID.randomUUID().toString(),withPhoto.revision(),false,"移除误选图片")));
        var correction = new Resubmit(returned.revision(),new LeadCommand(UUID.randomUUID().toString(),c.name(),fixed.address(),
                c.areaCode(),c.longitude(),c.latitude(),null,c.storeTypeCode(),"GCJ02"));
        assertThatThrownBy(() -> inTx(() -> service.resubmitWithoutPhoto(id,correction)))
                .isInstanceOf(RequestValidationException.class).hasMessageContaining("门头照片");
        assertThat(store.storefrontPhoto(creator,id)).isNotNull();
        assertThatThrownBy(()->service.submit(c,new byte[]{1,2,3})).isInstanceOf(RequestValidationException.class);
    }

    @Test void rejectedLeadCanBeCorrectedOnlyByItsCreatorThenApprovedWithoutClaim() {
        var creator=hangzhou("crm:lead:create","2");var reviewer=national("crm:lead:review","1");
        var c=new LeadCommand(UUID.randomUUID().toString(),"待核实新门店","初次地址","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","WGS84");
        var lead=inTx(()->submitRecognized(creator,c));
        var rejected=inTx(()->store.review(reviewer,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),false,"地址不完整")));
        var fixed=new LeadCommand(UUID.randomUUID().toString(),c.name(),"核实后地址2号",c.areaCode(),new BigDecimal("120.1"),new BigDecimal("30.1"),"0571-11111111",c.storeTypeCode(),c.coordinateSystem());
        var correction=new Resubmit(rejected.revision(),fixed);
        assertThatThrownBy(()->inTx(()->resubmitRecognized(hangzhou("crm:lead:create","3"),lead.id(),correction))).isInstanceOf(AuthorizationDeniedException.class);
        var approved=inTx(()->resubmitRecognized(creator,lead.id(),correction));
        assertThat(approved.id()).isEqualTo(lead.id());assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.address()).isEqualTo(fixed.address());assertThat(approved.coordinateSystem()).isEqualTo("WGS84");
        assertThat(approved.submitterUserId()).isEqualTo(creator.access().userId());
        assertThat(approved.reviewerUserId()).isEqualTo("STORE_AUTO_REVIEW");
        var row=store.detail(national("crm:store:library-read","1"),approved.resultStoreId());
        assertThat(row.publicPhone()).isEqualTo(fixed.publicPhone());assertThat(row.storeTypeCode()).isEqualTo(fixed.storeTypeCode());
        assertThat(row.coordinateSystem()).isEqualTo("WGS84");assertThat(row.poolType()).isEqualTo("PUBLIC");
        assertThat(row.ownerEmployeeId()).isNull();assertThat(row.primaryPoi()).isEqualTo(fixed.requestId().replace("-",""));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(1);
    }
    @Test void reviewCanResolveSubmissionToExistingArchiveWithoutCreatingOrOverwriting() {
        var original=admit(poi("BLINK01","存量门店","完整地址"));
        var c=new LeadCommand(UUID.randomUUID().toString(),"存量门店简称","模糊地址","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02");
        var lead=inTx(()->submitRecognized(hangzhou("crm:lead:create","2"),c));
        var linked=inTx(()->store.review(national("crm:lead:review","1"),lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),true,"核实系已有门店，同一档案",original.storeId(),false)));
        assertThat(linked.resultStoreId()).isEqualTo(original.storeId());
        var row=store.detail(national("crm:store:library-read","1"),original.storeId());
        assertThat(row.name()).isEqualTo("存量门店");assertThat(row.address()).isEqualTo("完整地址");
        assertThat(store.list(national("crm:store:library-read","1"),query("ALL",null)).total()).isEqualTo(1);
    }
    @Test void concurrentAdmissionsWithDifferentPoiIdsCannotCreateSameStore()throws Exception {
        var start=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)) {
            var results=new ArrayList<Future<Boolean>>();
            for(String poiId:List.of("BCONCURRENT01","BCONCURRENT02"))results.add(executor.submit(()->{
                start.await();try{admit(poi(poiId,"同一真实门店","同一地址1号"));return true;}catch(StateConflictException e){return false;}
            }));
            start.countDown();int wins=0;for(var result:results)if(result.get(15,TimeUnit.SECONDS))wins++;
            assertThat(wins).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_identity WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(1);
    }
    @Test void exactDuplicateAtApprovalCannotBeOverriddenByDistinctConfirmation() {
        var c=new LeadCommand(UUID.randomUUID().toString(),"候审门店","完整地址","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02");
        var reviewer=national("crm:lead:review","1");var lead=inTx(()->submitRecognized(national("crm:lead:create","2"),c));
        // An older intake can be approved elsewhere before this pending record is processed.
        String other=create("330106","原来另一门店");
        var row=store.detail(national("crm:store:manage","1"),other);
        inTx(()->{store.update(national("crm:store:manage","1"),other,new Update(row.revision(),UUID.randomUUID().toString(),c.name(),c.address(),null,c.storeTypeCode(),"现场确认改地区",new Location(c.areaCode(),c.longitude(),c.latitude(),c.coordinateSystem()),null));return null;});
        assertThatThrownBy(()->inTx(()->store.review(reviewer,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),true,"声称不同门店",null,true))))
                .isInstanceOf(StateConflictException.class);
        assertThat(jdbc.queryForObject("SELECT status_code FROM crm_store_lead WHERE tenant_id=? AND id=?",String.class,tenant,lead.id())).isEqualTo("PENDING_REVIEW");
    }
    @Test void combinedMaintenanceClosesOwnershipAtomicallyAndReplaysWithoutExtendingCooldown() {
        String id=create("330105","合并维护门店");claim(id,hangzhou("crm:pool:claim","2"));
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED',customer_tier='B',last_order_at='2026-10-01 00:00:00' WHERE tenant_id=? AND store_id=?",tenant,id);
        var manager=national("crm:store:manage","1");var old=store.detail(manager,id);
        var command=new Update(old.revision(),UUID.randomUUID().toString(),"维护后门店","现场核实地址","0571-12345678",null,"修正资料并核实停业",null,null,new BusinessStatusUpdate("CLOSED","现场确认已撤店"));
        inTx(()->{store.update(manager,id,command);return null;});
        var after=store.detail(manager,id);
        assertThat(after.name()).isEqualTo(command.name());assertThat(after.publicPhone()).isEqualTo(command.publicPhone());
        assertThat(after.businessStatus()).isEqualTo("CLOSED");assertThat(after.businessStatusReason()).isEqualTo("现场确认已撤店");
        assertThat(after.currentOwnershipId()).isNull();assertThat(after.cooperationStatus()).isEqualTo("COOPERATED");assertThat(after.lastOrderAt()).isEqualTo(old.lastOrderAt());
        var history=jdbc.queryForMap("SELECT ended_at,cooldown_until,end_reason FROM crm_store_ownership WHERE tenant_id=? AND id=?",tenant,old.currentOwnershipId());
        assertThat(history.get("end_reason")).isEqualTo("STORE_CLOSED");
        assertThat(jdbc.queryForObject("SELECT TIMESTAMPDIFF(HOUR,ended_at,cooldown_until) FROM crm_store_ownership WHERE tenant_id=? AND id=?",Integer.class,tenant,old.currentOwnershipId())).isEqualTo(48);
        inTx(()->{store.update(manager,id,command);return null;});
        assertThat(store.detail(manager,id).revision()).isEqualTo(after.revision());
        assertThat(jdbc.queryForMap("SELECT ended_at,cooldown_until,end_reason FROM crm_store_ownership WHERE tenant_id=? AND id=?",tenant,old.currentOwnershipId())).isEqualTo(history);
        assertThat(jdbc.queryForList("SELECT event_type FROM crm_store_event WHERE tenant_id=? AND request_id=? ORDER BY event_seq",String.class,tenant,command.requestId())).containsExactly("PROFILE_UPDATED","BUSINESS_STATUS_CHANGED");
        assertThat(store.events(national("crm:store:history-read","1"),id)).anySatisfy(event->{
            assertThat(event.type()).isEqualTo("BUSINESS_STATUS_CHANGED");assertThat(event.actorUserId()).isEqualTo("account-1");
            assertThat(event.beforeData()).contains("UNKNOWN",old.currentOwnershipId());assertThat(event.afterData()).contains("CLOSED","现场确认已撤店");
        });
        assertThat(store.list(national("crm:pool:public-read","1"),query("PUBLIC",null)).total()).isZero();
        changeStatus(id,manager,"OPEN",true);
        assertThat(store.detail(manager,id).poolType()).isEqualTo("PUBLIC");
        assertThatThrownBy(()->claim(id,hangzhou("crm:pool:claim","2"))).isInstanceOf(StateConflictException.class).hasMessageContaining("冷却");
        claim(id,hangzhou("crm:pool:claim","3"));
    }
    @Test void combinedMaintenanceRollsBackProfileLocationPoiAndAuditOnStatusFailure() {
        String id=create("330105","事务回滚门店");var manager=national("crm:store:manage","1");
        jdbc.update("UPDATE crm_store_master SET record_status='CLOSED' WHERE tenant_id=? AND id=?",tenant,id);
        jdbc.update("UPDATE crm_store_summary SET record_status='CLOSED' WHERE tenant_id=? AND store_id=?",tenant,id);
        var old=store.detail(manager,id);
        var command=new Update(old.revision(),UUID.randomUUID().toString(),"不能部分保存","不能保存的地址",null,null,"归档后不允许变更经营状态",new Location("620102",BigDecimal.ONE,BigDecimal.ONE,"GCJ02"),"BROLLBACK",new BusinessStatusUpdate("OPEN","核实开业"));
        assertThatThrownBy(()->inTx(()->{store.update(manager,id,command);return null;})).isInstanceOf(StateConflictException.class).hasMessageContaining("归档");
        var after=store.detail(manager,id);
        assertThat(after.name()).isEqualTo(old.name());assertThat(after.address()).isEqualTo(old.address());
        assertThat(after.areaCode()).isEqualTo(old.areaCode());assertThat(after.primaryPoi()).isEqualTo(old.primaryPoi());
        assertThat(after.businessStatus()).isEqualTo(old.businessStatus());assertThat(after.revision()).isEqualTo(old.revision());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_event WHERE tenant_id=? AND request_id=?",Integer.class,tenant,command.requestId())).isZero();
    }
    @Test void combinedTemporaryClosureRetainsProtectionAndCannotBypassManagePermission() {
        String id=create("330105","合并暂时停业");claim(id,hangzhou("crm:pool:claim","2"));
        var manager=national("crm:store:manage","1");var old=store.detail(manager,id);
        var command=new Update(old.revision(),UUID.randomUUID().toString(),old.name(),old.address(),old.publicPhone(),null,"装修核实",null,null,new BusinessStatusUpdate("TEMP_CLOSED","正在装修"));
        assertThatThrownBy(()->inTx(()->{store.update(hangzhou("crm:store:status-write","2"),id,command);return null;})).isInstanceOf(AuthorizationDeniedException.class);
        inTx(()->{store.update(manager,id,command);return null;});
        var after=store.detail(manager,id);
        assertThat(after.currentOwnershipId()).isEqualTo(old.currentOwnershipId());assertThat(after.deadlineAt()).isEqualTo(old.deadlineAt());
        assertThat(after.businessStatus()).isEqualTo("TEMP_CLOSED");
        assertThatThrownBy(()->inTx(()->{store.update(manager,id,new Update(command.revision(),command.requestId(),command.name(),command.address(),null,null,command.reason(),null,null,new BusinessStatusUpdate("CLOSED","改变重试内容")));return null;})).isInstanceOf(StateConflictException.class);
    }
    @Test void closureEndsOnlyCurrentOwnershipAndPreservesCooperationAndAudit() {
        String id=create("330105","经营状态门店");claim(id,hangzhou("crm:pool:claim","2"));
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED',customer_tier='B',last_order_at='2026-10-01 00:00:00' WHERE tenant_id=? AND store_id=?",tenant,id);
        var owner=hangzhou("crm:store:status-write","2");
        changeStatus(id,owner,"CLOSED",false);
        var row=store.detail(national("crm:store:library-read","1"),id);
        assertThat(row.businessStatus()).isEqualTo("CLOSED");assertThat(row.recordStatus()).isEqualTo("ACTIVE");
        assertThat(row.ownerEmployeeId()).isNull();assertThat(row.cooperationStatus()).isEqualTo("COOPERATED");assertThat(row.customerTier()).isEqualTo("B");
        assertThat(row.lastOrderAt()).isNotNull();assertThat(row.claimBlockedReason()).contains("停业");
        assertThat(store.list(national("crm:pool:public-read","1"),query("PUBLIC",null)).total()).isZero();
        assertThat(store.list(national("crm:store:cooperation-read","1"),query("COOPERATED",null)).items()).extracting(Row::id).containsExactly(id);
        assertThat(jdbc.queryForObject("SELECT end_reason FROM crm_store_ownership WHERE tenant_id=? AND store_id=?",String.class,tenant,id)).isEqualTo("STORE_CLOSED");
        assertThat(jdbc.queryForObject("SELECT TIMESTAMPDIFF(HOUR,ended_at,cooldown_until) FROM crm_store_ownership WHERE tenant_id=? AND store_id=?",Integer.class,tenant,id)).isEqualTo(48);
        assertThat(store.events(national("crm:store:history-read","1"),id)).anySatisfy(event->{assertThat(event.type()).isEqualTo("BUSINESS_STATUS_CHANGED");assertThat(event.beforeData()).contains("UNKNOWN");assertThat(event.afterData()).contains("CLOSED");});
        assertThatThrownBy(()->changeStatus(id,owner,"OPEN",false)).isInstanceOf(AuthorizationDeniedException.class);
        changeStatus(id,national("crm:store:manage","1"),"OPEN",true);
        assertThat(store.detail(national("crm:store:library-read","1"),id).poolType()).isEqualTo("PUBLIC");
        assertThatThrownBy(()->claim(id,hangzhou("crm:pool:claim","2"))).isInstanceOf(StateConflictException.class).hasMessageContaining("冷却");
        claim(id,hangzhou("crm:pool:claim","3"));
        assertThat(store.ownerships(national("crm:store:history-read","1"),id)).hasSize(2);
    }
    @Test void ownerCanOnlyMaintainOwnStoreAndTemporaryClosureRetainsDeadline() {
        String mine=create("330105","本人门店"),other=create("330105","他人门店");
        claim(mine,hangzhou("crm:pool:claim","2"));claim(other,hangzhou("crm:pool:claim","3"));
        var own=national("crm:store:status-write","2");
        assertThatThrownBy(()->changeStatus(other,own,"CLOSED",false)).isInstanceOf(AuthorizationDeniedException.class);
        var before=store.detail(own,mine);changeStatus(mine,own,"TEMP_CLOSED",false);
        var after=store.detail(own,mine);assertThat(after.ownerEmployeeId()).isEqualTo("2");assertThat(after.deadlineAt()).isEqualTo(before.deadlineAt());
        assertThat(after.currentOwnershipId()).isEqualTo(before.currentOwnershipId());
        assertThat(store.list(hangzhou("crm:pool:private-read","2"),query("MINE",null)).items()).extracting(Row::id).containsExactly(mine);
        assertThatThrownBy(()->inTx(()->{store.claim(national("crm:pool:claim","4"),mine,new Claim(UUID.randomUUID().toString(),after.revision()));return null;})).isInstanceOf(StateConflictException.class);
    }

    @Test void temporaryClosureBlocksNewVisitAndOrderButDoesNotEraseExistingVisits() {
        String id=create("330105","暂停作业门店");claim(id,hangzhou("crm:pool:claim","2"));
        var lifecycle=new JdbcStoreLifecycleStore(jdbc,store);var visits=new JdbcStoreVisitStore(jdbc,store,lifecycle);
        var owner=hangzhou("crm:store:visit-write","2");var row=store.detail(owner,id);var cycle=lifecycle.current(tenant,id);
        var now=java.time.Instant.now();
        var policy=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("test",300);
        var command=new com.rigour.merchant.api.v1.model.StoreWorkModels.CheckIn(UUID.randomUUID().toString(),cycle.id(),row.longitude(),row.latitude(),row.coordinateSystem(),BigDecimal.ONE);
        var existing=inTx(()->visits.checkIn(owner,id,command,policy,now));
        changeStatus(id,hangzhou("crm:store:status-write","2"),"TEMP_CLOSED",false);
        var newVisit=new com.rigour.merchant.api.v1.model.StoreWorkModels.CheckIn(UUID.randomUUID().toString(),cycle.id(),row.longitude(),row.latitude(),row.coordinateSystem(),BigDecimal.ONE);
        assertThatThrownBy(()->inTx(()->visits.checkIn(owner,id,newVisit,policy,now.plusSeconds(60)))).isInstanceOf(StateConflictException.class).hasMessageContaining("停业");
        var order=new com.rigour.merchant.api.v1.model.StoreWorkModels.OrderAuthorization("1001",cycle.id(),UUID.randomUUID().toString());
        assertThatThrownBy(()->inTx(()->visits.authorize(hangzhou("crm:store:order-write","2"),id,order,now.plusSeconds(60)))).isInstanceOf(StateConflictException.class).hasMessageContaining("停业");
        assertThat(visits.visits(owner,id)).extracting(com.rigour.merchant.api.v1.model.StoreWorkModels.Visit::id).containsExactly(existing.id());
    }
    @Test void closureInvalidatesAnAlreadyReadRecoveryCandidate() {
        String id=create("330105","停业回收竞争");claim(id,hangzhou("crm:pool:claim","2"));
        var lifecycle=new JdbcStoreLifecycleStore(jdbc,store);var candidate=lifecycle.current(tenant,id);
        changeStatus(id,hangzhou("crm:store:status-write","2"),"CLOSED",false);
        var now=java.time.Instant.now().plusSeconds(86400);
        var facts=new com.rigour.order.api.v1.model.StoreOrderFacts(tenant,id,candidate.id(),now,"TEST",List.of(),false,null,null);
        assertThat(inTx(()->lifecycle.reconcile(candidate,facts,now)).outcome()).isEqualTo("RETRY");
        assertThat(lifecycle.current(tenant,id)).isNull();
        assertThat(store.detail(national("crm:store:library-read","1"),id).businessStatus()).isEqualTo("CLOSED");
    }

    @Test void reviewAndClosedStatusRequestsReplayWithoutReapplyingWrites() {
        var creator=hangzhou("crm:lead:create","2");var reviewer=national("crm:lead:review","1");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),"可靠重试门店","重试地址","330105",new BigDecimal("120.1"),new BigDecimal("30.1"),null,"POI_080113","GCJ02");
        var lead=inTx(()->submitRecognized(creator,proposal));
        var review=new Review(UUID.randomUUID().toString(),lead.revision(),true,"现场核实通过");
        var approved=inTx(()->store.review(reviewer,lead.id(),review));
        assertThat(inTx(()->store.review(reviewer,lead.id(),review))).isEqualTo(approved);
        assertThatThrownBy(()->inTx(()->store.review(reviewer,lead.id(),new Review(review.requestId(),review.revision(),false,review.reason())))).isInstanceOf(StateConflictException.class);
        String id=approved.resultStoreId();
        assertThat(store.detail(national("crm:store:library-read","1"),id).creationSource()).isEqualTo("MANUAL");
        claim(id,hangzhou("crm:pool:claim","2"));
        var owner=hangzhou("crm:store:status-write","2");
        var close=new BusinessStatusChange(UUID.randomUUID().toString(),store.detail(owner,id).revision(),"CLOSED","确认撤店",false);
        inTx(()->{store.businessStatus(owner,id,close);return null;});
        inTx(()->{store.businessStatus(owner,id,close);return null;});
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_event WHERE tenant_id=? AND request_id=?",Integer.class,tenant,close.requestId())).isEqualTo(1);
        assertThatThrownBy(()->inTx(()->{store.businessStatus(owner,id,new BusinessStatusChange(close.requestId(),close.revision(),"OPEN",close.reason(),false));return null;})).isInstanceOf(StateConflictException.class);
    }
    @Test void rejectedLeadResubmissionReplaysOnlyIdenticalPayload() {
        var creator=hangzhou("crm:lead:create","2");var reviewer=national("crm:lead:review","1");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),"重提幂等门店","初始地址","330105",BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","GCJ02");
        var lead=inTx(()->submitRecognized(creator,proposal));
        var rejected=inTx(()->store.review(reviewer,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),false,"补充地址")));
        var fixed=new LeadCommand(UUID.randomUUID().toString(),proposal.name(),"完整地址1号",proposal.areaCode(),proposal.longitude(),proposal.latitude(),null,proposal.storeTypeCode(),proposal.coordinateSystem());
        var command=new Resubmit(rejected.revision(),fixed);
        var pending=inTx(()->resubmitRecognized(creator,lead.id(),command));
        assertThat(inTx(()->resubmitRecognized(creator,lead.id(),command))).isEqualTo(pending);
        var altered=new Resubmit(rejected.revision(),new LeadCommand(fixed.requestId(),fixed.name(),"另一地址",fixed.areaCode(),fixed.longitude(),fixed.latitude(),fixed.publicPhone(),fixed.storeTypeCode(),fixed.coordinateSystem()));
        assertThatThrownBy(()->inTx(()->resubmitRecognized(creator,lead.id(),altered))).isInstanceOf(StateConflictException.class);
    }

    @Test void createLookupDoesNotUseAnAllOwnerCreateScopeToReadOthersPrivateStores() {
        String own=create("330105","同名查询本人"),other=create("330105","同名查询他人"),publicId=create("330105","同名查询公海");
        claim(own,hangzhou("crm:pool:claim","2"));claim(other,hangzhou("crm:pool:claim","3"));
        var creator=national("crm:lead:create","2");
        assertThat(store.lookup(creator,"同名查询","330100")).extracting(StoreMatch::id).containsExactlyInAnyOrder(own,publicId);
        var reviewer=national("crm:lead:review","1");
        assertThat(store.lookup(reviewer,"同名查询","330100")).extracting(StoreMatch::id).containsExactlyInAnyOrder(own,other,publicId);
    }
    @Test void pendingManualReportNeverBlocksVerifiedMapStoreOrOverridesItsCreationSource() {
        var author=national("crm:lead:create","2");
        var reviewer=national("crm:lead:review","1");
        var read=national("crm:pool:public-read","3");
        var poi=new Poi("TDT_53","新门店","星河路36号",null,null,"330105",
                new BigDecimal("120.100000"),new BigDecimal("30.200000"),"TIANDITU");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),poi.name(),poi.address(),poi.areaCode(),
                poi.longitude(),poi.latitude(),null,"POI_080113","GCJ02",null,true);
        var lead=inTx(()->store.submit(author,proposal,SIGN_PHOTO,
                new Result(Decision.UNAVAILABLE,"识别暂不可用"),new LeadMapCheck(null,"人工审核",true)));
        assertThat(lead.status()).isEqualTo("PENDING_REVIEW");
        assertThat(lead.resultStoreId()).isNull();
        var direct=inTx(()->store.admitCandidate(author,
                new AmapAdmission(UUID.randomUUID().toString(),poi.id(),poi.provider()),poi,null));
        assertThat(store.detail(read,direct.storeId()).poolType()).isEqualTo("PUBLIC");
        assertThatThrownBy(()->inTx(()->store.review(reviewer,lead.id(),
                new Review(UUID.randomUUID().toString(),lead.revision(),true,"不能再次建档",null,true))))
                .isInstanceOf(StateConflictException.class);
        var linked=inTx(()->store.review(reviewer,lead.id(),
                new Review(UUID.randomUUID().toString(),lead.revision(),true,"确认为同一门店",direct.storeId(),false)));
        assertThat(linked.resultStoreId()).isEqualTo(direct.storeId());
        assertThat(store.detail(read,direct.storeId()).creationSource()).isEqualTo("TIANDITU");
        assertThat(store.list(read,query("PUBLIC",null)).total()).isOne();
    }

    @Test void verifiedMapStoresWithDistinctDoorNumbersNeedNoManualLead() {
        var one=admit(poi("BSUSPECT01","连锁台球俱乐部","商场1-2号"));
        var two=admit(poi("BSUSPECT02","连锁台球俱乐部","商场12号"));
        assertThat(two.storeId()).isNotEqualTo(one.storeId());
        assertThat(store.list(national("crm:pool:public-read","1"),query("PUBLIC",null)).total()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE tenant_id=?",Integer.class,tenant)).isZero();
    }

    @Test void suspectedManualMatchNeedsExplicitReviewButDistinctAddressesCanBeApproved() {
        admit(poi("BSUSPECT01","连锁台球俱乐部","商场1-2号"));
        var other=poi("BSUSPECT02","连锁台球俱乐部","商场12号");
        var scope=national("crm:lead:review","1");
        var proposal=new LeadCommand(UUID.randomUUID().toString(),other.name(),other.address(),other.areaCode(),other.longitude(),other.latitude(),null,"POI_080113","GCJ02");
        var lead=inTx(()->submitRecognized(national("crm:lead:create","2"),proposal));
        assertThatThrownBy(()->inTx(()->store.review(scope,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),true,"尚未核实是否相同")))).isInstanceOf(StateConflictException.class).hasMessageContaining("疑似");
        var approved=inTx(()->store.review(scope,lead.id(),new Review(UUID.randomUUID().toString(),lead.revision(),true,"现场确认两个独立门牌",null,true)));
        assertThat(approved.resultStoreId()).isNotNull();
        assertThat(store.list(national("crm:store:library-read","1"),query("ALL",null)).total()).isEqualTo(2);
    }

    @Test void maintenanceDoesNotWaitForAnUncommittedClaimPolicyForeignKeyLock()throws Exception {
        maintenanceWhileOwnershipUncommitted(false);
    }
    @Test void maintenanceDoesNotWaitForAnUncommittedReturnPolicyLock()throws Exception {
        maintenanceWhileOwnershipUncommitted(true);
    }
    private void maintenanceWhileOwnershipUncommitted(boolean returning)throws Exception {
        String operated=create("330105","归属并发门店"),maintained=create("330105","资料并发门店");
        if(returning)claim(operated,hangzhou("crm:pool:claim","2"));
        var owner=hangzhou(returning?"crm:pool:release":"crm:pool:claim","2");
        long revision=store.detail(owner,operated).revision();
        var manager=national("crm:store:manage","1");var original=store.detail(manager,maintained);
        var ownerWritten=new CountDownLatch(1);var commitOwner=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)) {
            var ownership=executor.submit(()->inTx(()->{
                if(returning)store.release(owner,operated,new Release(UUID.randomUUID().toString(),revision,"并发退回验证"));
                else store.claim(owner,operated,new Claim(UUID.randomUUID().toString(),revision));
                ownerWritten.countDown();
                try {if(!commitOwner.await(15,TimeUnit.SECONDS))throw new IllegalStateException("Timed out waiting for maintenance verification");}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
                return true;
            }));
            try {
                assertThat(ownerWritten.await(10,TimeUnit.SECONDS)).isTrue();
                var maintenance=executor.submit(()->inTx(()->{
                    store.update(manager,maintained,new Update(original.revision(),UUID.randomUUID().toString(),original.name(),original.address(),"0571-22222222",original.storeTypeCode(),"并发维护不应等待其他门店的归属策略锁"));
                    return true;
                }));
                // The ownership transaction deliberately still holds its policy/FK locks here.
                assertThat(maintenance.get(8,TimeUnit.SECONDS)).isTrue();
                assertThat(ownership.isDone()).isFalse();
            } finally {commitOwner.countDown();}
            assertThat(ownership.get(10,TimeUnit.SECONDS)).isTrue();
        }
        assertThat(store.detail(manager,maintained).publicPhone()).isEqualTo("0571-22222222");
        assertThat(store.detail(manager,operated).poolType()).isEqualTo(returning?"PUBLIC":"PRIVATE");
    }

    @Test void cooperationViewRetainsFirstCooperationDateAfterClosure() {
        String id=create("330105","合作历史字段验证");
        jdbc.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED',first_cooperated_at='2026-05-01 03:00:00',last_order_at='2026-06-01 03:00:00' WHERE tenant_id=? AND store_id=?",tenant,id);
        var manager=national("crm:store:manage","1");
        var row=store.detail(manager,id);
        inTx(()->{store.businessStatus(manager,id,new BusinessStatusChange(UUID.randomUUID().toString(),row.revision(),"CLOSED","合作门店实地核实已停业",true));return null;});
        var history=store.list(national("crm:store:cooperation-read","1"),query("COOPERATED",null)).items().getFirst();
        assertThat(history.firstCooperatedAt()).isEqualTo(java.time.Instant.parse("2026-05-01T03:00:00Z"));
        assertThat(history.lastOrderAt()).isEqualTo(java.time.Instant.parse("2026-06-01T03:00:00Z"));
        assertThat(history.businessStatus()).isEqualTo("CLOSED");
        assertThat(store.list(national("crm:pool:public-read","1"),query("PUBLIC",null)).total()).isZero();
    }

    private String leadPageFixture(StoreScope creator,String area,String name,String address,String status,int sequence) {
        String id=Long.toString(com.baomidou.mybatisplus.core.toolkit.IdWorker.getId());
        jdbc.update("INSERT INTO crm_store_lead(id,tenant_id,request_type,proposed_name,proposed_address,proposed_admin_area_code,proposed_admin_area_version,proposed_longitude,proposed_latitude,proposed_coordinate_system,status_code,submitter_employee_id,submitted_at,request_id,created_at,updated_at,created_by,updated_by) VALUES(?,?,'CREATE_STORE',?,?,?,?,120,30,'GCJ02',?,?,DATE_ADD('2026-11-01 00:00:00',INTERVAL ? SECOND),?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),?,?)",
                id,creator.access().tenantId(),name,address,area,VERSION,status,creator.access().employeeId(),sequence,UUID.randomUUID().toString(),creator.access().userId(),creator.access().userId());
        return id;
    }
    @Test void leadPaginationReturnsRecordsBeyondOldHundredLimitWithRealTotalAndCreatorScope() {
        var creator=hangzhou("crm:lead:create","2");
        var ids=new ArrayList<String>();
        for(int i=0;i<105;i++)ids.add(leadPageFixture(creator,"330105","分页球馆"+i,"地址"+i,"PENDING_REVIEW",i));
        leadPageFixture(creator,"620102","外市本人提报","兰州地址","PENDING_REVIEW",200);
        leadPageFixture(hangzhou("crm:lead:create","3"),"330105","他人提报","他人地址","PENDING_REVIEW",201);
        var reader=hangzhou("crm:lead:read","2");
        var seen=new HashSet<String>();
        for(int page=1;page<=6;page++) {
            var result=store.leads(reader,false,page,20,null,null);
            assertThat(result.total()).isEqualTo(105);assertThat(result.page()).isEqualTo(page);assertThat(result.size()).isEqualTo(20);
            assertThat(result.items()).hasSize(page==6?5:20);
            for(var item:result.items())assertThat(seen.add(item.id())).isTrue();
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(ids);
        var last=store.leads(reader,false,6,20,null,null);
        assertThat(last.items()).extracting(Lead::id).containsExactly(ids.get(4),ids.get(3),ids.get(2),ids.get(1),ids.get(0));
        var beyond=store.leads(reader,false,Integer.MAX_VALUE,100,null,null);
        assertThat(beyond.items()).isEmpty();assertThat(beyond.total()).isEqualTo(105);
        assertThat(store.leads(national("crm:lead:read","4"),false,1,20,null,null).total()).isZero();
    }
    @Test void leadFiltersEscapeLikeWildcardsAndCountOnlyMatchingPersonalStatus() {
        var creator=hangzhou("crm:lead:create","2");
        String literal=leadPageFixture(creator,"330105","50%_!台球馆","商城一层","REJECTED",1);
        String address=leadPageFixture(creator,"330105","普通台球馆","50%_!路一号","APPROVED",2);
        leadPageFixture(creator,"330105","50ABC台球馆","其他地址","REJECTED",3);
        var reader=hangzhou("crm:lead:read","2");
        assertThat(store.leads(reader,false,1,20,"50%_!",null).items()).extracting(Lead::id).containsExactly(address,literal);
        var rejected=store.leads(reader,false,1,20,"50%_!","REJECTED");
        assertThat(rejected.total()).isEqualTo(1);assertThat(rejected.items()).extracting(Lead::id).containsExactly(literal);
        assertThat(store.leads(reader,false,1,20,"不存在",null).total()).isZero();
    }
    @Test void leadReviewPaginationIncludesAuthorizedSubmittersButNeverOtherCitiesOrCompletedReviews() {
        var creator=hangzhou("crm:lead:create","2");
        String mine=leadPageFixture(creator,"330105","杭州待审1","地址1","PENDING_REVIEW",1);
        String other=leadPageFixture(hangzhou("crm:lead:create","3"),"330105","杭州待审2","地址2","PENDING_REVIEW",2);
        leadPageFixture(creator,"330105","杭州已审","地址3","APPROVED",3);
        leadPageFixture(creator,"620102","兰州待审","地址4","PENDING_REVIEW",4);
        var reviewer=hangzhou("crm:lead:review","1");
        var first=store.leads(reviewer,true,1,1,null,null);
        var second=store.leads(reviewer,true,2,1,null,"PENDING_REVIEW");
        assertThat(first.total()).isEqualTo(2);assertThat(second.total()).isEqualTo(2);
        assertThat(first.items()).extracting(Lead::id).containsExactly(mine);assertThat(second.items()).extracting(Lead::id).containsExactly(other);
        var limited=scope("crm:lead:review","1",List.of(nationalGrant()),true,List.of(new StoreAccessView.Area(VERSION,"330100")),Map.of());
        assertThat(store.leads(limited,true,1,20,null,null).total()).isEqualTo(2);
        var empty=scope("crm:lead:review","1",List.of(nationalGrant()),true,List.of(),Map.of());
        assertThat(store.leads(empty,true,1,20,null,null)).isEqualTo(new LeadPage(0,List.of(),1,20));
    }


    @Test void cachedAdministrativeAggregatesSurvivePanningAndClaimInvalidatesListsAndMap() {
        String first=create("330105","缓存认领一"),second=create("330106","缓存认领二");
        var observed=org.mockito.Mockito.spy(new JdbcTemplate(jdbc.getDataSource()));
        var cached=new JdbcStorePoolStore(observed);
        var values=new java.util.concurrent.ConcurrentHashMap<String,byte[]>();
        var backend=new com.rigour.shared.cache.CacheStore(){
            public java.util.Optional<byte[]> get(String t,String k){return java.util.Optional.ofNullable(values.get(t+k));}
            public void put(String t,String k,byte[] v,java.time.Duration ttl){values.put(t+k,v);}
            public void evict(String t,String k){values.remove(t+k);}
            public boolean tryLock(String t,String k,String token,java.time.Duration ttl){return true;}
            public void unlock(String t,String k,String token){}
        };
        var versions=new com.rigour.merchant.infrastructure.cache.JdbcCacheVersions(jdbc);
        var cache=new com.rigour.shared.cache.QueryCache(backend,versions,()->"verified-test-actor",()->false,null,"map-test",2097152,4);
        org.springframework.test.util.ReflectionTestUtils.setField(cached,"queryCache",cache);
        var scope=national("crm:pool:public-read","1");var q=query("PUBLIC",null);
        assertThat(inTx(()->cached.map(scope,q,Set.of(),new MapWindow(null,null,null,null,5d))).total()).isEqualTo(2);
        org.mockito.Mockito.clearInvocations(observed);
        var panned=inTx(()->cached.map(scope,q,Set.of(),new MapWindow(120d,30d,121d,31d,5d)));
        assertThat(panned.points().getFirst().count()).isEqualTo(2);
        assertThat(org.mockito.Mockito.mockingDetails(observed).getInvocations().stream()
                .filter(call->call.getArguments().length>0&&call.getArguments()[0] instanceof String sql&&sql.contains("GROUP BY area_code"))).isEmpty();
        assertThat(inTx(()->cached.list(scope,q,Set.of())).total()).isEqualTo(2);
        var window=new MapWindow(null,null,null,null,15d);
        var members=inTx(()->cached.mapStores(scope,q,Set.of(),window,"GCJ02"));
        org.mockito.Mockito.clearInvocations(observed);
        assertThat(inTx(()->cached.mapStores(scope,q,Set.of(),window,"GCJ02"))).isEqualTo(members);
        org.mockito.Mockito.verifyNoInteractions(observed);
        var claimer=hangzhou("crm:pool:claim","2");
        inTx(()->{cached.claim(claimer,first,new Claim(UUID.randomUUID().toString(),cached.detail(claimer,first).revision()));return null;});
        assertThat(inTx(()->cached.list(scope,q,Set.of())).items()).extracting(Row::id).containsExactly(second);
        assertThat(inTx(()->cached.map(scope,q,Set.of(),new MapWindow(null,null,null,null,5d))).total()).isEqualTo(1);
        assertThat(inTx(()->cached.mapStores(scope,q,Set.of(),window,"GCJ02"))).isNotEqualTo(members);
        assertThat(inTx(()->cached.list(hangzhou("crm:pool:private-read","2"),query("MINE",null),Set.of())).items()).extracting(Row::id).containsExactly(first);
        assertThat(inTx(()->cached.list(hangzhou("crm:pool:private-read","3"),query("MINE",null),Set.of())).total()).isZero();
    }

    @Test void humanSubmissionRetainsRequiredPhotoWhenLocalOcrIsBusy() {
        var scope=hangzhou("crm:lead:create","2");
        var c=new LeadCommand(UUID.randomUUID().toString(),"门头待核实","测试路128号","330105",
                new BigDecimal("120.2"),new BigDecimal("30.1"),null,"POI_080113","GCJ02",null,true);
        var unavailable=Result.unavailable("本地识别繁忙");
        assertThatThrownBy(()->inTx(()->store.submit(scope,c,null,unavailable,LeadMapCheck.missing())))
                .isInstanceOf(RequestValidationException.class);
        var pending=inTx(()->store.submit(scope,c,SIGN_PHOTO,unavailable,LeadMapCheck.missing()));
        assertThat(pending.status()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.resultStoreId()).isNull();
        assertThat(pending.hasStorefrontPhoto()).isTrue();
        assertThat(pending.reviewReason()).contains("复核门头");
    }

    @Test void unresolvedLocationsStayInHumanReviewEvenWithMatchingPhotoAndName() {
        var author=hangzhou("crm:lead:create","2");
        var c = new LeadCommand(UUID.randomUUID().toString(),"新开球房","测试路288号","330105",
                new BigDecimal("120.2"),new BigDecimal("30.1"),null,"POI_080113","GCJ02",null,true);
        var lead = inTx(()->submitRecognized(author,c));
        assertThat(lead.locationPending()).isTrue();
        assertThat(lead.hasStorefrontPhoto()).isTrue();
        assertThat(lead.status()).isEqualTo("PENDING_REVIEW");
        assertThat(lead.reviewReason()).contains("人工核验");
        assertThat(lead.resultStoreId()).isNull();
        assertThat(inTx(()->submitRecognized(author,c)).id()).isEqualTo(lead.id());
        var changed = new LeadCommand(c.requestId(),c.name(),c.address(),c.areaCode(),c.longitude(),c.latitude(),
                null,c.storeTypeCode(),c.coordinateSystem());
        assertThatThrownBy(()->inTx(()->submitRecognized(author,changed))).isInstanceOf(StateConflictException.class);
        var rejected=inTx(()->store.review(national("crm:lead:review","1"),lead.id(),
                new Review(UUID.randomUUID().toString(),lead.revision(),false,"请核实门牌")));
        var legacy=new LeadCommand(UUID.randomUUID().toString(),c.name(),"测试路289号",c.areaCode(),
                c.longitude(),c.latitude(),null,c.storeTypeCode(),c.coordinateSystem());
        assertThat(store.mapCheckRedundant(author,legacy,lead.id())).isTrue();
        assertThat(store.mapCheckRedundant(hangzhou("crm:lead:create","3"),legacy,lead.id())).isFalse();
        assertThat(store.mapCheckRedundant(author,legacy,null)).isFalse();
        var second=inTx(()->resubmitRecognized(author,lead.id(),new Resubmit(rejected.revision(),legacy)));
        assertThat(second.status()).isEqualTo("PENDING_REVIEW");
        assertThat(second.locationPending()).isTrue();
        assertThat(second.resultStoreId()).isNull();
        var approval = new Review(UUID.randomUUID().toString(),second.revision(),true,"已核验门牌、门头和坐标");
        var approved = inTx(()->store.review(national("crm:lead:review","1"),second.id(),approval));
        String storeId = approved.resultStoreId();
        assertThat(storeId).isNotBlank();
        assertThat(inTx(()->store.review(national("crm:lead:review","1"),second.id(),approval)).resultStoreId()).isEqualTo(storeId);
        var publicRow=store.detail(hangzhou("crm:pool:public-read","2"),storeId);
        assertThat(publicRow.poolType()).isEqualTo("PUBLIC");
        assertThat(publicRow.primaryPoi()).isNull();
        assertThat(publicRow.creationSource()).isEqualTo("MANUAL");
        assertThat(publicRow.coordinateSystem()).isEqualTo("GCJ02");
        inTx(()->{store.claim(hangzhou("crm:pool:claim","2"),storeId,
                new Claim(UUID.randomUUID().toString(),publicRow.revision())); return null;});
        assertThat(store.detail(hangzhou("crm:pool:private-read","2"),storeId).ownerEmployeeId()).isEqualTo("2");
    }
}
