package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class StoreLifecycleIntegrationTest {
    @Container static MySQLContainer mysql=new MySQLContainer("mysql:8.4");
    static JdbcTemplate db;static TransactionTemplate tx;
    JdbcStorePoolStore pool;JdbcStoreLifecycleStore lifecycle;JdbcStoreVisitStore visits;
    String tenant,store,ownership;Instant t;
    @BeforeAll static void database(){var ds=new DriverManagerDataSource(mysql.getJdbcUrl()+"?connectionTimeZone=UTC",mysql.getUsername(),mysql.getPassword());Flyway.configure().dataSource(ds).locations("classpath:db/migration","classpath:db/bootstrap").load().migrate();db=new JdbcTemplate(ds);tx=new TransactionTemplate(new DataSourceTransactionManager(ds));}
    <T>T transaction(Supplier<T> work){return tx.execute(s->work.get());}
    StoreScope scope(String action,String employee){return new StoreScope(new StoreAccessView(tenant,"actor-"+employee,action,1,employee,"E"+employee,"员工"+employee,"10",Set.of(action),List.of(new StoreAccessView.Grant("ALL",List.of(),false,true,List.of())),false,List.of()),new AdminDivisionCatalog("TEST","fixture","fixture",List.of(new AdminDivisionCatalog.Node("330000","浙江","PROVINCE",null,"EAST"),new AdminDivisionCatalog.Node("330100","杭州","PREFECTURE","330000",null),new AdminDivisionCatalog.Node("330102","上城","COUNTY","330100",null))),Map.of());}
    @BeforeEach void fixture(){
        pool=new JdbcStorePoolStore(db);lifecycle=new JdbcStoreLifecycleStore(db,pool);visits=new JdbcStoreVisitStore(db,pool,lifecycle);tenant=UUID.randomUUID().toString();var s=scope("crm:store:manage","1");
        transaction(()->{pool.publishPolicy(s,new com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Publish(0,UUID.randomUUID().toString(),24,7,60,48,60,24,"测试初始规则"));return null;});
        var lead=transaction(()->pool.submit(s,new LeadCommand(UUID.randomUUID().toString(),"测试门店","测试地址","330102",new BigDecimal("120.1"),new BigDecimal("30.1"),null)));
        store=transaction(()->pool.review(s,lead.id(),new Review(UUID.randomUUID().toString(),1,true,"测试核实"))).resultStoreId();
        transaction(()->{pool.claim(s,store,new Claim(UUID.randomUUID().toString(),1));return null;});ownership=lifecycle.current(tenant,store).id();t=Instant.now().minusSeconds(100*86400L).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        db.update("UPDATE crm_store_ownership SET started_at=?,deadline_at=? WHERE tenant_id=? AND id=?",Timestamp.from(t),Timestamp.from(t.plusSeconds(86400)),tenant,ownership);
        db.update("UPDATE crm_store_summary SET deadline_at=? WHERE tenant_id=? AND store_id=?",Timestamp.from(t.plusSeconds(86400)),tenant,store);
    }
    StoreOrderFacts facts(Instant now,boolean pending,StoreOrderFacts.Fact... orders){return new StoreOrderFacts(tenant,store,ownership,now,"STORE_ORDER_V1",List.of(orders),pending,orders.length==0?null:orders[0].effectiveAt(),orders.length==0?null:orders[0].effectiveAt());}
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
    @Test void automaticEvidenceUsesOriginalVisitTimeAndDoesNotOverrideManualRejection(){
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        var submitted=submit(v,t.plusSeconds(1200));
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
    @Test void priorOwnerResultUpdatesPublicHistoryWithoutRestoringOwnership(){
        refresh(t.plusSeconds(86400),facts(t,false));
        transaction(()->{source().acceptOrder(orderResult(1,"SUBMITTED",false),t.plusSeconds(86500));return null;});
        assertThat(lifecycle.current(tenant,store)).isNull();
        var detail=pool.detail(scope("crm:store:manage","1"),store);
        assertThat(detail.cooperationStatus()).isEqualTo("COOPERATED");
        assertThat(detail.poolType()).isEqualTo("PUBLIC");
    }
    @Test void unconfirmedCaptureHoldsOnlyItsOwnCycleAndLateMissingEvidenceAllowsExpiry(){
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        assertThat(refresh(t.plusSeconds(86400),facts(t,false)).holdReason()).isEqualTo("SOURCE_UNAVAILABLE");
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",1,t.plusSeconds(86401),v.visitedAt(),null,null,null,null,0,null,null,null,null,false);
        transaction(()->{source().acceptEvidence(evidence,t.plusSeconds(86401));return null;});
        assertThat(refresh(t.plusSeconds(86402),facts(t,false)).outcome()).isEqualTo("RELEASED");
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

    @Test void submittedResultWithoutCheckoutStillHoldsRecoveryUntilEvidenceArrives(){
        String capture=UUID.randomUUID().toString();var s=scope("crm:store:visit-write","1");
        var v=transaction(()->visits.checkIn(s,store,new CheckIn(UUID.randomUUID().toString(),ownership,new BigDecimal("120.1"),new BigDecimal("30.1"),"GCJ02",BigDecimal.ONE,capture),new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy("fixture",500),t.plusSeconds(600)));
        var source=source();
        var pending=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",1,t.plusSeconds(86401),v.visitedAt(),null,t.plusSeconds(1200),"CONTACTED","已填写，等待离店",1,null,null,null,null,false);
        transaction(()->{source.acceptEvidence(pending,t.plusSeconds(86401));return null;});
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo("SUBMITTED");
        assertThat(refresh(t.plusSeconds(86402),facts(t,false)).holdReason()).isEqualTo("PENDING_REVIEW");
        var complete=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(tenant,store,ownership,v.id(),capture,"E1","fixture",2,t.plusSeconds(86403),v.visitedAt(),t.plusSeconds(1500),t.plusSeconds(1200),"CONTACTED","证据完整",1,null,null,null,null,false);
        transaction(()->{source.acceptEvidence(complete,t.plusSeconds(86403));return null;});
        assertThat(visits.visits(s,store).getFirst().status()).isEqualTo("EFFECTIVE");
        assertThat(lifecycle.current(tenant,store).deadline()).isEqualTo(v.visitedAt().plusSeconds(7*86400));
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
}
