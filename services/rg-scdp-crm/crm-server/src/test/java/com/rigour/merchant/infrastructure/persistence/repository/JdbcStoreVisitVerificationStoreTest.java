package com.rigour.merchant.infrastructure.persistence.repository;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.*;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.context.AuthorizationDeniedException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;
class JdbcStoreVisitVerificationStoreTest {
    JdbcStoreVisitFieldworkStoreTest f;JdbcStoreVisitVerificationStore verification;JdbcStoreVisitStore visits;
    @BeforeAll static void setup(){JdbcStorePoolStoreTest.setup();}
    @AfterAll static void stop(){JdbcStorePoolStoreTest.stopContainer();}
    @BeforeEach void init(){f=new JdbcStoreVisitFieldworkStoreTest();f.init();verification=new JdbcStoreVisitVerificationStore(f.f.jdbc);visits=new JdbcStoreVisitStore(f.f.jdbc,f.f.store,new JdbcStoreLifecycleStore(f.f.jdbc,f.f.store));f.f.jdbc.update("UPDATE crm_visit SET submitted_at=UTC_TIMESTAMP(6),checked_out_at=UTC_TIMESTAMP(6),status_code='INVALID',verification_state='FAILED',review_reason='DWELL_TOO_SHORT' WHERE tenant_id=? AND id=?",f.f.tenant,f.visit.id());}
    private Verification state(){return verification.read(f.f.hangzhou("crm:store:history-read","2"),f.store,f.visit.id());}
    private void offlineEvidence(long revision, Long silence) {
        var end=f.visit.visitedAt().plusSeconds(830);
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(f.f.tenant,f.store,
                f.visit.ownershipId(),f.visit.id(),f.capture,"E2",f.policy,revision,end,f.visit.visitedAt(),end,end,
                "CONTACTED","已沟通",3,828544L,"TECHNICALLY_VERIFIED",null,null,false,null,null,null,
                "SUCCEEDED","OFFLINE_CHECKOUT",192L,silence==null?null:828544L,silence);
        f.f.inTx(()->{f.facts.acceptEvidence(evidence,end);return null;});
    }

    @Test void interruptedStateIsSeparateFromEvidenceAndDoesNotSurviveManualResolution() {
        var db=f.f.jdbc;
        var owner=f.f.hangzhou("crm:store:visit-write","2");
        for (String interruption : java.util.List.of("WORK_DAY_CUTOFF","PERMISSION_LOST")) {
            db.update("""
                    UPDATE crm_visit SET status_code='SUBMITTED',submitted_at=NULL,verification_state='INSUFFICIENT',
                      review_source=?,review_reason=? WHERE tenant_id=? AND id=?
                    """,interruption,interruption,f.f.tenant,f.visit.id());
            var result=state();
            assertThat(result.pendingReview()).isTrue();
            assertThat(result.visitResult()).isEqualTo("INTERRUPTED");
            assertThat(result.state()).isEqualTo("INSUFFICIENT");
            assertThat(result.reason()).isEqualTo(interruption);
            assertThat(result.appeals()).isEmpty();
            assertThat(result.canAppeal()).isFalse();
            var command=new AppealCommand(result.revision(),UUID.randomUUID().toString(),"核对中断记录");
            assertThatThrownBy(()->f.f.inTx(()->verification.appeal(owner,f.store,f.visit.id(),command,Instant.now())))
                    .isInstanceOf(StateConflictException.class);
            // Even if the historical reason remains, the manual verdict is authoritative.
            db.update("""
                    UPDATE crm_visit SET status_code='INVALID',verification_state='FAILED',review_source='MANUAL'
                    WHERE tenant_id=? AND id=?
                    """,f.f.tenant,f.visit.id());
            assertThat(state().pendingReview()).isFalse();
            assertThat(state().visitResult()).isEqualTo("INTERRUPTED");
            assertThat(state().state()).isEqualTo("FAILED");
        }
    }

