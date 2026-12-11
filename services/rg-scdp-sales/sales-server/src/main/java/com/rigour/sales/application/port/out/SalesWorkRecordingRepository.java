package com.rigour.sales.application.port.out;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.rigour.sales.application.port.out.RecordingMediaVerifier.SignalMeasurement;

/** 拜访录音会话与片段元数据持久化端口；音频字节由 FileStorage 保管，这里只登记事实。 */
public interface SalesWorkRecordingRepository {

    com.rigour.sales.api.v1.model.RecordingVoiceActivity voiceActivity(UUID tenantId, UUID visitId);

    Optional<RecordingSessionRow> findSession(UUID tenantId, UUID visitId);

    UUID ensureSession(UUID id, UUID tenantId, UUID visitId, Instant now);

    void lockSession(UUID tenantId, UUID sessionId);

    Optional<RecordingClipRow> findClipByClientId(UUID tenantId, UUID sessionId, String clientClipId);

    Optional<RecordingClipRow> findClipBySha256(UUID tenantId, UUID sessionId, String sha256);

    Optional<RecordingClipRow> findClipByDecodedContentHash(
            UUID tenantId, UUID sessionId, String decodedContentHash);

    Optional<RecordingClipRow> findClipByDecodedContentHashOutsideSession(
            UUID tenantId, UUID sessionId, String decodedContentHash);

    Optional<RecordingClipRow> findClipByContentAndInterval(UUID tenantId, UUID sessionId,
            String decodedContentHash, Instant from, Instant to);

    int nextClipIndex(UUID tenantId, UUID sessionId);

    void insertClip(UUID id, UUID tenantId, UUID sessionId, String clientClipId,
                    int clipIndex, String objectKey,
                    String mediaType, long objectSizeBytes, String sha256, String decodedContentHash,
                    Long clientDurationMs,
                    Long verifiedDurationMs, String verifyStatus,
                    Instant recordedFrom, Instant recordedTo, Instant now);

    void recordClipSource(UUID tenantId,UUID clipId,String source);

    void recordMediaDuration(UUID tenantId, UUID clipId, long durationMs);

    void recordDecodedMedia(UUID tenantId, UUID clipId, long durationMs, SignalMeasurement signal);

    int incrementSessionClipCount(UUID tenantId, UUID sessionId);

    /** 按已核验片段的录制区间并集重算可信时长，并识别重复、重叠和超间隙风险。 */
    int refreshSessionVerification(UUID tenantId, UUID sessionId,
                                   int maximumClipGapSeconds, Instant verifiedAt, List<RecordingClipRow> clips, Long silentDurationMs);

    void flagSessionForReview(UUID tenantId, UUID sessionId, Instant detectedAt);

    boolean hasDuplicateAudioAudit(UUID tenantId, UUID visitId);
    boolean hasReviewPlayback(UUID tenant, UUID reviewer, UUID visit, String version, Instant since);

    long uploadedTotalDurationMs(UUID tenantId, UUID sessionId);

    List<RecordingClipRow> findClips(UUID tenantId, UUID sessionId);

    Optional<RecordingDiscardRow> findDiscardByClientId(
            UUID tenantId, UUID visitId, String clientClipId);

    void insertDiscard(UUID id, UUID tenantId, UUID visitId, String clientClipId,
                       long clientDurationMs, Instant recordedFrom, Instant recordedTo,
                       String reason, Instant now);

    record RecordingSessionRow(
            UUID id, UUID visitId, String status, String evidenceStatus,
            int clipCount, long verifiedTotalDurationMs, boolean voiceActivityEnabled) {
    }

    record RecordingClipRow(
            UUID id, UUID sessionId, String clientClipId, int clipIndex, String objectKey, String mediaType,
            long objectSizeBytes, String sha256, String decodedContentHash, Long clientDurationMs,
            Long verifiedDurationMs, String uploadStatus, String verifyStatus,
            Instant recordedFrom, Instant recordedTo, Instant createdAt, Long mediaDurationMs, SignalMeasurement signal) {
        public RecordingClipRow(UUID id, UUID sessionId, String clientClipId, int clipIndex, String objectKey, String mediaType,
                long objectSizeBytes, String sha256, String decodedContentHash, Long clientDurationMs,
                Long verifiedDurationMs, String uploadStatus, String verifyStatus,
                Instant recordedFrom, Instant recordedTo, Instant createdAt) {
            this(id,sessionId,clientClipId,clipIndex,objectKey,mediaType,objectSizeBytes,sha256,decodedContentHash,
                    clientDurationMs,verifiedDurationMs,uploadStatus,verifyStatus,recordedFrom,recordedTo,createdAt,null,null);
        }
    }

    record RecordingDiscardRow(
            UUID id, UUID visitId, String clientClipId, long clientDurationMs,
            Instant recordedFrom, Instant recordedTo, String reason,
            String disposition, Instant createdAt) {
    }
}
