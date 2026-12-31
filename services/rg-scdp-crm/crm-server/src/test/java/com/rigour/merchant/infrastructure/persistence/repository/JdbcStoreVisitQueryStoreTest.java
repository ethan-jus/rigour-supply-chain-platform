package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.application.service.StoreScope;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;

class JdbcStoreVisitQueryStoreTest {
    static JdbcStoreVisitQueryStore workbench;
    JdbcStorePoolStoreTest fixture;
    final Instant from=Instant.parse("2026-10-31T16:00:00Z"),to=Instant.parse("2026-11-30T16:00:00Z");
    @BeforeAll static void setup(){JdbcStorePoolStoreTest.setup();workbench=new JdbcStoreVisitQueryStore(JdbcStorePoolStoreTest.jdbc);}
    @AfterAll static void stop(){JdbcStorePoolStoreTest.stopContainer();}
    @BeforeEach void init(){fixture=new JdbcStorePoolStoreTest();fixture.tenant();}
    StoreScope scope(){return fixture.hangzhou("crm:store:history-read","2");}
    String store(){String id=fixture.create("330105","测试门店"+UUID.randomUUID());fixture.claim(id,fixture.hangzhou("crm:pool:claim","2"));return id;}
    long visit(String store,String employee,String state,Instant time,boolean left) {
        long id=Math.abs(System.nanoTime());
        var cycle=fixture.jdbc.queryForObject("SELECT id FROM crm_store_ownership WHERE tenant_id=? AND store_id=? AND ended_at IS NULL",Long.class,fixture.tenant,store);
        var stamp=Timestamp.from(time);
        fixture.jdbc.update("""
            INSERT INTO crm_visit(id,tenant_id,created_at,updated_at,created_by,updated_by,store_id,ownership_id,salesperson_id,status_code,visited_at,accepted_at,checkin_accepted_at,checked_out_at,submitted_at,qualified_at,checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,request_id,capture_ref)
            VALUES(?,?,?,?,'test','test',?,?,?,?,?,?,?,?,?,?,120,30,'GCJ02',0,'{"name":"当时门店","address":"测试路8号","areaCode":"330105"}','test',?,?)
            """,id,fixture.tenant,stamp,stamp,store,cycle,employee,state,stamp,stamp,stamp,
            left?Timestamp.from(time.plusSeconds(600)):null,
            state.equals("IN_PROGRESS")?null:stamp,state.equals("EFFECTIVE")?stamp:null,UUID.randomUUID().toString(),UUID.randomUUID().toString());
        return id;
    }
    @Test void ownTenantPeriodSearchAndPaginationKeepCountsAligned() {
        String a=store(),b=store();
        visit(a,"2","EFFECTIVE",from.plusSeconds(10),true);
        visit(b,"2","SUBMITTED",from.plusSeconds(20),true);
        visit(b,"3","EFFECTIVE",from.plusSeconds(30),true);
        visit(b,"2","SUBMITTED",to,true);
        var page=workbench.list(scope(),from,to,"all","ALL",null,1,1);
        assertThat(workbench.summary(fixture.tenant, "2", from, to)).isEqualTo(page.summary());
        assertThat(page.total()).isEqualTo(2);assertThat(page.summary().totalVisitCount()).isEqualTo(2);
        assertThat(page.summary().effectiveVisitCount()).isEqualTo(1);assertThat(page.summary().firstVisitCount()).isEqualTo(2);
        var next=workbench.list(scope(),from,to,"all","ALL",null,2,1);
        assertThat(next.items().getFirst().id()).isNotEqualTo(page.items().getFirst().id());
        assertThat(next.items().getFirst().name()).isEqualTo("当时门店");
        assertThat(workbench.list(scope(),from,to,"all","ALL","missing",1,20).total()).isZero();
        fixture.tenant=UUID.randomUUID().toString();assertThat(workbench.list(scope(),from,to,"all","ALL",null,1,20).total()).isZero();
        assertThat(workbench.summary(fixture.tenant, "2", from, to).totalVisitCount()).isZero();
    }
    @Test void firstVisitUsesEmployeeStoreAndStableTieBreaker() {
        String a=store(),b=store();Instant time=from.plusSeconds(20);
        visit(a,"2","SUBMITTED",from.minusSeconds(1),true);visit(a,"2","EFFECTIVE",time,true);
        visit(b,"3","SUBMITTED",from.minusSeconds(1),true);visit(b,"2","SUBMITTED",time,true);visit(b,"2","SUBMITTED",time,true);
        var result=workbench.list(scope(),from,to,"first","ALL",null,1,20);
        assertThat(result.total()).isEqualTo(1);assertThat(result.summary().firstVisitCount()).isEqualTo(1);
        assertThat(result.items().getFirst().storeId()).isEqualTo(b);
    }
    @Test void departureDoesNotMeanEffectiveAndActiveIgnoresHistoricalFilter() {
        String a=store();long active=visit(a,"2","IN_PROGRESS",to.plusSeconds(60),false);
        visit(a,"2","IN_PROGRESS",from.plusSeconds(10),true);
        var pending=workbench.list(scope(),from,to,"all","PENDING_SUBMIT",null,1,20);
        assertThat(pending.total()).isEqualTo(1);assertThat(pending.items().getFirst().status()).isEqualTo("PENDING_SUBMIT");
        assertThat(pending.summary().effectiveVisitCount()).isZero();
        assertThat(pending.active().id()).isEqualTo(Long.toString(active));
        assertThat(workbench.list(scope(),from,to,"effective","ALL",null,1,20).total()).isZero();
    }
    @Test void cancelledRecordsRemainAuditableButDoNotCountOrStealTheFirstVisit() {
        String a=store();long cancelled=visit(a,"2","INVALID",from.plusSeconds(10),true);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='CANCELLED' WHERE tenant_id=? AND id=?",fixture.tenant,cancelled);
        visit(a,"2","SUBMITTED",from.plusSeconds(20),true);
        var result=workbench.list(scope(),from,to,"all","ALL",null,1,20);
        assertThat(result.total()).isEqualTo(2);assertThat(result.summary().totalVisitCount()).isEqualTo(1);assertThat(result.summary().firstVisitCount()).isEqualTo(1);
        assertThat(workbench.summary(fixture.tenant, "2", from, to)).isEqualTo(result.summary());
        assertThat(workbench.list(scope(),from,to,"all","CANCELLED",null,1,20).items().getFirst().status()).isEqualTo("CANCELLED");
        assertThat(workbench.list(scope(),from,to,"first","ALL",null,1,20).total()).isEqualTo(1);
    }
    @Test void interruptionsAreFilterableAndSeparateFromEvidenceFailuresAndFinalReviews() {
        String a=store();
        long lost=visit(a,"2","SUBMITTED",from.plusSeconds(10),true);
        long cutoff=visit(a,"2","SUBMITTED",from.plusSeconds(20),true);
        long evidence=visit(a,"2","SUBMITTED",from.plusSeconds(30),true);
        for(long id : new long[]{lost,cutoff}) {
            String reason=id==lost ? "PERMISSION_LOST" : "WORK_DAY_CUTOFF";
            fixture.jdbc.update("UPDATE crm_visit SET review_source=?,review_reason=?,verification_state='INSUFFICIENT',submitted_at=NULL WHERE tenant_id=? AND id=?",
                    reason,reason,fixture.tenant,id);
        }
        fixture.jdbc.update("UPDATE crm_visit SET review_source='AUTOMATIC',verification_state='INSUFFICIENT' WHERE tenant_id=? AND id=?",fixture.tenant,evidence);
        var pending=workbench.list(scope(),from,to,"all","PENDING_REVIEW",null,1,20);
        assertThat(pending.items()).extracting(r->r.id()).containsExactly(Long.toString(cutoff),Long.toString(lost));
        assertThat(pending.items()).extracting(r->r.status()).containsOnly("PENDING_REVIEW");
        assertThat(pending.summary().effectiveVisitCount()).isZero();
        assertThat(pending.summary().totalVisitCount()).isEqualTo(3);
        assertThat(pending.summary().firstVisitCount()).isOne();
        assertThat(workbench.list(scope(),from,to,"first","ALL",null,1,20).items())
                .extracting(r->r.id()).containsExactly(Long.toString(evidence));
        assertThat(workbench.list(scope(),from,to,"first","PENDING_REVIEW",null,1,20).total()).isZero();
        assertThat(pending.active()).isNull();
        assertThat(workbench.list(scope(),from,to,"all","INSUFFICIENT",null,1,20).items())
                .extracting(r->r.id()).containsExactly(Long.toString(evidence));
        fixture.jdbc.update("""
                UPDATE crm_visit SET status_code='EFFECTIVE',review_source='MANUAL',review_reason='MANUAL_APPROVAL',
                  submitted_at=checked_out_at,qualified_at=checked_out_at WHERE tenant_id=? AND id=?
                """,fixture.tenant,lost);
        assertThat(workbench.list(scope(),from,to,"all","PENDING_REVIEW",null,1,20).total()).isOne();
        assertThat(workbench.list(scope(),from,to,"effective","ALL",null,1,20).items())
                .extracting(r->r.id()).containsExactly(Long.toString(lost));
    }
    @Test void firstRequiresBothDepartureAndSubmissionAndAnEarlierInterruptionNeverClaimsIt() {
        String store = store();
        long lost = visit(store,"2","SUBMITTED",from.minusSeconds(600),true);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='PERMISSION_LOST', submitted_at=NULL WHERE id=?",lost);
        visit(store,"2","IN_PROGRESS",from.plusSeconds(1),false);
        visit(store,"2","IN_PROGRESS",from.plusSeconds(2),true);
        visit(store,"2","SUBMITTED",from.plusSeconds(3),false);
        long missing = visit(store,"2","SUBMITTED",from.plusSeconds(4),true);
        fixture.jdbc.update("UPDATE crm_visit SET submitted_at=NULL WHERE id=?", missing);
        long risk = visit(store,"2","INVALID",from.plusSeconds(5),true);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='RISK' WHERE id=?",risk);
        var summary=workbench.summary(fixture.tenant,"2",from,to);
        assertThat(summary.totalVisitCount()).isEqualTo(5);
        assertThat(summary.effectiveVisitCount()).isZero();
        assertThat(summary.firstVisitCount()).isZero();
        assertThat(workbench.list(scope(),from,to,"first","ALL",null,1,20).items()).isEmpty();
        long completed = visit(store,"2","INVALID",from.plusSeconds(6),true);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='AUTOMATIC' WHERE id=?",completed);
        visit(store,"2","EFFECTIVE",from.plusSeconds(7),true);
        var first=workbench.list(scope(),from,to,"first","ALL",null,1,20);
        assertThat(first.summary().totalVisitCount()).isEqualTo(7);
        assertThat(first.summary().effectiveVisitCount()).isOne();
        assertThat(first.summary().firstVisitCount()).isOne();
        assertThat(first.items()).extracting(r->r.id()).containsExactly(Long.toString(completed));
        assertThat(workbench.list(scope(),from.plusSeconds(7),to,"first","ALL",null,1,20).total()).isZero();
    }
    @Test void aSingleInterruptedVisitCountsOnlyAsAVisitAndRemainsInHistory() {
        String store = store();
        long lost = visit(store,"2","SUBMITTED",from.plusSeconds(1),true);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='PERMISSION_LOST',submitted_at=NULL WHERE id=?",lost);
        var all = workbench.list(scope(),from,to,"all","ALL",null,1,20);
        assertThat(all.items()).extracting(r->r.status()).containsExactly("PENDING_REVIEW");
        assertThat(workbench.list(scope(),from,to,"all","RESULT_INTERRUPTED",null,1,20).items())
                .extracting(r->r.visitResult()).containsExactly("INTERRUPTED");
        assertThat(all.summary().totalVisitCount()).isOne();
        assertThat(all.summary().effectiveVisitCount()).isZero();
        assertThat(all.summary().firstVisitCount()).isZero();
        assertThat(workbench.list(scope(),from,to,"first","ALL",null,1,20).total()).isZero();
    }
    @Test void pendingEvidenceAndOpenAppealsRemainVisibleForContactedVisits() {
        String store=store();
        long id=visit(store,"2","SUBMITTED",from.plusSeconds(10),true);
        fixture.jdbc.update("UPDATE crm_visit SET reported_contact_outcome='CONTACTED',review_source='AUTOMATIC',verification_state='PROCESSING',review_reason='VOICE_ANALYSIS_PENDING' WHERE id=?",id);
        assertThat(workbench.list(scope(),from,to,"all","PROCESSING",null,1,20).total()).isOne();
        assertThat(workbench.list(scope(),from,to,"first","RESULT_COMMUNICATED",null,1,20).items())
                .extracting(row->row.visitResult()).containsExactly("COMMUNICATED");
        fixture.jdbc.update("UPDATE crm_visit SET verification_state='FAILED',review_reason='RECORDING_TOO_SHORT' WHERE id=?",id);
        assertThat(workbench.list(scope(),from,to,"all","COMMUNICATED",null,1,20).total()).isOne();
        fixture.jdbc.update("""
            INSERT INTO crm_visit_appeal(id,tenant_id,store_id,visit_id,salesperson_id,request_id,reason,original_state,original_reason,status,submitted_at)
            VALUES(?,?,?,?,'2',?,'申请复核','FAILED','RECORDING_TOO_SHORT','PENDING',UTC_TIMESTAMP(6))
            """,id,fixture.tenant,store,id,UUID.randomUUID().toString());
        assertThat(workbench.list(scope(),from,to,"all","APPEALED",null,1,20).total()).isOne();
        assertThat(workbench.list(scope(),from,to,"all","COMMUNICATED",null,1,20).total()).isZero();
        assertThat(workbench.list(scope(),from,to,"all","RESULT_COMMUNICATED",null,1,20).items())
                .extracting(row->row.status()).containsExactly("APPEALED");
    }
    @Test void aTechnicalFailureDoesNotEraseAVisitOrMakeItEffective() {
        String store=store();
        long first=visit(store,"2","SUBMITTED",from.plusSeconds(10),true);
        long second=visit(store,"2","SUBMITTED",from.plusSeconds(20),true);
        long cancelled=visit(store,"2","INVALID",from.plusSeconds(30),true);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='AUTOMATIC',verification_state='INSUFFICIENT',review_reason='RECORDING_TOO_SHORT' WHERE id=?",first);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='AUTOMATIC',verification_state='ERROR',reported_contact_outcome='CONTACTED' WHERE id=?",second);
        fixture.jdbc.update("UPDATE crm_visit SET review_source='CANCELLED' WHERE id=?",cancelled);
        var all=workbench.list(scope(),from,to,"all","ALL",null,1,20);
        assertThat(all.items()).extracting(row->row.visitResult()).containsExactly("CANCELLED","COMMUNICATED","VISITED");
        assertThat(all.summary().totalVisitCount()).isEqualTo(2);
        assertThat(all.summary().effectiveVisitCount()).isZero();
        assertThat(all.summary().firstVisitCount()).isOne();
        assertThat(workbench.list(scope(),from,to,"all","RESULT_VISITED",null,1,20).items())
                .extracting(row->row.reviewReason()).containsExactly("RECORDING_TOO_SHORT");
        assertThat(workbench.list(scope(),from,to,"all","RESULT_COMMUNICATED",null,1,20).items())
                .extracting(row->row.status()).containsExactly("ERROR");
    }
    @Test void completedVisitsDisplayVisitedCommunicatedOrEffectiveWhileCountsStayObjective() {
        String store=store();
        long visited=visit(store,"2","INVALID",from.plusSeconds(10),true);
        long contacted=visit(store,"2","INVALID",from.plusSeconds(20),true);
        visit(store,"2","EFFECTIVE",from.plusSeconds(30),true);
        var ownership=fixture.jdbc.queryForObject("SELECT ownership_id FROM crm_visit WHERE id=?",Long.class,contacted);
        fixture.jdbc.update("INSERT INTO crm_visit_fieldwork(tenant_id,visit_id,store_id,ownership_id,accepted_json,sync_status,submitted_at) VALUES(?,?,?,?,?,'APPLIED',?)",fixture.tenant,contacted,store,ownership,"{\"draft\":{\"contactOutcome\":\"CONTACTED\"}}",Timestamp.from(from.plusSeconds(620)));
        assertThat(workbench.list(scope(),from,to,"all","VISITED",null,1,20).items().getFirst().id()).isEqualTo(Long.toString(visited));
        assertThat(workbench.list(scope(),from,to,"all","COMMUNICATED",null,1,20).items().getFirst().id()).isEqualTo(Long.toString(contacted));
        var all=workbench.list(scope(),from,to,"all","ALL",null,1,20);
        assertThat(all.items()).extracting(row->row.status()).containsExactly("EFFECTIVE","COMMUNICATED","VISITED");
        assertThat(all.items()).extracting(row->row.visitResult()).containsExactly("EFFECTIVE","COMMUNICATED","VISITED");
        assertThat(all.summary().totalVisitCount()).isEqualTo(3);
        assertThat(all.summary().effectiveVisitCount()).isEqualTo(1);
        var team=new FieldworkSourceQuery(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(fixture.jdbc));
        var states=team.find(fixture.tenant,new com.rigour.merchant.api.v1.model.FieldworkSources.Query(java.time.LocalDate.of(2026,11,1),to,java.util.List.of(),java.util.List.of(visited,contacted))).visits();
        assertThat(states.get(visited).state()).isEqualTo("VISITED");
        assertThat(states.get(contacted).state()).isEqualTo("COMMUNICATED");
    }
}