    @Test void ordinaryInsufficientEvidenceIsNotAnInterruptedVisit() {
        f.f.jdbc.update("""
                UPDATE crm_visit SET status_code='SUBMITTED',verification_state='INSUFFICIENT',
                   review_source='AUTOMATIC',review_reason='RECORDING_TOO_SHORT' WHERE tenant_id=? AND id=?
                """,f.f.tenant,f.visit.id());
        var result=state();
        assertThat(result.pendingReview()).isFalse();
        assertThat(result.canAppeal()).isTrue();
        assertThat(result.state()).isEqualTo("INSUFFICIENT");
    }
    @Test void recordingReasonNeverOverridesTheSubmittedResult() {
        var db=f.f.jdbc;
        db.update("""
                UPDATE crm_visit SET status_code='SUBMITTED',verification_state='FAILED',
                  checked_out_at=COALESCE(checked_out_at,submitted_at),review_source='AUTOMATIC',
                  review_reason='RECORDING_TOO_SHORT',reported_contact_outcome='CONTACTED'
                  WHERE tenant_id=? AND id=?
                """,f.f.tenant,f.visit.id());
        assertThat(state().visitResult()).isEqualTo("COMMUNICATED");
        assertThat(state().state()).isEqualTo("FAILED");
        assertThat(state().reason()).isEqualTo("RECORDING_TOO_SHORT");
        db.update("UPDATE crm_visit SET reported_contact_outcome=NULL WHERE tenant_id=? AND id=?",f.f.tenant,f.visit.id());
        assertThat(state().visitResult()).isEqualTo("VISITED");
        db.update("UPDATE crm_visit SET review_source='RISK',status_code='INVALID' WHERE tenant_id=? AND id=?",f.f.tenant,f.visit.id());
        assertThat(state().visitResult()).isEqualTo("VOID");
    }

    @Test void offlineCheckoutUsesOriginalPolicyAndRechecksVoiceWithoutAnAppeal() {
        f.f.jdbc.update("""
                UPDATE crm_visit SET submitted_at=NULL,checked_out_at=NULL,status_code='IN_PROGRESS',
                  policy_snapshot=JSON_SET(policy_snapshot,'$.recordingEnabled',CAST('true' AS JSON),
                    '$.minimumRecordingSeconds',600,'$.captureRules.maximumNoSpeechPercent',70)
                WHERE tenant_id=? AND id=?
                """,f.f.tenant,f.visit.id());
        offlineEvidence(1,null);
        assertThat(state().state()).isEqualTo("PROCESSING");
        assertThat(state().reason()).isEqualTo("VOICE_ANALYSIS_PENDING");
        assertThat(state().canAppeal()).isFalse();
        offlineEvidence(2,170128L);
        assertThat(state().state()).isEqualTo("PASSED");
        offlineEvidence(1,null);
        assertThat(state().state()).isEqualTo("PASSED");
        offlineEvidence(3,700000L);
        assertThat(state().state()).isEqualTo("FAILED");
        assertThat(state().reason()).isEqualTo("NO_SPEECH_LIMIT_EXCEEDED");
        assertThat(state().appeals()).isEmpty();
        assertThat(state().canAppeal()).isTrue();
    }

    @Test void legacyOfflineTicketIsRetiredOnlyOnNewEvidenceAndNeverOverridesAnEmployeeAppeal() {
        var db=f.f.jdbc;
        String id=f.visit.id();
        db.update("""
                UPDATE crm_visit SET status_code='SUBMITTED',verification_state='INSUFFICIENT',review_source='AUTOMATIC',
                  review_reason='OFFLINE_LOCATION_REVIEW',capture_revision=1 WHERE tenant_id=? AND id=?
                """,f.f.tenant,id);
        db.update("""
                INSERT INTO crm_visit_appeal(id,tenant_id,store_id,visit_id,salesperson_id,request_id,reason,
                    original_state,original_reason,submitted_at)
                SELECT id,tenant_id,store_id,id,salesperson_id,CONCAT('offline-',id),'旧系统单',
                    verification_state,review_reason,submitted_at FROM crm_visit WHERE tenant_id=? AND id=?
                """,f.f.tenant,id);
        offlineEvidence(1,null);
        assertThat(state().appeals()).hasSize(1);
        assertThatThrownBy(()->f.f.inTx(()->{offlineEvidence(2,170128L);throw new IllegalStateException("rollback");}))
                .hasMessage("rollback");
        assertThat(state().appeals()).hasSize(1);
        offlineEvidence(2,170128L);
        assertThat(state().state()).isEqualTo("PASSED");
        assertThat(state().appeals()).isEmpty();
        assertThat(db.queryForObject("SELECT status FROM crm_visit_appeal WHERE tenant_id=? AND visit_id=?",
                String.class,f.f.tenant,id)).isEqualTo("SUPERSEDED");
        db.update("UPDATE crm_visit SET verification_state='FAILED',status_code='SUBMITTED',review_reason='RECORDING_TOO_SHORT' WHERE id=?",id);
        var cmd=new AppealCommand(state().revision(),UUID.randomUUID().toString(),"请核对");
        f.f.inTx(()->verification.appeal(f.f.hangzhou("crm:store:visit-write","2"),f.store,id,cmd,Instant.now()));
        offlineEvidence(3,170128L);
        assertThat(state().state()).isEqualTo("APPEALED");
        assertThat(state().appeals()).singleElement().satisfies(a->assertThat(a.reason()).isEqualTo("请核对"));
    }

