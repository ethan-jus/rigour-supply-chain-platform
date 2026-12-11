package com.rigour.sales.infrastructure.persistence;

import com.rigour.sales.application.port.out.SalesAudioAiClient.TranscriptSegment;
import com.rigour.sales.application.port.out.SalesRecordingAnalysisRepository;
import com.rigour.sales.application.port.out.SalesSpeechTranscriber;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcSalesRecordingAnalysisRepository implements SalesRecordingAnalysisRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final com.rigour.sales.application.port.out.CrmVisitEvidenceOutbox evidence;

    private final JdbcSalesVoiceProfileRepository voices;

    public JdbcSalesRecordingAnalysisRepository(JdbcTemplate jdbc, ObjectMapper json, com.rigour.sales.application.port.out.CrmVisitEvidenceOutbox evidence, JdbcSalesVoiceProfileRepository voices) {
        this.voices = voices;
        this.jdbc = jdbc;
        this.json = json;
        this.evidence = evidence;
    }

    @Override
    @Transactional
    public void enqueue(UUID tenantId, UUID visitId, UUID clipId, Instant now) {
        // A late upload must see cancellation or commit before cancellation closes its job.
        String visitStatus = jdbc.queryForObject("SELECT status FROM sales_visit WHERE tenant_id=? AND id=? FOR SHARE",
                String.class, bin(tenantId), bin(visitId));
        jdbc.update("""
                INSERT INTO sales_visit_speaker_context (tenant_id,visit_id,profiles_json,updated_at)
                VALUES (?,?,'[]',?) ON DUPLICATE KEY UPDATE visit_id=visit_id
                """,bin(tenantId),bin(visitId),ts(now));
        jdbc.update("""
                INSERT INTO sales_recording_analysis (tenant_id,clip_id,visit_id,status,next_attempt_at,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE clip_id=clip_id
                """, bin(tenantId), bin(clipId), bin(visitId), "CANCELLED".equals(visitStatus) ? "CANCELLED" : "PENDING",
                ts(now), ts(now), ts(now));
    }

    @Override
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Optional<Job> claim(Instant now, UUID leaseId, Instant leaseUntil) {
        // Row lease persists across instances; no transaction stays open during the supplier call.
        var jobs = jdbc.query("""
                SELECT a.tenant_id,a.visit_id,a.clip_id,c.object_key,a.attempts,
                       (v.recording_voice_gate IS NOT NULL OR v.recording_no_speech_limit IS NULL OR v.recording_no_speech_limit <> 0) AS measure_activity
                FROM sales_recording_analysis a JOIN sales_recording_clip c ON c.tenant_id=a.tenant_id AND c.id=a.clip_id
                JOIN sales_visit v ON v.tenant_id=a.tenant_id AND v.id=a.visit_id
                WHERE a.status IN ('PENDING','PROCESSING') AND v.status='CHECKED_OUT'
                  AND a.next_attempt_at<=? AND (a.lease_until IS NULL OR a.lease_until<?)
                  AND NOT EXISTS (SELECT 1 FROM sales_recording_analysis earlier
                    JOIN sales_recording_clip ec ON ec.tenant_id=earlier.tenant_id AND ec.id=earlier.clip_id
                    WHERE earlier.tenant_id=a.tenant_id AND earlier.visit_id=a.visit_id
                    AND earlier.status IN ('PENDING','PROCESSING') AND ec.clip_index<c.clip_index)
                ORDER BY a.next_attempt_at,a.created_at,c.clip_index LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                """, (r,n) -> new Job(uuid(r.getBytes(1)),uuid(r.getBytes(2)),uuid(r.getBytes(3)),leaseId,
                r.getString(4),r.getInt(5),0,List.of(),r.getBoolean("measure_activity")),ts(now),ts(now));
        if (jobs.isEmpty()) return Optional.empty();
        var candidate = jobs.getFirst();
        // Serialize one visit across workers while keeping model inference outside a transaction.
        var states=jdbc.queryForList("SELECT version,profiles_json FROM sales_visit_speaker_context WHERE tenant_id=? AND visit_id=? FOR UPDATE SKIP LOCKED",
                bin(candidate.tenantId()),bin(candidate.visitId()));
        if(states.isEmpty())return Optional.empty();
        var state=states.getFirst();
        Integer active=jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_recording_analysis WHERE tenant_id=? AND visit_id=? AND clip_id<>?
                AND status='PROCESSING' AND lease_until>=?
                """,Integer.class,bin(candidate.tenantId()),bin(candidate.visitId()),bin(candidate.clipId()),ts(now));
        if(active!=null && active>0)return Optional.empty();
        var job=new Job(candidate.tenantId(),candidate.visitId(),candidate.clipId(),leaseId,candidate.objectKey(),candidate.attempts(),
                ((Number)state.get("version")).longValue(),List.of(json.readValue(state.get("profiles_json").toString(),SalesSpeechTranscriber.SpeakerProfile[].class)),candidate.measureVoiceActivity());
        int claimed=jdbc.update("""
                UPDATE sales_recording_analysis SET status='PROCESSING',lease_id=?,lease_until=?
                WHERE tenant_id=? AND clip_id=? AND status IN ('PENDING','PROCESSING') AND next_attempt_at<=?
                AND (lease_until IS NULL OR lease_until<?)
                """,bin(leaseId),ts(leaseUntil),bin(job.tenantId()),bin(job.clipId()),ts(now),ts(now));
        return claimed==1?Optional.of(job):Optional.empty();
    }

    @Override
    @Transactional
    public Optional<Job> claimHistoricalActivity(Instant now, UUID leaseId, Instant leaseUntil) {
        var candidate = activityCandidate(now, leaseId, "verification").or(() -> activityCandidate(now, leaseId, "recording"))
                .or(() -> activityCandidate(now, leaseId, "history"));
        if (candidate.isEmpty()) return Optional.empty();
        var job = candidate.get();
        jdbc.update("UPDATE sales_recording_clip SET voice_scan_lease=?,voice_scan_after=? WHERE tenant_id=? AND id=?",
                bin(leaseId),ts(leaseUntil),bin(job.tenantId()),bin(job.clipId()));
        return Optional.of(job);
    }

    private Optional<Job> activityCandidate(Instant now, UUID leaseId, String stage) {
        // Prioritize visits that need VAD now. Each scan can use the clip creation index without sorting the archive.
        String policyFilter = switch(stage) {
            case "verification" -> """
                AND v.status='CHECKED_OUT'
                AND v.recording_voice_gate IS NOT FALSE AND v.recording_no_speech_limit<100 AND p.recording_enabled AND s.evidence_status='TECHNICALLY_VERIFIED'
                AND s.verified_total_duration_ms>=p.minimum_recording_seconds*1000
                ORDER BY c.created_at,c.id
                """;
            case "recording" -> """
                AND v.status='CHECKED_IN' AND v.recording_voice_gate IS NOT FALSE AND v.recording_no_speech_limit<100 AND p.recording_enabled
                ORDER BY c.created_at DESC,c.id DESC
                """;
            default -> """
                AND v.status='CHECKED_OUT' AND (a.status IS NULL OR a.status IN ('SUCCEEDED','FAILED'))
                ORDER BY c.created_at DESC,c.id DESC
                """;
        };
        return jdbc.query("""
                SELECT c.tenant_id,s.visit_id,c.id,c.object_key,c.voice_scan_attempts
                FROM sales_recording_clip c JOIN sales_recording_session s
                  ON s.tenant_id=c.tenant_id AND s.id=c.recording_session_id
                JOIN sales_visit v ON v.tenant_id=s.tenant_id AND v.id=s.visit_id
                JOIN sales_visit_policy_version p ON p.tenant_id=v.tenant_id AND p.id=v.visit_policy_version_id
                LEFT JOIN sales_recording_analysis a ON a.tenant_id=c.tenant_id AND a.clip_id=c.id
                WHERE c.upload_status='RECEIVED' AND c.no_speech_ms IS NULL
                  AND (v.recording_voice_gate IS NOT NULL OR v.recording_no_speech_limit IS NULL OR v.recording_no_speech_limit <> 0)
                  AND (c.voice_scan_after IS NULL OR c.voice_scan_after<=?)
                """ + policyFilter + " LIMIT 1 FOR UPDATE OF c SKIP LOCKED",
                (r,n) -> new Job(uuid(r.getBytes(1)),uuid(r.getBytes(2)),uuid(r.getBytes(3)),
                        leaseId,r.getString(4),r.getInt(5),0,List.of(),true),ts(now)).stream().findFirst();
    }

    @Override
    @Transactional
    public void saveHistoricalActivity(Job job, SalesSpeechTranscriber.Activity result, Instant now) {
        long noSpeechMs = result.noSpeechRanges().stream().mapToLong(r -> r.endMs()-r.startMs()).sum();
        int saved = jdbc.update("""
                UPDATE sales_recording_clip SET voice_measured_ms=?,no_speech_ms=?,no_speech_ranges=?,
                    voice_scan_attempts=0,voice_scan_lease=NULL,voice_scan_after=NULL
                WHERE tenant_id=? AND id=? AND voice_scan_lease=? AND no_speech_ms IS NULL
                  AND NOT EXISTS (SELECT 1 FROM sales_visit v WHERE v.tenant_id=? AND v.id=? AND v.recording_voice_gate IS NULL AND v.recording_no_speech_limit=0)
                """, result.durationMs(),noSpeechMs,json.writeValueAsString(result.noSpeechRanges()),
                bin(job.tenantId()),bin(job.clipId()),bin(job.leaseId()),bin(job.tenantId()),bin(job.visitId()));
        if (saved == 1 && "CHECKED_OUT".equals(jdbc.queryForObject(
                "SELECT status FROM sales_visit WHERE tenant_id=? AND id=? FOR UPDATE",String.class,bin(job.tenantId()),bin(job.visitId()))))
            evidence.enqueue(job.tenantId(),job.visitId());
    }

    @Override
    public void deferHistoricalActivity(Job job, Instant now) {
        jdbc.update("UPDATE sales_recording_clip SET voice_scan_lease=NULL,voice_scan_attempts=LEAST(voice_scan_attempts+1,8),voice_scan_after=? WHERE tenant_id=? AND id=? AND voice_scan_lease=?",
                ts(now.plusSeconds(300L << job.attempts())),bin(job.tenantId()),bin(job.clipId()),bin(job.leaseId()));
    }

    private static final String OWN_LEASE = " WHERE tenant_id=? AND clip_id=? AND lease_id=?";

    @Override
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void transcribed(Job job, SalesSpeechTranscriber.Result result, Instant now) {
        Long version=jdbc.queryForObject("SELECT version FROM sales_visit_speaker_context WHERE tenant_id=? AND visit_id=? FOR UPDATE",
                Long.class,bin(job.tenantId()),bin(job.visitId()));
        if(version==null || version!=job.speakerVersion()) {
            jdbc.update("UPDATE sales_recording_analysis SET status='PENDING',lease_id=NULL,lease_until=NULL,next_attempt_at=?"+OWN_LEASE,
                    ts(now),bin(job.tenantId()),bin(job.clipId()),bin(job.leaseId()));
            return;
        }
        var ranges = job.measureVoiceActivity() ? result.noSpeechRanges() : null;
        Long noSpeechMs = ranges == null ? null : ranges.stream().mapToLong(r -> r.endMs() - r.startMs()).sum();
        int saved=jdbc.update("""
                UPDATE sales_recording_analysis SET status='SUCCEEDED',transcript=?,segments_json=?,provider_request_id=?,
                asr_model=?,summary_status='NOT_REQUESTED',attempts=0,error_code=NULL,lease_id=NULL,lease_until=NULL,updated_at=?
                """+OWN_LEASE,result.transcript(),json.writeValueAsString(result.segments()),result.requestId(),result.model(),ts(now),bin(job.tenantId()),bin(job.clipId()),bin(job.leaseId()));
        if(saved==1) {
            if (ranges != null) {
                jdbc.update("""
                        UPDATE sales_recording_clip SET voice_measured_ms=?,no_speech_ms=?,no_speech_ranges=?,
                          voice_scan_lease=NULL,voice_scan_after=NULL,voice_scan_attempts=0 WHERE tenant_id=? AND id=?
                        """,result.durationMs(),noSpeechMs,json.writeValueAsString(ranges),bin(job.tenantId()),bin(job.clipId()));
            }
            jdbc.update("UPDATE sales_visit_speaker_context SET voice_registry_version=NULL,version=version+1,profiles_json=?,model=?,updated_at=? WHERE tenant_id=? AND visit_id=?",
                    json.writeValueAsString(result.speakerProfiles()),result.speakerModel(),ts(now),bin(job.tenantId()),bin(job.visitId()));
            evidence.enqueue(job.tenantId(),job.visitId());
        }
    }

    @Override
    @Transactional
    public void deferred(Job job, String errorCode, boolean terminal, Instant now) {
        boolean busy="ASR_BUSY".equals(errorCode);
        boolean failed=terminal || (!busy && job.attempts()>=7);
        int changed=jdbc.update("""
                UPDATE sales_recording_analysis SET status=?,error_code=?,attempts=LEAST(attempts+?,30),
                lease_id=NULL,lease_until=NULL,next_attempt_at=?,updated_at=?
                """+OWN_LEASE,failed?"FAILED":"PENDING",errorCode,busy?0:1,
                ts(now.plusSeconds(busy?5:Math.min(1800,30L<<Math.min(job.attempts(),5)))),ts(now),bin(job.tenantId()),bin(job.clipId()),bin(job.leaseId()));
        if(changed==1 && failed)evidence.enqueue(job.tenantId(),job.visitId());
    }

    @Override
    public com.rigour.sales.api.v1.model.SalesRecordingAnalysisModels.Progress progress(UUID tenantId,UUID visitId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN status='SUCCEEDED' THEN 1 END),COUNT(CASE WHEN status='FAILED' THEN 1 END)
                FROM sales_recording_analysis WHERE tenant_id=? AND visit_id=? AND status<>'CANCELLED'
                """,(r,i)->new com.rigour.sales.api.v1.model.SalesRecordingAnalysisModels.Progress(r.getInt(1),r.getInt(2),r.getInt(3)),
                bin(tenantId),bin(visitId));
    }

    @Override
    public List<Analysis> list(UUID tenantId, UUID visitId) {
        return jdbc.query("""
                SELECT a.*,c.clip_index FROM sales_recording_analysis a
                JOIN sales_recording_clip c ON c.tenant_id=a.tenant_id AND c.id=a.clip_id
                WHERE a.tenant_id=? AND a.visit_id=? ORDER BY c.clip_index
                """, (r,n) -> new Analysis(uuid(r.getBytes("clip_id")),r.getInt("clip_index"),r.getString("status"),
                r.getString("transcript"),segments(r.getString("segments_json")),r.getString("summary_status"),r.getString("summary"),
                r.getString("summary_model"),r.getString("error_code"),r.getTimestamp("updated_at").toInstant()),bin(tenantId),bin(visitId));
    }

    @Override
    public int retry(UUID tenantId, UUID visitId, UUID clipId, Instant now) {
        return jdbc.update("""
                UPDATE sales_recording_analysis SET status='PENDING',attempts=0,error_code=NULL,next_attempt_at=?,updated_at=?
                WHERE tenant_id=? AND visit_id=? AND clip_id=? AND status='FAILED'
                  AND (lease_until IS NULL OR lease_until<?)
                """,ts(now),ts(now),bin(tenantId),bin(visitId),bin(clipId),ts(now));
    }

    @Override
    public List<com.rigour.sales.api.v1.model.SalesRecordingAnalysisModels.Speaker> speakers(UUID tenant,UUID visit) {
        voices.identifyVisit(tenant, visit);
        var rows=jdbc.queryForList("""
                SELECT JSON_LENGTH(c.profiles_json) total,
                    CASE WHEN c.voice_registry_version=(SELECT COALESCE(SUM(p.revision),0)
                        FROM sales_voice_profile p WHERE p.tenant_id=c.tenant_id) THEN c.speaker_names_json END speaker_names_json
                FROM sales_visit_speaker_context c WHERE c.tenant_id=? AND c.visit_id=?
                """,bin(tenant),bin(visit));
        if(rows.isEmpty())return List.of();
        var row=rows.getFirst();int count=((Number)row.get("total")).intValue();
        var names=row.get("speaker_names_json")==null?json.createObjectNode():json.readTree(row.get("speaker_names_json").toString());
        var result=new java.util.ArrayList<com.rigour.sales.api.v1.model.SalesRecordingAnalysisModels.Speaker>();

        for(int id=0;id<count;id++) {
            var name=names.get(Integer.toString(id));boolean matched=name!=null&&!name.isNull();
            var possible=names.get("possible:"+id);
            result.add(new com.rigour.sales.api.v1.model.SalesRecordingAnalysisModels.Speaker(id,
                    matched ? name.asText() : "说话人" + (id+1),
                    matched ? "SALESPERSON" : possible != null ? "POSSIBLE_SALESPERSON" : "UNKNOWN"));
        }
        return List.copyOf(result);
    }

    private List<TranscriptSegment> segments(String value) {
        if (value == null) return List.of();
        return List.of(json.readValue(value, TranscriptSegment[].class));
    }
    private static byte[] bin(UUID value) { return SalesUuidCodec.encode(value); }
    private static UUID uuid(byte[] value) { return SalesUuidCodec.decode(value); }
    private static Timestamp ts(Instant value) { return Timestamp.from(value); }
}
