package com.rigour.sales.infrastructure.persistence;

import com.rigour.sales.application.port.out.SalesWorkRecordingRepository;
import com.rigour.sales.application.port.out.RecordingMediaVerifier.SignalMeasurement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import com.rigour.sales.api.v1.model.RecordingVoiceActivity;
import com.rigour.sales.application.port.out.RecordingMediaVerifier.SilentRange;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 拜访录音元数据 JDBC 仓储；只写 Sales Work 自有 Schema。 */
@Repository
public class JdbcSalesWorkRecordingRepository implements SalesWorkRecordingRepository {

    @Override
    public RecordingVoiceActivity voiceActivity(UUID tenantId, UUID visitId) {
        return jdbc.query("""
                SELECT c.id, c.voice_measured_ms, c.no_speech_ms, c.no_speech_ranges,
                       CASE WHEN v.recording_voice_gate IS FALSE THEN NULL
                            WHEN v.checked_out_at IS NOT NULL AND p.recording_enabled AND s.evidence_status='TECHNICALLY_VERIFIED'
                               AND s.verified_total_duration_ms >= p.minimum_recording_seconds*1000
                            THEN v.recording_no_speech_limit END AS voice_limit
                FROM sales_recording_session s JOIN sales_recording_clip c
                  ON c.tenant_id=s.tenant_id AND c.recording_session_id=s.id AND c.upload_status='RECEIVED'
                JOIN sales_visit v ON v.id=s.visit_id AND v.tenant_id=s.tenant_id
                JOIN sales_visit_policy_version p ON p.id=v.visit_policy_version_id AND p.tenant_id=v.tenant_id
                WHERE s.tenant_id=? AND s.visit_id=? AND (v.recording_voice_gate IS NOT NULL OR v.recording_no_speech_limit IS NULL OR v.recording_no_speech_limit <> 0)
                ORDER BY c.clip_index
                """, rs -> {
            long total = 0, noSpeech = 0;
            Integer limit = null;
            var windows = new ArrayList<RecordingVoiceActivity.Window>();
            while (rs.next()) {
                if (rs.getObject("no_speech_ms") == null) return null;
                limit = rs.getObject("voice_limit", Integer.class);
                total += rs.getLong("voice_measured_ms");
                noSpeech += rs.getLong("no_speech_ms");
                var clip = SalesUuidCodec.decode(rs.getBytes("id"));
                for (var range : json.readValue(rs.getString("no_speech_ranges"), SilentRange[].class))
                    windows.add(new RecordingVoiceActivity.Window(clip, range.startMs(), range.endMs()));
            }
            return total == 0 ? null : new RecordingVoiceActivity(total, noSpeech, limit, List.copyOf(windows));
        }, bin(tenantId), bin(visitId));
    }

    private static final long OVERLAP_REVIEW_TOLERANCE_MS = 1_000L;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public JdbcSalesWorkRecordingRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public Optional<RecordingSessionRow> findSession(UUID tenantId, UUID visitId) {
        List<RecordingSessionRow> rows = jdbc.query("""
                SELECT s.id, s.visit_id, s.status, s.evidence_status, s.clip_count, s.verified_total_duration_ms,
                       (v.recording_voice_gate IS NOT NULL OR v.recording_no_speech_limit IS NULL OR v.recording_no_speech_limit <> 0) AS voice_activity_enabled
                  FROM sales_recording_session s JOIN sales_visit v ON v.tenant_id=s.tenant_id AND v.id=s.visit_id
                 WHERE s.tenant_id=? AND s.visit_id=?
                 LIMIT 1
                """, (rs, row) -> new RecordingSessionRow(
                        SalesUuidCodec.decode(rs.getBytes("id")), SalesUuidCodec.decode(rs.getBytes("visit_id")),
                        rs.getString("status"), rs.getString("evidence_status"), rs.getInt("clip_count"),
                        rs.getLong("verified_total_duration_ms"),rs.getBoolean("voice_activity_enabled")),
                bin(tenantId), bin(visitId));
        return rows.stream().findFirst();
    }

    @Override
    public UUID ensureSession(UUID id, UUID tenantId, UUID visitId, Instant now) {
        jdbc.update("""
                INSERT INTO sales_recording_session
                    (id, tenant_id, visit_id, status, verified_total_duration_ms, clip_count,
                     maximum_observed_gap_ms, evidence_status, version, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', 0, 0, 0, 'PENDING', 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id=id
                """, bin(id), bin(tenantId), bin(visitId));
        return findSession(tenantId, visitId)
                .orElseThrow(() -> new IllegalStateException("录音会话创建后不可见"))
                .id();
    }

