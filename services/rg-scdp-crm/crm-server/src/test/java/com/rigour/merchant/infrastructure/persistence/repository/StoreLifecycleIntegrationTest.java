package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import com.rigour.merchant.api.v1.model.NearbyModels;
import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.merchant.application.service.StoreWorkService;
import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.application.service.StoreLifecycleService;
import com.rigour.order.api.v1.model.StoreOrderFacts;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class StoreLifecycleIntegrationTest {
    static JdbcTemplate db;static TransactionTemplate tx;
    JdbcStorePoolStore pool;JdbcStoreLifecycleStore lifecycle;JdbcStoreVisitStore visits;
    String tenant,store,ownership;Instant t;
    @BeforeAll static void database() {
        JdbcStorePoolStoreTest.setup();
        db=JdbcStorePoolStoreTest.jdbc;
        tx=JdbcStorePoolStoreTest.tx;
    }
    @AfterAll static void stop() { JdbcStorePoolStoreTest.stopContainer(); }
    <T>T transaction(Supplier<T> work){return tx.execute(s->work.get());}
    StoreScope scope(String action,String employee){return scope(tenant,action,employee);}
    StoreScope scope(String tenantId,String action,String employee){return new StoreScope(new StoreAccessView(tenantId,"actor-"+employee,action,1,employee,"E"+employee,"员工"+employee,"10",Set.of(action),List.of(new StoreAccessView.Grant("ALL",List.of(),false,true,List.of())),false,List.of()),new AdminDivisionCatalog("TEST","fixture","fixture",List.of(new AdminDivisionCatalog.Node("330000","浙江","PROVINCE",null,"EAST"),new AdminDivisionCatalog.Node("330100","杭州","PREFECTURE","330000",null),new AdminDivisionCatalog.Node("330102","上城","COUNTY","330100",null))),Map.of());}
    @BeforeEach void fixture(){
        pool=new JdbcStorePoolStore(db);lifecycle=new JdbcStoreLifecycleStore(db,pool);visits=new JdbcStoreVisitStore(db,pool,lifecycle);tenant=UUID.randomUUID().toString();var s=scope("crm:store:manage","1");
        transaction(()->{pool.publishPolicy(s,new com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Publish(0,UUID.randomUUID().toString(),24,7,60,48,60,24,"测试初始规则"));return null;});
        var lead=transaction(()->pool.submit(s,new LeadCommand(UUID.randomUUID().toString(),"测试门店","测试地址","330102",new BigDecimal("120.1"),new BigDecimal("30.1"),null),JdbcStorePoolStoreTest.SIGN_PHOTO,JdbcStorePoolStoreTest.MATCHED,new com.rigour.merchant.application.service.LeadMapCheck(null,"多个高德候选待人工核实",true)));
        store=transaction(()->pool.review(scope("crm:lead:review","2"),lead.id(),new Review(UUID.randomUUID().toString(),1,true,"测试核实"))).resultStoreId();
        transaction(()->{pool.claim(s,store,new Claim(UUID.randomUUID().toString(),1));return null;});ownership=lifecycle.current(tenant,store).id();t=Instant.now().minusSeconds(100*86400L).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        db.update("UPDATE crm_store_ownership SET started_at=?,deadline_at=? WHERE tenant_id=? AND id=?",Timestamp.from(t),Timestamp.from(t.plusSeconds(86400)),tenant,ownership);
        db.update("UPDATE crm_store_summary SET deadline_at=? WHERE tenant_id=? AND store_id=?",Timestamp.from(t.plusSeconds(86400)),tenant,store);
    }
    StoreOrderFacts facts(Instant now,boolean pending,StoreOrderFacts.Fact... orders){return new StoreOrderFacts(tenant,store,ownership,now,"STORE_ORDER_V1",List.of(orders),pending,orders.length==0?null:orders[0].effectiveAt(),orders.length==0?null:orders[0].effectiveAt());}
    @Test void privateListReadReconcilesOnlyTheCurrentOwnersDueStoresAndRespectsHolds() {
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var refs=org.mockito.Mockito.mock(com.rigour.merchant.application.port.out.StoreReferenceClient.class);
        var own=scope("crm:pool:private-read","1");
        org.mockito.Mockito.when(refs.access("crm:pool:private-read")).thenReturn(own.access());
        org.mockito.Mockito.when(refs.divisions()).thenReturn(own.catalog());
        var facts=new JdbcStoreFactStore(db,new tools.jackson.databind.ObjectMapper(),lifecycle);
        var cycles=new StoreLifecycleService(lifecycle,facts,Clock.fixed(now,ZoneOffset.UTC));
        var service=new com.rigour.merchant.application.service.StorePoolService(refs,null,pool,null,cycles,null);
        var query=new Query("MINE",null,null,null,null,null,null,null,null,null,null,20);
        assertThat(lifecycle.dueForOwner(tenant,"2",now)).isEmpty();
        assertThat(lifecycle.dueForOwner(UUID.randomUUID().toString(),"1",now)).isEmpty();
        db.update("UPDATE crm_store_ownership SET hold_reason='PENDING_REVIEW',hold_until=? WHERE tenant_id=? AND id=?",Timestamp.from(now.plusSeconds(30)),tenant,ownership);
        assertThat(transaction(()->service.list(query)).items()).extracting(Row::id).containsExactly(store);
        db.update("UPDATE crm_store_ownership SET hold_until=? WHERE tenant_id=? AND id=?",Timestamp.from(now.minusSeconds(1)),tenant,ownership);
        var list=transaction(()->service.list(query));
        assertThat(list.total()).isZero();
        assertThat(list.items()).isEmpty();
        var publicRow=pool.detail(scope("crm:pool:public-read","1"),store);
        assertThat(publicRow.cooldownUntil()).isEqualTo(now.plus(Duration.ofHours(48)));
        assertThat(publicRow.claimBlockedReason()).isEqualTo("本人冷却中");
    }
    @Test void directPrivateDetailRechecksExpiryBeforeItCanOfferVisit() {
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var refs=org.mockito.Mockito.mock(com.rigour.merchant.application.port.out.StoreReferenceClient.class);
        var own=scope("crm:pool:private-read","1");
        org.mockito.Mockito.when(refs.access("crm:pool:private-read")).thenReturn(own.access());
        org.mockito.Mockito.when(refs.access("crm:pool:public-read")).thenReturn(scope("crm:pool:public-read","1").access());
        org.mockito.Mockito.when(refs.divisions()).thenReturn(own.catalog());
        var service=new com.rigour.merchant.application.service.StorePoolService(refs,null,pool,null,
                new StoreLifecycleService(lifecycle,new JdbcStoreFactStore(db,new tools.jackson.databind.ObjectMapper(),lifecycle),Clock.fixed(now,ZoneOffset.UTC)),null);
        transaction(()->{
            assertThatThrownBy(()->service.detail(store,"MINE")).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
            return null;
        });
        var result=service.detail(store,"PUBLIC");
        assertThat(result.poolType()).isEqualTo("PUBLIC");
        assertThat(result.cooldownUntil()).isEqualTo(now.plus(Duration.ofHours(48)));
    }
    @Test void scheduledCheckReturnsAnOverdueStoreToPublicWithoutAVisitAndCoolsOnlyItsFormerOwner(){
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        db.update("UPDATE crm_store_ownership SET next_check_at=? WHERE tenant_id=? AND id=?",Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")),tenant,ownership);
        var facts=new JdbcStoreFactStore(db,new tools.jackson.databind.ObjectMapper(),lifecycle);
        var service=new StoreLifecycleService(lifecycle,facts,Clock.fixed(now,ZoneOffset.UTC));
        assertThat(transaction(service::tick)).isPositive();
        assertThat(lifecycle.current(tenant,store)).isNull();
        assertThatThrownBy(()->pool.detail(scope("crm:pool:private-read","1"),store)).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        var formerOwner=pool.detail(scope("crm:pool:public-read","1"),store);
        assertThat(formerOwner.poolType()).isEqualTo("PUBLIC");
        assertThat(formerOwner.claimBlockedReason()).isEqualTo("本人冷却中");
        assertThat(formerOwner.cooldownUntil()).isEqualTo(now.plus(Duration.ofHours(48)));
        assertThat(pool.detail(scope("crm:pool:public-read","2"),store).claimBlockedReason()).isNull();
    }
    RefreshResult refresh(Instant now,StoreOrderFacts facts){var c=lifecycle.current(tenant,store);return transaction(()->lifecycle.reconcile(c,facts,now));}
    Visit visitAt(Instant time){var s=scope("crm:store:visit-write","1");var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300),time));v=submit(v,time.plusSeconds(600));var value=appeal(v,time.plusSeconds(610));return transaction(()->visits.review(scope("crm:store:visit-review","2"),store,value.id(),new ReviewVisit(value.revision(),"EFFECTIVE","主管核验证据通过"),time.plusSeconds(650)));}
    Visit appeal(Visit visit,Instant now){
        db.update("UPDATE crm_visit SET verification_state='INSUFFICIENT' WHERE tenant_id=? AND id=?",tenant,visit.id());
        var store=new JdbcStoreVisitVerificationStore(db);
        transaction(()->store.appeal(scope("crm:store:visit-write","1"),this.store,visit.id(),new com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.AppealCommand(visit.revision(),UUID.randomUUID().toString(),"请核对现场证据"),now));
        return visits.visits(scope("crm:store:history-read","1"),this.store).stream().filter(v->v.id().equals(visit.id())).findFirst().orElseThrow();
    }
    Visit submit(Visit v,Instant now){return transaction(()->visits.submit(scope("crm:store:visit-write","1"),store,v.id(),new SubmitVisit(v.revision(),"拜访结果",List.of("dev/photo.jpg")),now));}
    @Test void unchangedPollingDoesNotInvalidateAnOpenStatusFormButActualOrderChangesDo(){
        var s=scope("crm:store:status-write","1");
        var opened=pool.detail(s,store);var cycle=lifecycle.current(tenant,store);
        assertThat(refresh(t.plusSeconds(60),facts(t,false)).outcome()).isEqualTo("PROTECTED");
        assertThat(refresh(t.plusSeconds(120),facts(t,false)).outcome()).isEqualTo("PROTECTED");
        assertThat(pool.detail(s,store).revision()).isEqualTo(opened.revision());
        assertThat(lifecycle.current(tenant,store).revision()).isGreaterThan(cycle.revision());
        assertThat(transaction(()->lifecycle.reconcile(cycle,facts(t,false),t.plusSeconds(180))).outcome()).isEqualTo("RETRY");
        transaction(()->{pool.businessStatus(s,store,new BusinessStatusChange(UUID.randomUUID().toString(),opened.revision(),"TEMP_CLOSED","装修核实",false));return null;});
        var beforeOrder=pool.detail(s,store);
        var order=new StoreOrderFacts.Fact("123",ownership,"1",t.plusSeconds(30),1);
        refresh(t.plusSeconds(240),facts(t,false,order));
        assertThat(pool.detail(s,store).revision()).isGreaterThan(beforeOrder.revision());
        assertThatThrownBy(()->transaction(()->{pool.businessStatus(s,store,new BusinessStatusChange(UUID.randomUUID().toString(),beforeOrder.revision(),"CLOSED","旧页面操作",false));return null;})).hasMessageContaining("状态已变化");
        var afterOrder=pool.detail(s,store);
        refresh(t.plusSeconds(300),facts(t,false,order));
        assertThat(pool.detail(s,store).revision()).isEqualTo(afterOrder.revision());
    }
    @Test void firstVisitExpiresExactlyAtBoundaryAndOnlyOriginalEmployeeCools(){
        assertThat(refresh(t.plusSeconds(86400-1),facts(t,false)).outcome()).isEqualTo("PROTECTED");
        assertThat(refresh(t.plusSeconds(86400),facts(t,false)).outcome()).isEqualTo("RELEASED");
        assertThat(db.queryForObject("SELECT TIMESTAMPDIFF(SECOND,ended_at,cooldown_until) FROM crm_store_ownership WHERE id=?",Long.class,ownership)).isEqualTo(172800);
        assertThat(db.queryForObject("SELECT owner_employee_id FROM crm_store_ownership WHERE id=?",Long.class,ownership)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT pool_type FROM crm_store_summary WHERE tenant_id=? AND store_id=?",String.class,tenant,store)).isEqualTo("PUBLIC");
    }
    @Test void firstAndRepeatVisitExtendSevenDaysAndHaveCompanySequence(){var first=visitAt(t.plusSeconds(3600));var second=visitAt(t.plusSeconds(2*86400));assertThat(first.visitType()).isEqualTo("INITIAL");assertThat(second.visitType()).isEqualTo("REVISIT");assertThat(second.storeVisitNo()).isEqualTo(2);assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(t.plusSeconds(9*86400));assertThat(refresh(t.plusSeconds(9*86400),facts(t,false)).outcome()).isEqualTo("RELEASED");}
    @Test void currentOrderEnablesSixtyDaysAndVisitExtendsWithoutChangingOrderTime(){var order=new StoreOrderFacts.Fact("123",ownership,"1",t.plusSeconds(3600),1);assertThat(refresh(t.plusSeconds(7200),facts(t,false,order)).phase()).isEqualTo("COOPERATING");visitAt(t.plusSeconds(50*86400));assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(t.plusSeconds(110*86400));assertThat(db.queryForObject("SELECT last_order_at FROM crm_store_summary WHERE tenant_id=? AND store_id=?",Timestamp.class,tenant,store).toInstant()).isEqualTo(order.effectiveAt());assertThat(refresh(t.plusSeconds(110*86400),facts(t,false,order)).outcome()).isEqualTo("RELEASED");assertThat(pool.detail(scope("crm:store:manage","2"),store).cooperationStatus()).isEqualTo("COOPERATED");}
    @Test void submittedVisitProtectsWithoutWaitingForEffectiveReview(){var s=scope("crm:store:visit-write","1");var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",null),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300),t.plusSeconds(3600)));submit(v,t.plusSeconds(7200));assertThat(refresh(t.plusSeconds(86400),facts(t,false)).outcome()).isEqualTo("PROTECTED");}
    @Test void shortCompletedVisitProtectsSevenDaysWithoutInflatingEffectiveMetrics(){
        var s=scope("crm:store:visit-write","1");
        var first=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300),t.plusSeconds(3600)));
        submit(first,t.plusSeconds(3658));
        db.update("UPDATE crm_visit SET status_code='INVALID',verification_state='FAILED',review_source='AUTOMATIC',review_reason='RECORDING_TOO_SHORT' WHERE tenant_id=? AND id=?",tenant,first.id());
        assertThat(refresh(t.plusSeconds(86400),facts(t,false)).outcome()).isEqualTo("PROTECTED");
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(first.visitedAt().plusSeconds(7*86400));
        assertThat(db.queryForObject("SELECT last_valid_visit_at FROM crm_store_ownership WHERE tenant_id=? AND id=?",Timestamp.class,tenant,ownership)).isNull();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND store_id=? AND status_code='EFFECTIVE'",Long.class,tenant,store)).isZero();
        var next=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300),t.plusSeconds(2*86400)));
        submit(next,t.plusSeconds(2*86400+58));
        assertThat(refresh(t.plusSeconds(3*86400),facts(t,false)).deadline()).isEqualTo(t.plusSeconds(9*86400));
        assertThat(refresh(t.plusSeconds(9*86400),facts(t,false)).outcome()).isEqualTo("RELEASED");
    }
    @Test void sourceFailureHoldsAndRecoveryResumesAfterAuthorityReturns(){var c=lifecycle.current(tenant,store);assertThat(transaction(()->lifecycle.hold(c,t.plusSeconds(86400))).holdReason()).isEqualTo("SOURCE_UNAVAILABLE");assertThat(lifecycle.current(tenant,store)).isNotNull();assertThat(refresh(t.plusSeconds(86460),facts(t,false)).outcome()).isEqualTo("RELEASED");}
    @Test void authorizationRevisionInvalidatesPreviouslyReadRecoveryCandidate(){var before=lifecycle.current(tenant,store);var s=scope("crm:store:order-write","1");var c=new OrderAuthorization("55",ownership,UUID.randomUUID().toString());var permit=transaction(()->visits.authorize(s,store,c,t.plusSeconds(60)));assertThat(transaction(()->visits.authorize(s,store,c,t.plusSeconds(120)))).isEqualTo(permit);assertThat(transaction(()->lifecycle.reconcile(before,facts(t,false),t.plusSeconds(86400))).outcome()).isEqualTo("RETRY");}
    @Test void oldCycleOrderCannotProtectThisOwner(){var order=new StoreOrderFacts.Fact("123","999","2",t.plusSeconds(60),1);assertThat(refresh(t.plusSeconds(86400),facts(t,false,order)).outcome()).isEqualTo("RELEASED");assertThat(pool.detail(scope("crm:store:manage","2"),store).cooperationStatus()).isEqualTo("COOPERATED");}
    @Test void cancelledOrderKeepsOriginalVisitTimeAndReviewWithoutAppealCannotRevokeIt(){var v=visitAt(t.plusSeconds(3600));var order=new StoreOrderFacts.Fact("123",ownership,"1",t.plusSeconds(7200),1);refresh(t.plusSeconds(8000),facts(t,false,order));assertThat(refresh(t.plusSeconds(9000),facts(t,false)).deadline()).isEqualTo(t.plusSeconds(3600+7*86400));assertThatThrownBy(()->transaction(()->visits.review(scope("crm:store:visit-review","2"),store,v.id(),new ReviewVisit(v.revision(),"VOID","重复或错误证据撤销"),t.plusSeconds(10000)))).isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(t.plusSeconds(3600+7*86400));}
    @Test void checkinRetryIsIdempotentAndLateNewWorkIsRejected(){var s=scope("crm:store:visit-write","1");var c=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",null);var first=transaction(()->visits.checkIn(s,store,c,new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300),t.plusSeconds(3600)));assertThat(transaction(()->visits.checkIn(s,store,c,new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300),t.plusSeconds(7200))).visitedAt()).isEqualTo(first.visitedAt());assertThatThrownBy(()->submit(first,t.plusSeconds(86400))).hasMessageContaining("到期");assertThat(refresh(t.plusSeconds(86400),facts(t,false)).outcome()).isEqualTo("RELEASED");}
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"CONTACTED,COMMUNICATED","OTHER_NO_CONTACT,VISITED"})
    void shortRecordingKeepsTheReportedVisitAndOnlyExcludesItFromEffectiveCount(String outcome,String expected) {
        var s=scope("crm:store:visit-write","1");
        String capture=UUID.randomUUID().toString();
        var policy=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500,0,1,true,600,30,false,false,false,null);
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),policy,t.plusSeconds(600)));
        var end=v.visitedAt().plusSeconds(900);
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",1,end,v.visitedAt(),end,end,outcome,"实际作业",1,599999L,"TECHNICALLY_VERIFIED",null,null,false);
        transaction(()->{source().acceptEvidence(evidence,end);return null;});
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo(expected);
        assertThat(db.queryForObject("SELECT status_code FROM crm_visit WHERE tenant_id=? AND id=?",String.class,tenant,v.id())).isEqualTo("SUBMITTED");
        assertThat(db.queryForObject("SELECT valid_visit_count FROM crm_store_summary WHERE tenant_id=? AND store_id=?",Integer.class,tenant,store)).isZero();
    }

    @Test void automaticEvidenceUsesOriginalVisitTimeAndDoesNotOverrideManualRejection(){
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        assertThatThrownBy(()->submit(v,t.plusSeconds(1200))).isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);
        var source=new JdbcStoreFactStore(db,new tools.jackson.databind.ObjectMapper(),lifecycle);
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",1,t.plusSeconds(86400),v.visitedAt(),t.plusSeconds(1200),t.plusSeconds(1200),"CONTACTED","证据完整",1,null,null,null,null,false);
        transaction(()->{source.acceptEvidence(evidence,t.plusSeconds(86400));return null;});
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(v.visitedAt().plusSeconds(7*86400));
        var effective=visits.visits(s,store).getFirst();assertThat(effective.status()).isEqualTo("EFFECTIVE");assertThat(effective.storeVisitNo()).isEqualTo(1);
        var appealed=appeal(effective,t.plusSeconds(86450));
        transaction(()->visits.review(scope("crm:store:visit-review","2"),store,v.id(),new ReviewVisit(appealed.revision(),"INVALID","申诉后核对原始记录不符合要求"),t.plusSeconds(86500)));
        var current=lifecycle.current(tenant,store);
        transaction(()->{source.acceptEvidence(evidence,t.plusSeconds(86600));return null;});
        refresh(t.plusSeconds(86600),facts(t,false));
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo("INVALID");assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(v.visitedAt().plusSeconds(7*86400));
    }
    @Test void objectivePassRiskInvalidationRetryAndAppealShareOneResult(){
        String capture=UUID.randomUUID().toString();var owner=scope("crm:store:visit-write","1");var reviewer=scope("crm:store:visit-review","2");
        var policy=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500,10,1,true,600,30,true,true,true,BigDecimal.ONE);
        var v=transaction(()->visits.checkIn(owner,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),policy,t.plusSeconds(600)));
        var source=source();
        java.util.function.LongFunction<com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence> evidence=revision->new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",revision,t.plusSeconds(1300),v.visitedAt(),t.plusSeconds(1200),t.plusSeconds(1200),"CONTACTED","正常拜访",1,600000L,"TECHNICALLY_VERIFIED",null,null,false,null,null,null,"FAILED",null);
        transaction(()->{source.acceptEvidence(evidence.apply(1),t.plusSeconds(1300));return null;});
        var effective=visits.visits(owner,store).getFirst();assertThat(effective.status()).isEqualTo("EFFECTIVE");assertThat(effective.reviewSource()).isEqualTo("AUTOMATIC");
        assertThat(db.queryForObject("SELECT valid_visit_count FROM crm_store_summary WHERE tenant_id=? AND store_id=?",Long.class,tenant,store)).isEqualTo(1);
        var command=new InvalidateVisit(effective.revision(),"风控查验记录不实");
        assertThatThrownBy(()->transaction(()->{visits.invalidate(reviewer,store,v.id(),command,t.plusSeconds(1400));throw new IllegalStateException("rollback");})).hasMessage("rollback");
        assertThat(visits.visits(owner,store).getFirst().status()).isEqualTo("EFFECTIVE");
        var invalid=transaction(()->visits.invalidate(reviewer,store,v.id(),command,t.plusSeconds(1400)));
        assertThat(invalid.status()).isEqualTo("INVALID");assertThat(invalid.reviewSource()).isEqualTo("RISK");
        assertThat(transaction(()->visits.invalidate(reviewer,store,v.id(),command,t.plusSeconds(1401))).revision()).isEqualTo(invalid.revision());
        assertThat(db.queryForObject("SELECT phase FROM crm_store_summary WHERE tenant_id=? AND store_id=?",String.class,tenant,store)).isEqualTo("FIRST_VISIT");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND store_id=? AND status_code='EFFECTIVE'",Long.class,tenant,store)).isZero();
        var event=db.queryForMap("SELECT actor_user_id,reason,before_data,after_data FROM crm_store_event WHERE tenant_id=? AND object_id=? AND event_type='VISIT_INVALIDATED'",tenant,v.id());
        assertThat(event.get("actor_user_id")).isEqualTo("actor-2");assertThat(event.get("reason")).isEqualTo(command.reason());
        assertThat(event.get("before_data").toString()).contains("EFFECTIVE");assertThat(event.get("after_data").toString()).contains("RISK","INVALID");
        transaction(()->{source.acceptEvidence(evidence.apply(2),t.plusSeconds(1500));return null;});
        assertThat(visits.visits(owner,store).getFirst().reviewSource()).isEqualTo("RISK");
        var verification=new JdbcStoreVisitVerificationStore(db);
        assertThat(verification.read(owner,store,v.id()).canAppeal()).isTrue();
        var appealed=transaction(()->verification.appeal(owner,store,v.id(),new com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.AppealCommand(invalid.revision(),UUID.randomUUID().toString(),"请核对现场材料"),t.plusSeconds(1600)));
        transaction(()->visits.review(reviewer,store,v.id(),new ReviewVisit(appealed.revision(),"EFFECTIVE","原始材料已核实"),t.plusSeconds(1700)));
        assertThat(db.queryForObject("SELECT valid_visit_count FROM crm_store_summary WHERE tenant_id=? AND store_id=?",Long.class,tenant,store)).isEqualTo(1);
        assertThat(verification.read(owner,store,v.id()).state()).isEqualTo("PASSED");
    }
    @Test void riskCannotInvalidateAnUnsubmittedVisit(){
        var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        assertThatThrownBy(()->transaction(()->visits.invalidate(scope("crm:store:visit-review","2"),store,v.id(),new InvalidateVisit(v.revision(),"不能提前判定"),t.plusSeconds(601)))).hasMessageContaining("有效拜访");
    }
    @Test void cancellingCaptureDoesNotCreateProtectionAndAllowsFreshCheckin(){
        var s=scope("crm:store:visit-write","1");
        var policy=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",300);
        var first=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),policy,t.plusSeconds(600)));
        var command=new CancelVisit(first.revision(),"并发采集冲突");
        var cancelled=transaction(()->visits.cancel(s,store,first.id(),command,t.plusSeconds(601)));
        assertThat(cancelled.status()).isEqualTo("INVALID");assertThat(cancelled.qualifiedAt()).isNull();
        assertThat(transaction(()->visits.cancel(s,store,first.id(),command,t.plusSeconds(602)))).isEqualTo(cancelled);
        var next=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),policy,t.plusSeconds(603)));
        assertThat(next.id()).isNotEqualTo(first.id());
        assertThat(refresh(t.plusSeconds(86400),facts(t,false)).outcome()).isEqualTo("RELEASED");
    }

    JdbcStoreFactStore source(){return new JdbcStoreFactStore(db,new tools.jackson.databind.ObjectMapper(),lifecycle);}
    com.rigour.merchant.api.v1.model.StoreOrderResult orderResult(long seq,String status,boolean deleted){
        return new com.rigour.merchant.api.v1.model.StoreOrderResult(tenant,"101",store,ownership,"1","request-order",seq,
                "COMPLETED",status,deleted,new BigDecimal("5000"),t.plusSeconds(3600),t.plusSeconds(120),t.plusSeconds(4000));
    }
    @Test void orderedFactsRejectDuplicateAndStaleDeliveriesAndCancellationRemovesProtection(){
        var source=source();
        transaction(()->{source.acceptOrder(orderResult(2,"SUBMITTED",false),t.plusSeconds(4000));return null;});
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(t.plusSeconds(3600+60*86400));
        long revision=pool.detail(scope("crm:store:manage","1"),store).revision();
        transaction(()->{source.acceptOrder(orderResult(2,"SUBMITTED",false),t.plusSeconds(4100));source.acceptOrder(orderResult(1,"CANCELLED",false),t.plusSeconds(4200));return null;});
        assertThat(pool.detail(scope("crm:store:manage","1"),store).revision()).isEqualTo(revision);
        transaction(()->{source.acceptOrder(orderResult(3,"CANCELLED",false),t.plusSeconds(4300));return null;});
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(t.plusSeconds(86400));
        assertThat(source.orders(lifecycle.current(tenant,store),t.plusSeconds(4400)).orders()).isEmpty();
    }
    @Test void linkedOrdersDriveListWithoutChangingOwnershipOrNativeProtection() {
        String id=UUID.randomUUID().toString();
        db.update("""
                INSERT INTO crm_source_store_link(tenant_id,id,connector_id,source_system,binding_id,source_object_id,
                  source_code,customer_id,customer_code,historical_codes,store_id,branch_key,run_id,match_source_id,
                  evidence_version,effective_from,effective_to,status,revision,approved_by,approved_at,approval_reason)
                VALUES(?,?,UUID_TO_BIN(UUID()),'DINGHUOBAO',UUID_TO_BIN(UUID()),'0017','D-18',12,'C-11',
                  JSON_ARRAY(),?,'',UUID(),NULL,REPEAT('a',64),0,253402300799999,'ACTIVE',1,UUID(),NOW(),'测试')
                """,tenant,id,store);
        var before=lifecycle.current(tenant,store);
        var snapshot=new JdbcLinkedOrderDates(db,lifecycle);
        var reader=mock(SourceLinkStore.Orders.class);
        var sync=new com.rigour.merchant.application.service.LinkedOrderRefresh(reader,snapshot,Clock.fixed(t,ZoneOffset.UTC));
        var first=t.minusSeconds(100000);
        var last=t.plusSeconds(100);
        var link=new com.rigour.merchant.api.v1.model.SourceLink.OrderDates(id,store,first,last);
        when(reader.orderDates(tenant)).thenReturn(
                new com.rigour.merchant.api.v1.model.SourceLink.OrderSnapshot(tenant,List.of(link)));
        assertThat(snapshot.tenants()).contains(tenant);
        assertThat(transaction(()->sync.refresh(tenant))).isOne();
        assertThat(transaction(()->sync.refresh(tenant))).isZero();
        assertThat(lifecycle.current(tenant,store)).isEqualTo(before);
        var admin=scope("crm:store:manage","1");
        var detail=pool.detail(admin,store);
        assertThat(detail.cooperationStatus()).isEqualTo("COOPERATED");
        assertThat(detail.firstCooperatedAt()).isEqualTo(first);
        assertThat(detail.lastOrderAt()).isEqualTo(last);
        var list=new Query("COOPERATED",null,null,null,null,null,null,null,null,null,null,20);
        assertThat(pool.list(scope("crm:pool:cooperated-read","1"),list,Set.of(),Map.of()).items())
                .extracting(Row::id).containsExactly(store);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_store_order_fact WHERE tenant_id=?",Integer.class,tenant)).isZero();
        // 本轮真实成交可以延长保护，归店历史与其共存。撤回历史后只保留本轮。
        transaction(()->{source().acceptOrder(orderResult(1,"SUBMITTED",false),t.plusSeconds(4000));return null;});
        var current=lifecycle.current(tenant,store);
        assertThat(current.deadline()).isEqualTo(t.plusSeconds(3600+60*86400));
        assertThat(pool.detail(admin,store).firstCooperatedAt()).isEqualTo(first);
        var stale=snapshot.links(tenant);
        db.update("UPDATE crm_source_store_link SET status='REVOKED' WHERE tenant_id=? AND id=?",tenant,id);
        assertThatThrownBy(()->transaction(()->{
            snapshot.apply(tenant,List.of(new LinkedOrderDates.Change(store,stale,new LinkedOrderDates.Range(null,null))),t);
            return null;
        })).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->sync.refresh(tenant)).isInstanceOf(IllegalStateException.class);
        when(reader.orderDates(tenant)).thenReturn(
                new com.rigour.merchant.api.v1.model.SourceLink.OrderSnapshot(tenant,List.of()));
        assertThat(transaction(()->sync.refresh(tenant))).isOne();
        assertThat(lifecycle.current(tenant,store)).isEqualTo(current);
        assertThat(pool.detail(admin,store).firstCooperatedAt()).isEqualTo(t.plusSeconds(3600));
        transaction(()->{source().acceptOrder(orderResult(2,"CANCELLED",false),t.plusSeconds(4100));return null;});
        assertThat(pool.detail(admin,store).cooperationStatus()).isEqualTo("NEVER");
        assertThat(pool.detail(admin,store).lastOrderAt()).isNull();
        assertThat(pool.list(scope("crm:pool:cooperated-read","1"),list,Set.of(),Map.of()).items()).isEmpty();
    }

    @Test void priorOwnerResultUpdatesPublicHistoryWithoutRestoringOwnership(){
        refresh(t.plusSeconds(86400),facts(t,false));
        transaction(()->{source().acceptOrder(orderResult(1,"SUBMITTED",false),t.plusSeconds(86500));return null;});
        assertThat(lifecycle.current(tenant,store)).isNull();
        var detail=pool.detail(scope("crm:store:manage","1"),store);
        assertThat(detail.cooperationStatus()).isEqualTo("COOPERATED");
        assertThat(detail.poolType()).isEqualTo("PUBLIC");
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"COMPLETE","CANCEL","WORK_DAY_CUTOFF"})
    void onSiteVisitCrossingTheDeadlineKeepsItsFormUntilItEnds(String ending){
        var deadline=lifecycle.current(tenant,store).deadline();
        var arrival=deadline.minusSeconds(420);
        var owner=scope("crm:store:visit-write","1");
        String capture=UUID.randomUUID().toString();
        var v=transaction(()->visits.checkIn(owner,store,new CheckIn(UUID.randomUUID().toString(),ownership,
                new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),
                new Policy("fixture",500),arrival));
        var formRevision=pool.detail(owner,store).revision();
        assertThat(refresh(deadline,facts(deadline,false)).holdReason()).isEqualTo("VISIT_IN_PROGRESS");
        var heartbeat=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,
                v.id(),capture,"E1","fixture",1,deadline.plusSeconds(1),arrival,null,null,null,null,0,null,null,null,null,false);
        transaction(()->{source().acceptEvidence(heartbeat,deadline.plusSeconds(1));return null;});
        assertThat(refresh(deadline.plusSeconds(2),facts(deadline,false)).holdReason()).isEqualTo("VISIT_IN_PROGRESS");
        assertThat(pool.detail(owner,store).revision()).isEqualTo(formRevision);
        assertThat(pool.detail(owner,store).currentOwnershipId()).isEqualTo(ownership);

        var end=deadline.plusSeconds(540);
        boolean complete="COMPLETE".equals(ending),cancel="CANCEL".equals(ending);
        var result=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,
                v.id(),capture,"E1","fixture",2,end,arrival,complete?end:null,complete?end:null,
                complete?"CONTACTED":null,complete?"现场沟通":null,1,null,null,null,null,false,
                null,cancel?end:null,cancel?"取消":null,null,"WORK_DAY_CUTOFF".equals(ending)?ending:null);
        transaction(()->{source().acceptEvidence(result,end);return null;});
        if(complete){
            assertThat(visits.visits(owner,store).getFirst().status()).isEqualTo("EFFECTIVE");
            assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(arrival.plus(Duration.ofDays(7)));
        }else{
            assertThat(lifecycle.current(tenant,store)).isNull();
            var publicStore=pool.detail(scope("crm:pool:public-read","1"),store);
            assertThat(publicStore.poolType()).isEqualTo("PUBLIC");
            assertThat(publicStore.cooldownUntil()).isEqualTo(end.plus(Duration.ofHours(48)));
        }
    }
    @Test void completedShortVisitAndOnTimeRevisitEachRenewFollowupProtection(){
        var owner=scope("crm:store:visit-write","1");
        var policy=new Policy("fixture",500,0,1,true,600,30,false,false,false,null);
        var firstArrival=t.plusSeconds(12);
        var previousDeadline=firstArrival.plus(Duration.ofDays(7));
        var revisitArrival=previousDeadline.minusSeconds(415);
        for(var arrival:List.of(firstArrival,revisitArrival)){
            boolean revisit=arrival.equals(revisitArrival);
            String capture=UUID.randomUUID().toString();
            var checkIn=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),
                    new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture);
            var visit=transaction(()->visits.checkIn(owner,store,checkIn,policy,arrival));
            if(revisit){
                assertThat(refresh(previousDeadline,facts(previousDeadline,false)).holdReason()).isEqualTo("VISIT_IN_PROGRESS");
                assertThat(pool.detail(owner,store).currentOwnershipId()).isEqualTo(ownership);
            }
            var end=arrival.plusSeconds(revisit?986:60);
            var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,
                    visit.id(),capture,"E1","fixture",1,end,arrival,end,end,"CONTACTED","现场沟通",1,
                    revisit?985688L:59000L,"TECHNICALLY_VERIFIED",null,null,false);
            transaction(()->{source().acceptEvidence(evidence,end);return null;});
            assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(arrival.plus(Duration.ofDays(7)));
            assertThat(db.queryForObject("SELECT verification_state FROM crm_visit WHERE tenant_id=? AND id=?",
                    String.class,tenant,visit.id())).isEqualTo(revisit?"PASSED":"FAILED");
        }
    }
    @Test void checkedOutCaptureWithoutSubmissionDoesNotHoldTheStoreAfterFreshEvidence(){
        var deadline=lifecycle.current(tenant,store).deadline();
        String capture=UUID.randomUUID().toString();
        var owner=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(owner,store,new CheckIn(UUID.randomUUID().toString(),ownership,
                new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),
                new Policy("fixture",500),deadline.minusSeconds(1800)));
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,
                v.id(),capture,"E1","fixture",1,deadline,v.visitedAt(),deadline.minusSeconds(600),null,null,null,
                0,null,null,null,null,false);
        transaction(()->{source().acceptEvidence(evidence,deadline);return null;});
        assertThat(refresh(deadline.plusSeconds(1),facts(deadline,false)).outcome()).isEqualTo("RELEASED");
    }
    @Test void wrongCaptureIdentityCannotChangeStoredVisit(){
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        var wrong=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),UUID.randomUUID().toString(),"E1","fixture",1,t.plusSeconds(1800),v.visitedAt(),t.plusSeconds(1200),t.plusSeconds(1200),"CONTACTED","伪造",1,null,null,null,null,false);
        assertThatThrownBy(()->transaction(()->{source().acceptEvidence(wrong,t.plusSeconds(1800));return null;})).hasMessageContaining("身份不一致");
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo("IN_PROGRESS");
    }
    @Test void permissionEndReleasesActiveVisitAndDoesNotManufactureCompletedProtection() {
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var deadline=lifecycle.current(tenant,store).deadline();
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,
            new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),
            new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,
            "E1","fixture",1,t.plusSeconds(1800),v.visitedAt(),t.plusSeconds(1200),null,null,null,0,null,null,null,null,false,
            null,null,null,null,"PERMISSION_LOST");
        transaction(()->{source().acceptEvidence(evidence,t.plusSeconds(1800));return null;});
        assertThat(visits.visits(s,store).getFirst().status()).isNotEqualTo("IN_PROGRESS");
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(deadline);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs={1200,86401})
    void submittedResultWithoutCheckoutStillHoldsRecoveryUntilEvidenceArrives(long submitSecond){
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        var source=source();
        var pending=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",1,t.plusSeconds(86401),v.visitedAt(),null,t.plusSeconds(submitSecond),"CONTACTED","已填写，等待离店",1,null,null,null,null,false);
        transaction(()->{source.acceptEvidence(pending,t.plusSeconds(86401));return null;});
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo("SUBMITTED");
        assertThat(refresh(t.plusSeconds(86402),facts(t,false)).holdReason()).isEqualTo("PENDING_REVIEW");
        var complete=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",2,t.plusSeconds(86403),v.visitedAt(),t.plusSeconds(Math.max(1500,submitSecond+1)),t.plusSeconds(submitSecond),"CONTACTED","证据完整",1,null,null,null,null,false);
        transaction(()->{source.acceptEvidence(complete,t.plusSeconds(86403));return null;});
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo("EFFECTIVE");
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(v.visitedAt().plusSeconds(7*86400));
    }

    private StoreWorkService visitService(StorePoiClient poi) {
        var actor=scope("crm:store:visit-write","1");
        var refs=mock(StoreReferenceClient.class);
        when(refs.access(actor.access().action())).thenReturn(actor.access());
        when(refs.divisions()).thenReturn(actor.catalog());
        var pools=new StorePoolService(refs,null,pool,poi,null, null);
        var policy=mock(StoreVisitPolicyStore.class);
        when(policy.active(any(),eq(store),any())).thenReturn(new Policy("fixture",100));
        // Use the same transactional repository boundary as the production Spring bean.
        var proxy=new org.springframework.aop.framework.ProxyFactory(visits);
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                tx.getTransactionManager(),new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return new StoreWorkService(pools,(StoreVisitStore)proxy.getProxy(),lifecycle,null,Clock.fixed(t.plusSeconds(600),ZoneOffset.UTC),policy,mock(com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck.class),mock(com.rigour.merchant.application.port.out.SalesStoreHistory.class));
    }
    private StorePoiClient conversionFixture(){
        var poi=mock(StorePoiClient.class);
        when(poi.convertGps(tenant,120.1,30.1)).thenAnswer(call->{
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new NearbyModels.Coordinates(120.1048,30.098,"GCJ02");
        });
        return poi;
    }
    @Test void wgsStoreUsesOneGcjTargetAcrossArrivalCaptureAndReplay(){
        db.update("UPDATE crm_store_master SET coordinate_system='WGS84' WHERE tenant_id=? AND id=?",tenant,store);
        var poi=conversionFixture();
        var service=visitService(poi);
        var wrong=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE);
        assertThatThrownBy(()->service.checkIn(store,wrong)).isInstanceOfSatisfying(com.rigour.shared.core.exception.BusinessException.class,
                e->assertThat(e.getErrorCode()).isEqualTo(com.rigour.shared.core.api.ErrorCode.CRM_STORE_VISIT_OUTSIDE_RADIUS));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=?",Long.class,tenant)).isZero();

        var arrival=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1048"),new BigDecimal("30.0985"),"GCJ02",BigDecimal.ONE);
        var visit=service.checkIn(store,arrival);
        var master=pool.detail(scope("crm:store:visit-write","1"),store);
        assertThat(master.coordinateSystem()).isEqualTo("WGS84");
        assertThat(master.longitude()).isEqualByComparingTo("120.1");
        db.update("UPDATE crm_store_master SET longitude=119 WHERE tenant_id=? AND id=?",tenant,store);
        clearInvocations(poi);
        assertThat(service.checkIn(store,arrival).id()).isEqualTo(visit.id());
        var capture=service.capture(store,visit.id());
        assertThat(capture.coordinateSystem()).isEqualTo("GCJ02");
        assertThat(capture.longitude()).isEqualByComparingTo(arrival.longitude());
        assertThat(capture.latitude()).isEqualByComparingTo("30.098");
        assertThat(capture.distanceMeters()).isBetween(new BigDecimal("55"),new BigDecimal("56"));
        verifyNoInteractions(poi);

        // Simulate a pre-upgrade snapshot that only stored the original store point.
        db.update("UPDATE crm_visit SET store_snapshot=JSON_REMOVE(store_snapshot,'$.gcjLongitude','$.gcjLatitude') WHERE tenant_id=? AND id=?",tenant,visit.id());
        assertThat(service.capture(store,visit.id())).isEqualTo(capture);
        verify(poi).convertGps(tenant,120.1,30.1);
    }
    @Test void sameWgsHandsetAndStoreAreConvertedOnceForCapture(){
        db.update("UPDATE crm_store_master SET coordinate_system='WGS84' WHERE tenant_id=? AND id=?",tenant,store);
        var poi=conversionFixture();
        var service=visitService(poi);
        var arrival=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"WGS84",BigDecimal.ONE);
        var visit=service.checkIn(store,arrival);
        var capture=service.capture(store,visit.id());
        assertThat(capture.longitude()).isEqualByComparingTo("120.1048");
        assertThat(capture.latitude()).isEqualByComparingTo("30.098");
        assertThat(capture.coordinateSystem()).isEqualTo("GCJ02");
        assertThat(capture.distanceMeters()).isEqualByComparingTo("0");
        verify(poi,times(1)).convertGps(tenant,120.1,30.1);
    }
    @Test void changingAWgsStoreDuringConversionCannotUseTheOldTarget(){
        db.update("UPDATE crm_store_master SET coordinate_system='WGS84' WHERE tenant_id=? AND id=?",tenant,store);
        var poi=mock(StorePoiClient.class);
        when(poi.convertGps(tenant,120.1,30.1)).thenAnswer(call->{
            db.update("UPDATE crm_store_master SET longitude=119 WHERE tenant_id=? AND id=?",tenant,store);
            return new NearbyModels.Coordinates(120.1048,30.098,"GCJ02");
        });
        var service=visitService(poi);
        var arrival=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1048"),new BigDecimal("30.098"),"GCJ02",BigDecimal.ONE);
        assertThatThrownBy(()->service.checkIn(store,arrival)).isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class)
                .hasMessageContaining("门店定位已变更");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=?",Long.class,tenant)).isZero();
        // Correction or a failed conversion must not fall back to comparing raw GPS with GCJ.
        assertThatThrownBy(()->service.checkIn(store,arrival)).isInstanceOf(com.rigour.shared.core.exception.RequestValidationException.class)
                .hasMessageContaining("坐标转换未完成");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=?",Long.class,tenant)).isZero();
    }
    @Test void incompleteHistoricalCoordinateDoesNotBecomeZeroOrTodaysStoreLocation(){
        var service=visitService(mock(StorePoiClient.class));
        var arrival=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE);
        var visit=service.checkIn(store,arrival);
        db.update("UPDATE crm_visit SET store_snapshot=JSON_OBJECT('name','早期快照','coordinateSystem','WGS84','latitude',30.1) WHERE tenant_id=? AND id=?",tenant,visit.id());
        assertThatThrownBy(()->service.capture(store,visit.id())).isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class)
                .hasMessageContaining("门店定位快照");
    }
    @Test void legacyWgsHandsetKeepsItsRawEvidenceAgainstAGcjStore(){
        db.update("UPDATE crm_store_master SET longitude=120.1048,latitude=30.098 WHERE tenant_id=? AND id=?",tenant,store);
        var arrival=new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"WGS84",BigDecimal.ONE);
        var service=visitService(conversionFixture());
        var visit=service.checkIn(store,arrival);
        var raw=db.queryForMap("SELECT checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters FROM crm_visit WHERE tenant_id=? AND id=?",tenant,visit.id());
        assertThat(raw.get("checkin_coordinate_system")).isEqualTo("WGS84");
        assertThat((BigDecimal)raw.get("checkin_longitude")).isEqualByComparingTo(arrival.longitude());
        assertThat((BigDecimal)raw.get("checkin_latitude")).isEqualByComparingTo(arrival.latitude());
        assertThat((BigDecimal)raw.get("distance_meters")).isEqualByComparingTo("0");
        assertThat(service.capture(store,visit.id()).coordinateSystem()).isEqualTo("GCJ02");
    }
    @Test void outsideRadiusDiagnosticsCorrelateTheMobileAttemptAndUseOnlyAuthorizedDecisionFields() {
        var actor = scope("crm:store:visit-write", "1");
        var policy = new Policy("fixture", 100);
        var arrival = new BigDecimal("30.1015");
        String request = "crm-m1b2c3d4-1234abc";
        var logger = (Logger) LoggerFactory.getLogger(JdbcStoreVisitStore.class);
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            for (String operation : List.of(request, "legacy_unrestricted_text")) {
                var checkIn = new CheckIn(operation, ownership, new BigDecimal("120.1"), arrival, "GCJ02", BigDecimal.ONE);
                assertThatThrownBy(() -> transaction(() -> visits.checkIn(actor, store, checkIn, policy, t.plusSeconds(600))))
                        .isInstanceOfSatisfying(com.rigour.shared.core.exception.BusinessException.class,
                                e -> assertThat(e.getErrorCode()).isEqualTo(com.rigour.shared.core.api.ErrorCode.CRM_STORE_VISIT_OUTSIDE_RADIUS));
            }
            var wrongOwner = scope("crm:store:visit-write", "2");
            var otherTenant = scope(UUID.randomUUID().toString(), "crm:store:visit-write", "1");
            var unauthorized = new CheckIn(request, ownership, new BigDecimal("120.1"), arrival, "GCJ02", BigDecimal.ONE);
            for (var unavailable : List.of(wrongOwner, otherTenant)) {
                assertThatThrownBy(() -> transaction(() -> visits.checkIn(unavailable, store, unauthorized, policy, t.plusSeconds(600))))
                        .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
            }
            assertThat(captured.list).hasSize(2);
            for (int i = 0; i < 2; i++) {
                var event = captured.list.get(i);
                assertThat(event.getMessage()).isEqualTo("CRM_STORE_VISIT_OUTSIDE_RADIUS tenantId={} storeId={} operationId={} distanceMeters={} allowedRadiusMeters={}");
                var args = event.getArgumentArray();
                assertThat(args).hasSize(5);
                assertThat(args[0]).isEqualTo(tenant);
                assertThat(args[1]).isEqualTo(store);
                assertThat(args[2]).isEqualTo(i == 0 ? request : null);
                assertThat((double) args[3]).isCloseTo(166.79, within(0.01));
                assertThat(args[4]).isEqualTo(100);
            }
            assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=?", Long.class, tenant)).isZero();
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }
    @Test void outsideRadiusRejectsWithoutCreatingVisitAndAllowsFreshLocationRetry(){
        var actor=scope("crm:store:visit-write","1");
        var policy=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500);
        String request=UUID.randomUUID().toString();
        assertThatThrownBy(()->transaction(()->visits.checkIn(actor,store,new CheckIn(request,ownership,new BigDecimal("121.1"),new BigDecimal("31.1"),"GCJ02",BigDecimal.ONE),policy,t.plusSeconds(600))))
            .isInstanceOfSatisfying(com.rigour.shared.core.exception.BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(com.rigour.shared.core.api.ErrorCode.CRM_STORE_VISIT_OUTSIDE_RADIUS));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND request_id=?",Long.class,tenant,request)).isZero();
        assertThat(transaction(()->visits.checkIn(actor,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE),policy,t.plusSeconds(601))).id()).isNotBlank();
    }

    @Test void departedHolderReleasesEvenCooperatedStoreThenAnotherSellerFindsAndClaimsIt() {
        db.update("UPDATE crm_store_master SET name='肆方汇棋牌台球俱乐部' WHERE tenant_id=? AND id=?",tenant,store);
        db.update("UPDATE crm_store_summary SET cooperation_status='COOPERATED' WHERE tenant_id=? AND store_id=?",tenant,store);
        var old=lifecycle.current(tenant,store);
        var hr=mock(CrmEmployeeClient.class);
        var service=new com.rigour.merchant.application.service.EmployeeDepartureService(lifecycle,hr,Clock.systemUTC());
        service.reconcile();
        assertThat(lifecycle.current(tenant,store)).isNotNull();
        when(hr.departed(eq(tenant),anyList())).thenReturn(List.of(1L));
        transaction(()->{service.reconcile();return null;});
        assertThat(lifecycle.current(tenant,store)).isNull();
        var other=scope("crm:pool:public-read","2");
        assertThat(pool.companySearch(other,"四方台球俱乐部","330100",1,true))
            .singleElement().satisfies(match->{assertThat(match.storeId()).isEqualTo(store);assertThat(match.releasedAt()).isNotNull();});
        assertThat(pool.companySearch(other,"不相干的名字","330100",1)).isEmpty();
        assertThat(pool.companySearch(other,"","330100",1,true)).extracting(match -> match.storeId()).contains(store);
        var query=new Query("PUBLIC","四方台球俱乐部",null,null,null,null,null,null,null,null,null,20);
        assertThat(pool.count(other,query,java.util.Set.of())).isEqualTo(1);
        db.update("UPDATE crm_store_master SET name='四方朋友·AI智慧KTV' WHERE tenant_id=? AND id=?",tenant,store);
        assertThat(pool.companySearch(other,"四方台球俱乐部","330100",1)).isEmpty();
        assertThat(pool.count(other,query,java.util.Set.of())).isZero();
        db.update("UPDATE crm_store_master SET name='肆方汇棋牌台球俱乐部' WHERE tenant_id=? AND id=?",tenant,store);
        var row=pool.detail(other,store);
        transaction(()->{pool.claim(scope("crm:pool:claim","2"),store,new Claim(UUID.randomUUID().toString(),row.revision()));return null;});
        assertThat(transaction(()->lifecycle.releaseDeparted(old,Instant.now()))).isFalse();
        assertThat(lifecycle.current(tenant,store).employeeId()).isEqualTo("2");
        assertThat(pool.ownerships(scope("crm:store:history-read","2"),store)).hasSize(2);
    }

    @Test void offlineWithoutFixKeepsTimesAndPassesAutomaticallyWithoutAppeal() {
        var owner=scope("crm:store:visit-write","1");
        var policy=new Policy("fixture",500,0,1,true,600,30,false,false,false,null);
        var capture=UUID.randomUUID().toString();
        var command=new CheckIn(UUID.randomUUID().toString(),ownership,null,null,"GCJ02",null,capture,t.plusSeconds(100));
        var v=transaction(()->visits.checkIn(owner,store,command,policy,t.plusSeconds(1500)));
        assertThat(v.visitedAt()).isEqualTo(t.plusSeconds(100));
        assertThat(transaction(()->visits.checkIn(owner,store,command,policy,t.plusSeconds(1501))).id()).isEqualTo(v.id());
        for(int revision=1;revision<=2;revision++) {
            var end=t.plusSeconds(1200);
            var e=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,
                "E1","fixture",revision,t.plusSeconds(1800),v.visitedAt(),end,end,"CONTACTED","沟通",1,900000L,"TECHNICALLY_VERIFIED",null,null,false);
            transaction(()->{source().acceptEvidence(e,t.plusSeconds(1800));return null;});
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_visit_appeal WHERE tenant_id=? AND visit_id=?",Integer.class,tenant,v.id())).isZero();
        assertThat(db.queryForObject("SELECT status_code FROM crm_visit WHERE tenant_id=? AND id=? AND checkin_longitude IS NULL AND offline_capture=1",String.class,tenant,v.id())).isEqualTo("EFFECTIVE");
        assertThat(db.queryForObject("SELECT valid_visit_count FROM crm_store_summary WHERE tenant_id=? AND store_id=?",Integer.class,tenant,store)).isEqualTo(1);
    }

    @Test void transferNeedsNamedRecipientAndBecomesInvalidAfterHrRelease() {
        db.update("UPDATE crm_store_ownership SET deadline_at=DATE_ADD(UTC_TIMESTAMP(),INTERVAL 1 DAY) WHERE id=?",ownership);
        var from=scope("crm:pool:release","1");
        var to=scope("crm:pool:claim","2");
        var row=pool.detail(from,store);
        transaction(()->{pool.offer(from,store,new Transfer(UUID.randomUUID().toString(),row.revision(),"E2"));return null;});
        assertThat(pool.offers(scope("crm:pool:claim","3"))).isEmpty();
        var offer=pool.offers(to).getFirst();
        var command=new Claim(UUID.randomUUID().toString(),offer.revision());
        assertThat(lifecycle.current(tenant,store).employeeId()).isEqualTo("1");
        transaction(()->{pool.accept(to,store,command);pool.accept(to,store,command);return null;});
        assertThat(lifecycle.current(tenant,store).employeeId()).isEqualTo("2");
        var next=scope("crm:pool:release","2");
        transaction(()->{pool.offer(next,store,new Transfer(UUID.randomUUID().toString(),pool.detail(next,store).revision(),"E3"));return null;});
        transaction(()->lifecycle.releaseDeparted(lifecycle.current(tenant,store),Instant.now()));
        assertThat(pool.offers(scope("crm:pool:claim","3"))).isEmpty();
    }
}