    @Test void newPolicyPersistsQualityVerdictAndRequiresListeningOnAppeal() {
        String id=f.visit.id();
        f.f.jdbc.update("""
                UPDATE crm_visit SET policy_snapshot=JSON_SET(policy_snapshot,'$.recordingEnabled',CAST('true' AS JSON),
                  '$.minimumRecordingSeconds',600,'$.captureRules',JSON_OBJECT('requireLocationOnOpen',false,
                  'automaticRecording',true,'allowPhotoImport',false,'allowRecordingImport',false,'maximumNoSpeechPercent',50))
                WHERE tenant_id=? AND id=?
                """,f.f.tenant,id);
        var end=f.visit.visitedAt().plusSeconds(640);
        for (int revision=1;revision<=3;revision++) {
            Long measured=revision==1?null:634000L;
            Long noSpeech=revision==1?null:revision==2?317000L:317001L;
            var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(f.f.tenant,f.store,f.visit.ownershipId(),
                    id,f.capture,"E2",f.policy,revision,end,f.visit.visitedAt(),end,end,"CONTACTED","已沟通",1,634000L,
                    "TECHNICALLY_VERIFIED",null,null,false,null,null,null,null,null,192L,measured,noSpeech);
            f.f.inTx(()->{f.facts.acceptEvidence(evidence,end);return null;});
            assertThat(state().state()).isEqualTo(revision==1 ? "PROCESSING" : revision==2 ? "PASSED" : "FAILED");
        }
        assertThat(state().reason()).contains("NO_SPEECH_LIMIT_EXCEEDED");
        var owner=f.f.hangzhou("crm:store:visit-write","2");
        var cmd=new AppealCommand(state().revision(),UUID.randomUUID().toString(),"请试听复核");
        var appealed=f.f.inTx(()->verification.appeal(owner,f.store,id,cmd,Instant.now()));
        assertThat(appealed.appeals().getFirst().recordingReviewRequired()).isTrue();
    }

    @Test void reviewerCanOpenVoiceOnlyFailureOnceWithoutOverwritingOriginalResult() {
        var reviewer = f.f.hangzhou("crm:store:visit-review","2");
        var capture = UUID.fromString(f.capture);
        assertThatThrownBy(() -> f.f.inTx(() -> { verification.startVoiceReview(reviewer,capture,Instant.now()); return null; }))
                .isInstanceOf(StateConflictException.class);
        f.f.jdbc.update("UPDATE crm_visit SET review_source='AUTOMATIC',review_reason='NO_SPEECH_LIMIT_EXCEEDED' WHERE tenant_id=? AND id=?",f.f.tenant,f.visit.id());
        for (int i=0;i<2;i++) f.f.inTx(() -> { verification.startVoiceReview(reviewer,capture,Instant.now()); return null; });
        assertThat(verification.queue(reviewer,"PENDING",1,20).items()).hasSize(1);
        var review = state().appeals().getFirst();
        assertThat(review.originalState()).isEqualTo("FAILED");
        assertThat(review.originalReason()).isEqualTo("NO_SPEECH_LIMIT_EXCEEDED");
        assertThat(review.recordingReviewRequired()).isTrue();
    }