    @Override
    public void lockSession(UUID tenantId, UUID sessionId) {
        jdbc.queryForObject("""
                SELECT id FROM sales_recording_session
                 WHERE tenant_id=? AND id=?
                 FOR UPDATE
                """, (rs, row) -> SalesUuidCodec.decode(rs.getBytes("id")),
                bin(tenantId), bin(sessionId));
    }

    @Override
    public Optional<RecordingClipRow> findClipByClientId(
            UUID tenantId, UUID sessionId, String clientClipId) {
        List<RecordingClipRow> rows = jdbc.query("""
                SELECT id, recording_session_id, client_clip_id, clip_index, object_key, media_type,
                       object_size_bytes, sha256, perceptual_hash, client_duration_ms, verified_duration_ms, media_duration_ms, recording_signal,
                       upload_status, verify_status, recorded_from, recorded_to, created_at
                  FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id=? AND client_clip_id=?
                 LIMIT 1
                """, (rs, row) -> clip(rs), bin(tenantId), bin(sessionId), clientClipId);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<RecordingClipRow> findClipBySha256(UUID tenantId, UUID sessionId, String sha256) {
        List<RecordingClipRow> rows = jdbc.query("""
                SELECT id, recording_session_id, client_clip_id, clip_index, object_key, media_type,
                       object_size_bytes, sha256, perceptual_hash, client_duration_ms, verified_duration_ms, media_duration_ms, recording_signal,
                       upload_status, verify_status, recorded_from, recorded_to, created_at
                  FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id=? AND sha256=?
                 ORDER BY clip_index ASC
                 LIMIT 1
                """, (rs, row) -> clip(rs), bin(tenantId), bin(sessionId), sha256);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<RecordingClipRow> findClipByDecodedContentHash(
            UUID tenantId, UUID sessionId, String decodedContentHash) {
        List<RecordingClipRow> rows = jdbc.query("""
                SELECT id, recording_session_id, client_clip_id, clip_index, object_key, media_type,
                       object_size_bytes, sha256, perceptual_hash, client_duration_ms, verified_duration_ms, media_duration_ms, recording_signal,
                       upload_status, verify_status, recorded_from, recorded_to, created_at
                  FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id=? AND perceptual_hash=?
                 ORDER BY clip_index ASC
                 LIMIT 1
                """, (rs, row) -> clip(rs), bin(tenantId), bin(sessionId), decodedContentHash);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<RecordingClipRow> findClipByDecodedContentHashOutsideSession(
            UUID tenantId, UUID sessionId, String decodedContentHash) {
        List<RecordingClipRow> rows = jdbc.query("""
                SELECT id, recording_session_id, client_clip_id, clip_index, object_key, media_type,
                       object_size_bytes, sha256, perceptual_hash, client_duration_ms, verified_duration_ms, media_duration_ms, recording_signal,
                       upload_status, verify_status, recorded_from, recorded_to, created_at
                  FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id<>? AND perceptual_hash=?
                 ORDER BY created_at ASC
                 LIMIT 1
                """, (rs, row) -> clip(rs), bin(tenantId), bin(sessionId), decodedContentHash);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<RecordingClipRow> findClipByContentAndInterval(UUID tenantId, UUID sessionId,
            String decodedContentHash, Instant from, Instant to) {
        return jdbc.query("""
                SELECT * FROM sales_recording_clip WHERE tenant_id=? AND recording_session_id=?
                 AND perceptual_hash=? AND recorded_from=? AND recorded_to=? LIMIT 1
                """, (rs, row) -> clip(rs), bin(tenantId), bin(sessionId), decodedContentHash,
                timestamp(from), timestamp(to)).stream().findFirst();
    }

    @Override
    public int nextClipIndex(UUID tenantId, UUID sessionId) {
        Integer current = jdbc.queryForObject("""
                SELECT COALESCE(MAX(clip_index), -1) FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id=?
                """, Integer.class, bin(tenantId), bin(sessionId));
        return (current == null ? -1 : current) + 1;
    }

    @Override
    public void insertClip(UUID id, UUID tenantId, UUID sessionId, String clientClipId,
                           int clipIndex, String objectKey,
                           String mediaType, long objectSizeBytes, String sha256,
                           String decodedContentHash, Long clientDurationMs,
                           Long verifiedDurationMs, String verifyStatus,
                           Instant recordedFrom, Instant recordedTo, Instant now) {
        jdbc.update("""
                INSERT INTO sales_recording_clip
                    (id, tenant_id, recording_session_id, client_clip_id, clip_index, object_key, media_type,
                     object_size_bytes, sha256, perceptual_hash, client_duration_ms,
                     verified_duration_ms, recorded_from, recorded_to, upload_status,
                     verify_status, created_at, verified_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED', ?, ?, ?)
                """, bin(id), bin(tenantId), bin(sessionId), clientClipId, clipIndex, objectKey, mediaType,
                objectSizeBytes, sha256, decodedContentHash, clientDurationMs, verifiedDurationMs,
                timestamp(recordedFrom),
                timestamp(recordedTo), verifyStatus, timestamp(now),
                "VERIFIED".equals(verifyStatus) ? timestamp(now) : null);
    }

    @Override public void recordClipSource(UUID tenantId,UUID clipId,String source) {
        jdbc.update("UPDATE sales_recording_clip SET capture_source=? WHERE tenant_id=? AND id=?",source,bin(tenantId),bin(clipId));
    }

    @Override
    public int incrementSessionClipCount(UUID tenantId, UUID sessionId) {
        return jdbc.update("""
                UPDATE sales_recording_session
                   SET clip_count=clip_count+1,
                       version=version+1, updated_at=UTC_TIMESTAMP(6)
                 WHERE tenant_id=? AND id=?
                """, bin(tenantId), bin(sessionId));
    }

    @Override
    public int refreshSessionVerification(UUID tenantId, UUID sessionId,
                                          int maximumClipGapSeconds, Instant verifiedAt, List<RecordingClipRow> clips, Long silentDurationMs) {
        String currentEvidenceStatus = jdbc.queryForObject("""
                SELECT evidence_status FROM sales_recording_session
                 WHERE tenant_id=? AND id=?
                """, String.class, bin(tenantId), bin(sessionId));
        EvidenceSummary summary = summarize(clips, maximumClipGapSeconds,
                "REVIEW_REQUIRED".equals(currentEvidenceStatus));
        return jdbc.update("""
                UPDATE sales_recording_session
                   SET verified_total_duration_ms=?, maximum_observed_gap_ms=?, evidence_status=?, silent_duration_ms=?,
                       version=version+1, updated_at=?
                 WHERE tenant_id=? AND id=?
                """, summary.verifiedTotalDurationMs(), summary.maximumObservedGapMs(),
                summary.evidenceStatus(), silentDurationMs, timestamp(verifiedAt), bin(tenantId), bin(sessionId));
    }

    @Override
    public void flagSessionForReview(UUID tenantId, UUID sessionId, Instant detectedAt) {
        jdbc.update("""
                UPDATE sales_recording_session
                   SET evidence_status='REVIEW_REQUIRED', version=version+1, updated_at=?
                 WHERE tenant_id=? AND id=? AND evidence_status<>'REVIEW_REQUIRED'
                """, timestamp(detectedAt), bin(tenantId), bin(sessionId));
    }

    @Override
    public boolean hasReviewPlayback(UUID tenant, UUID reviewer, UUID visit, String version, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sales_audit_log
                 WHERE tenant_id=? AND target_type='SALES_VISIT' AND target_id=? AND actor_id=?
                   AND action_code='SALES_RECORDING_REVIEW_PLAY' AND result='SUCCESS' AND occurred_at>=?
                   AND detail_json->>'$.version'=?)
                """, Boolean.class, bin(tenant), bin(visit), bin(reviewer), timestamp(since), version));
    }

    @Override
    public boolean hasDuplicateAudioAudit(UUID tenantId, UUID visitId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sales_audit_log
                 WHERE tenant_id=? AND target_type='SALES_VISIT' AND target_id=?
                   AND action_code='SALES_RECORDING_DUPLICATE_AUDIO_DETECTED')
                """, Boolean.class, bin(tenantId), bin(visitId)));
    }

    @Override
    public void recordMediaDuration(UUID tenantId, UUID clipId, long durationMs) {
        if (durationMs <= 0) throw new IllegalArgumentException("Audio duration must be positive");
        jdbc.update("UPDATE sales_recording_clip SET media_duration_ms=? WHERE tenant_id=? AND id=?", durationMs, bin(tenantId), bin(clipId));
    }

    @Override
    public void recordDecodedMedia(UUID tenantId, UUID clipId, long durationMs, SignalMeasurement signal) {
        jdbc.update("UPDATE sales_recording_clip SET media_duration_ms=?, recording_signal=? WHERE tenant_id=? AND id=?",
                durationMs, signal == null ? null : json.writeValueAsString(signal), bin(tenantId), bin(clipId));
    }

    @Override
    public long uploadedTotalDurationMs(UUID tenantId, UUID sessionId) {
        Long total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(client_duration_ms), 0)
                  FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id=? AND upload_status='RECEIVED'
                """, Long.class, bin(tenantId), bin(sessionId));
        return total == null ? 0L : total;
    }

    @Override
    public List<RecordingClipRow> findClips(UUID tenantId, UUID sessionId) {
        return jdbc.query("""
                SELECT id, recording_session_id, client_clip_id, clip_index, object_key, media_type,
                       object_size_bytes, sha256, perceptual_hash, client_duration_ms, verified_duration_ms, media_duration_ms, recording_signal,
                       upload_status, verify_status, recorded_from, recorded_to, created_at
                  FROM sales_recording_clip
                 WHERE tenant_id=? AND recording_session_id=?
                 ORDER BY clip_index ASC
                """, (rs, row) -> clip(rs),
                bin(tenantId), bin(sessionId));
    }

    @Override
    public Optional<RecordingDiscardRow> findDiscardByClientId(
            UUID tenantId, UUID visitId, String clientClipId) {
        List<RecordingDiscardRow> rows = jdbc.query("""
                SELECT id, visit_id, client_clip_id, client_duration_ms, recorded_from, recorded_to,
                       discard_reason, disposition, created_at
                  FROM sales_recording_discard
                 WHERE tenant_id=? AND visit_id=? AND client_clip_id=?
                 LIMIT 1
                """, (rs, row) -> new RecordingDiscardRow(
                        SalesUuidCodec.decode(rs.getBytes("id")),
                        SalesUuidCodec.decode(rs.getBytes("visit_id")),
                        rs.getString("client_clip_id"), rs.getLong("client_duration_ms"),
                        rs.getTimestamp("recorded_from").toInstant(),
                        rs.getTimestamp("recorded_to").toInstant(),
                        rs.getString("discard_reason"), rs.getString("disposition"),
                        rs.getTimestamp("created_at").toInstant()),
                bin(tenantId), bin(visitId), clientClipId);
        return rows.stream().findFirst();
    }

    @Override
    public void insertDiscard(UUID id, UUID tenantId, UUID visitId, String clientClipId,
                              long clientDurationMs, Instant recordedFrom, Instant recordedTo,
                              String reason, Instant now) {
        jdbc.update("""
                INSERT INTO sales_recording_discard
                    (id, tenant_id, visit_id, client_clip_id, client_duration_ms,
                     recorded_from, recorded_to, discard_reason, disposition, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DISCARDED_NOT_STORED', ?)
                """, bin(id), bin(tenantId), bin(visitId), clientClipId, clientDurationMs,
                timestamp(recordedFrom), timestamp(recordedTo), reason, timestamp(now));
    }

    private RecordingClipRow clip(java.sql.ResultSet rs) throws java.sql.SQLException {
        String signal = rs.getString("recording_signal");
        return new RecordingClipRow(
                SalesUuidCodec.decode(rs.getBytes("id")),
                SalesUuidCodec.decode(rs.getBytes("recording_session_id")),
                rs.getString("client_clip_id"), rs.getInt("clip_index"),
                rs.getString("object_key"), rs.getString("media_type"),
                rs.getLong("object_size_bytes"), rs.getString("sha256"),
                rs.getString("perceptual_hash"),
                rs.getObject("client_duration_ms", Long.class),
                rs.getObject("verified_duration_ms", Long.class),
                rs.getString("upload_status"), rs.getString("verify_status"),
                timestamp(rs, "recorded_from"), timestamp(rs, "recorded_to"),
                rs.getTimestamp("created_at").toInstant(),rs.getObject("media_duration_ms",Long.class),
                signal == null ? null : json.readValue(signal, SignalMeasurement.class));
    }

    /** 仅聚合服务端已核验区间；客户端时间只定义位置，不能把重叠片段重复计时。 */
    static EvidenceSummary summarize(List<RecordingClipRow> clips, int maximumClipGapSeconds,
                                     boolean reviewAlreadyRequired) {
        boolean reviewRequired = reviewAlreadyRequired;
        boolean hasUnverified = false;
        Set<String> contentIdentities = new HashSet<>();
        List<Interval> claimedIntervals = new ArrayList<>();
        List<Interval> verifiedIntervals = new ArrayList<>();
        for (RecordingClipRow clip : clips) {
            if (!"RECEIVED".equals(clip.uploadStatus())) {
                hasUnverified = true;
                continue;
            }
            if (clip.sha256() == null || clip.sha256().isBlank()) {
                reviewRequired = true;
                continue;
            }
            String contentIdentity = clip.decodedContentHash() == null
                    || clip.decodedContentHash().isBlank()
                    ? "file:" + clip.sha256()
                    : "decoded:" + clip.decodedContentHash();
            if ((clip.signal() == null || !clip.signal().entirelySilent()) && !contentIdentities.add(contentIdentity)) {
                reviewRequired = true;
                continue;
            }
            if (!validInterval(clip.recordedFrom(), clip.recordedTo())) {
                reviewRequired = true;
                hasUnverified = true;
                continue;
            }
            claimedIntervals.add(new Interval(clip.recordedFrom(), clip.recordedTo()));
            if (!"VERIFIED".equals(clip.verifyStatus())) {
                hasUnverified = true;
                continue;
            }
            if (clip.verifiedDurationMs() == null || clip.verifiedDurationMs() <= 0) {
                reviewRequired = true;
                hasUnverified = true;
                continue;
            }
            Instant decodedEnd;
            try {
                decodedEnd = clip.recordedFrom().plusMillis(clip.verifiedDurationMs());
            } catch (RuntimeException error) {
                reviewRequired = true;
                hasUnverified = true;
                continue;
            }
            if (!decodedEnd.isAfter(clip.recordedFrom())) {
                reviewRequired = true;
                hasUnverified = true;
                continue;
            }
            verifiedIntervals.add(new Interval(clip.recordedFrom(), decodedEnd));
        }

        IntervalScan claimed = scan(claimedIntervals);
        IntervalScan verified = scan(verifiedIntervals);
        reviewRequired |= claimed.overlapDetected() || verified.overlapDetected();
        if (maximumClipGapSeconds > 0 && verified.maximumGapMs() > maximumClipGapSeconds * 1_000L) {
            reviewRequired = true;
        }
        long verifiedTotalDurationMs = unionDuration(verifiedIntervals);
        String evidenceStatus;
        if (reviewRequired) {
            evidenceStatus = "REVIEW_REQUIRED";
        } else if (hasUnverified) {
            evidenceStatus = "PENDING";
        } else if (!verifiedIntervals.isEmpty()) {
            evidenceStatus = "TECHNICALLY_VERIFIED";
        } else {
            evidenceStatus = "PENDING";
        }
        return new EvidenceSummary(verifiedTotalDurationMs, verified.maximumGapMs(), evidenceStatus);
    }

    private static boolean validInterval(Instant from, Instant to) {
        return from != null && to != null && from.isBefore(to);
    }

    private static IntervalScan scan(List<Interval> intervals) {
        if (intervals.isEmpty()) return new IntervalScan(0L, false);
        intervals.sort(Comparator.comparing(Interval::from).thenComparing(Interval::to));
        Instant currentEnd = intervals.getFirst().to();
        long maximumGapMs = 0L;
        boolean overlapDetected = false;
        for (int index = 1; index < intervals.size(); index++) {
            Interval next = intervals.get(index);
            if (next.from().isBefore(currentEnd)) {
                Instant overlapEnd = next.to().isBefore(currentEnd) ? next.to() : currentEnd;
                long overlapMs = Duration.between(next.from(), overlapEnd).toMillis();
                if (overlapMs > OVERLAP_REVIEW_TOLERANCE_MS) overlapDetected = true;
                if (next.to().isAfter(currentEnd)) currentEnd = next.to();
                continue;
            }
            maximumGapMs = Math.max(maximumGapMs, Duration.between(currentEnd, next.from()).toMillis());
            currentEnd = next.to();
        }
        return new IntervalScan(maximumGapMs, overlapDetected);
    }

    private static long unionDuration(List<Interval> intervals) {
        if (intervals.isEmpty()) return 0L;
        intervals.sort(Comparator.comparing(Interval::from).thenComparing(Interval::to));
        Instant currentFrom = intervals.getFirst().from();
        Instant currentTo = intervals.getFirst().to();
        long total = 0L;
        for (int index = 1; index < intervals.size(); index++) {
            Interval next = intervals.get(index);
            if (!next.from().isAfter(currentTo)) {
                if (next.to().isAfter(currentTo)) currentTo = next.to();
                continue;
            }
            total = Math.addExact(total, Duration.between(currentFrom, currentTo).toMillis());
            currentFrom = next.from();
            currentTo = next.to();
        }
        return Math.addExact(total, Duration.between(currentFrom, currentTo).toMillis());
    }

    private static Instant timestamp(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    record EvidenceSummary(long verifiedTotalDurationMs, long maximumObservedGapMs,
                           String evidenceStatus) {
    }

    private record Interval(Instant from, Instant to) {
    }

    private record IntervalScan(long maximumGapMs, boolean overlapDetected) {
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static byte[] bin(UUID value) {
        return SalesUuidCodec.encode(value);
    }
}