    @Test void zeroVoiceLimitPassesBeforeAnalysisAndIgnoresLateResults() {
        String id=f.visit.id();
        f.f.jdbc.update("""
                UPDATE crm_visit SET policy_snapshot=JSON_SET(policy_snapshot,'$.recordingEnabled',CAST('true' AS JSON),
                  '$.minimumRecordingSeconds',600,'$.captureRules',JSON_OBJECT('requireLocationOnOpen',false,
                  'automaticRecording',true,'allowPhotoImport',false,'allowRecordingImport',false,'maximumNoSpeechPercent',0))
                WHERE tenant_id=? AND id=?
                """,f.f.tenant,id);
        var end=f.visit.visitedAt().plusSeconds(640);
        for (int revision=1;revision<=2;revision++) {
            Long measured=revision==1?null:634000L;
            var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(f.f.tenant,f.store,f.visit.ownershipId(),
                    id,f.capture,"E2",f.policy,revision,end,f.visit.visitedAt(),end,end,"CONTACTED","已沟通",1,634000L,
                    "TECHNICALLY_VERIFIED",null,null,false,null,null,null,"PROCESSING",null,192L,measured,measured);
            f.f.inTx(()->{f.facts.acceptEvidence(evidence,end);return null;});
            assertThat(state().state()).isEqualTo("PASSED");
            assertThat(f.f.jdbc.queryForObject("SELECT recording_voice_review_reason FROM crm_visit WHERE tenant_id=? AND id=?",
                    String.class,f.f.tenant,id)).isNull();
        }
    }

    @Test void measuredSilenceOnlyEntersReviewOnAppealAndKeepsEffectiveVisit() {
        var owner=f.f.hangzhou("crm:store:visit-write","2");
        var reviewer=f.f.hangzhou("crm:store:visit-review","2");
        String id=f.visit.id();
        f.f.jdbc.update("UPDATE crm_visit SET policy_snapshot=JSON_SET(policy_snapshot,'$.recordingEnabled',CAST('true' AS JSON),'$.minimumRecordingSeconds',600) WHERE tenant_id=? AND id=?",f.f.tenant,id);
        var end=f.visit.visitedAt().plusSeconds(697);
        var evidence=new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Evidence(f.f.tenant,f.store,f.visit.ownershipId(),id,f.capture,"E2",f.policy,1,
                end,f.visit.visitedAt(),end,end,"CONTACTED","已沟通",1,695296L,"TECHNICALLY_VERIFIED",null,null,false,null,null,null,null,null,695296L,695296L,695296L);
        f.f.inTx(()->{f.facts.acceptEvidence(evidence,end);return null;});
        assertThat(state().state()).isEqualTo("PASSED");
        assertThat(state().canAppeal()).isFalse();
        f.f.jdbc.update("UPDATE crm_visit SET recording_voice_review_reason='NO_SPEECH_LIMIT_EXCEEDED' WHERE tenant_id=? AND id=?",f.f.tenant,id);
        assertThat(state().canAppeal()).isTrue();
        assertThat(verification.queue(reviewer,"PENDING",1,20).items()).isEmpty();
        var command=new AppealCommand(state().revision(),UUID.randomUUID().toString(),"请核对这次的静音标记");
        var appeal=f.f.inTx(()->verification.appeal(owner,f.store,id,command,Instant.now()));
        assertThat(appeal.state()).isEqualTo("PASSED");
        assertThat(appeal.canAppeal()).isFalse();
        assertThat(appeal.appeals().getFirst().recordingReviewRequired()).isTrue();
        assertThat(verification.queue(reviewer,"PENDING",1,20).items()).hasSize(1);
        assertThatThrownBy(()->f.f.inTx(()->visits.review(reviewer,f.store,id,new ReviewVisit(appeal.revision(),"RISK_CLEARED","已听"),Instant.now()))).hasMessageContaining("先试听");
        String version="a".repeat(64);
        assertThatThrownBy(()->f.f.inTx(()->visits.review(reviewer,f.store,id,new ReviewVisit(appeal.revision(),"INVALID","已听",version),Instant.now()))).hasMessageContaining("不匹配");
        f.f.inTx(()->visits.review(reviewer,f.store,id,new ReviewVisit(appeal.revision(),"RISK_CLEARED","核对录音和现场材料后排除疑点",version),Instant.now()));
        assertThat(state().state()).isEqualTo("PASSED");
        assertThat(state().canAppeal()).isFalse();
        assertThat(state().appeals().getFirst().decision()).isEqualTo("RISK_CLEARED");
        assertThat(verification.queue(reviewer,"PENDING",1,20).items()).isEmpty();
        assertThat(f.f.jdbc.queryForObject("SELECT recording_silent_duration_ms FROM crm_visit WHERE tenant_id=? AND id=?",Long.class,f.f.tenant,id)).isEqualTo(695296L);
        assertThat(f.f.jdbc.queryForObject("SELECT reviewed_recording_version FROM crm_visit_appeal WHERE tenant_id=? AND visit_id=?",String.class,f.f.tenant,id)).isEqualTo(version);
        var source=new FieldworkSourceQuery(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(f.f.jdbc));
        var query=new com.rigour.merchant.api.v1.model.FieldworkSources.Query(java.time.LocalDate.now(),Instant.now(),java.util.List.of(),java.util.List.of(Long.valueOf(id)));
        var ledger=source.find(f.f.tenant,query).visits().get(Long.valueOf(id));
        assertThat(ledger.state()).isEqualTo("VALID");
        assertThat(ledger.recordingRiskReview()).isEqualTo("RISK_CLEARED");
    }
    @Test void requiresOwnAppealBeforeReviewAndRetainsAuditAfterDecision(){
        var owner=f.f.hangzhou("crm:store:visit-write","2");var reviewer=f.f.hangzhou("crm:store:visit-review","2");
        assertThatThrownBy(()->f.f.inTx(()->visits.review(reviewer,f.store,f.visit.id(),new ReviewVisit(state().revision(),"EFFECTIVE","现场记录确认"),Instant.now()))).isInstanceOf(StateConflictException.class);
        var command=new AppealCommand(state().revision(),UUID.randomUUID().toString(),"现场接待时长已符合要求，请核对录音");
        var applied=f.f.inTx(()->verification.appeal(owner,f.store,f.visit.id(),command,Instant.now()));
        assertThat(applied.state()).isEqualTo("APPEALED");assertThat(applied.canAppeal()).isFalse();
        assertThat(applied.pendingReview()).isFalse();
        assertThat(applied.appeals()).hasSize(1);assertThat(applied.appeals().getFirst().originalState()).isEqualTo("FAILED");
        assertThat(f.f.inTx(()->verification.appeal(owner,f.store,f.visit.id(),command,Instant.now())).appeals()).hasSize(1);
        assertThat(verification.queue(reviewer,"PENDING",1,20).total()).isEqualTo(1);
        f.f.inTx(()->visits.review(reviewer,f.store,f.visit.id(),new ReviewVisit(applied.revision(),"EFFECTIVE","核对原始录音确认"),Instant.now()));
        assertThat(state().state()).isEqualTo("PASSED");assertThat(state().appeals().getFirst().status()).isEqualTo("RESOLVED");
        assertThat(verification.queue(reviewer,"PENDING",1,20).total()).isZero();
        assertThat(verification.queue(reviewer,"RESOLVED",1,20).total()).isEqualTo(1);
    }
    @Test void rejectsAnotherSalespersonAndRollsBackAnUncommittedAppeal(){
        var command=new AppealCommand(state().revision(),UUID.randomUUID().toString(),"请核对录音");
        assertThatThrownBy(()->f.f.inTx(()->verification.appeal(f.f.hangzhou("crm:store:visit-write","3"),f.store,f.visit.id(),command,Instant.now()))).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->f.f.inTx(()->{verification.appeal(f.f.hangzhou("crm:store:visit-write","2"),f.store,f.visit.id(),command,Instant.now());throw new IllegalStateException("rollback");})).hasMessage("rollback");
        assertThat(state().appeals()).isEmpty();assertThat(state().canAppeal()).isTrue();
    }
}
