package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.RecordingClipView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.RecordingSessionView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.DiscardRecordingClipCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.DiscardRecordingClipView;
import com.rigour.sales.application.port.out.SalesWorkRecordingRepository;
import com.rigour.sales.application.port.out.RecordingMediaVerifier;
import com.rigour.sales.application.port.out.RecordingMediaVerifier.SignalMeasurement;
import com.rigour.sales.api.v1.model.RecordingSilence;
import com.rigour.sales.application.port.out.SalesWorkRecordingRepository.RecordingClipRow;
import com.rigour.sales.application.port.out.SalesWorkRecordingRepository.RecordingDiscardRow;
import com.rigour.sales.application.port.out.SalesWorkRecordingRepository.RecordingSessionRow;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitSnapshot;
import com.rigour.sales.infrastructure.config.SalesRecordingProperties;
import com.rigour.shared.audit.AuditEvent;
import com.rigour.shared.audit.AuditSink;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.core.api.ApiErrorDetail;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.file.FileMetadata;
import com.rigour.shared.file.FileStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * 拜访录音采集用例：片段字节走 FileStorage，会话/片段事实落 Sales Work 库。
 * 录音由销售在拜访中主动开启；只有服务端全帧实际解码成功的 AAC 才计入可信时长，
 * 未经可信解码的合法变体保持待核验，不做客户端自证。
 */
@Service
public class SalesWorkRecordingService {

    private static final Logger log = LoggerFactory.getLogger(SalesWorkRecordingService.class);
    private static final long MAX_CLIP_DURATION_MS = 600_000L;
    private static final long DURATION_CLOCK_TOLERANCE_MS = 5_000L;
    /** Only absorbs codec-frame quantization and tiny timing jitter at the minimum boundary. */
    private static final long MINIMUM_CLIP_CODEC_PADDING_TOLERANCE_MS = 250L;

    private static final Map<String, String> AUDIO_EXTENSIONS = Map.of(
            "audio/m4a", ".m4a",
            "audio/x-m4a", ".m4a",
            "audio/aac", ".aac",
            "audio/mp4", ".m4a",
            "audio/mpeg", ".mp3",
            "audio/wav", ".wav",
            "audio/x-wav", ".wav",
            "audio/amr", ".amr",
            "application/octet-stream", ".m4a");

    private final SalesWorkRecordingRepository recordingRepository;
    private final SalesWorkVisitRepository visitRepository;
    private final SalesWorkQueryRepository queryRepository;
    private final SalesWorkContextService contextService;
    private final RecordingMediaVerifier mediaVerifier;
    private final SalesWorkVisitAssessmentService assessmentService;
    private final FileStorage fileStorage;
    private final SalesRecordingProperties properties;
    private final AuditSink auditSink;
    private final Clock clock;
    private final com.rigour.sales.application.port.out.SalesRecordingAnalysisRepository analysis;

    public SalesWorkRecordingService(SalesWorkRecordingRepository recordingRepository,
                                     SalesWorkVisitRepository visitRepository,
                                     SalesWorkQueryRepository queryRepository,
                                     SalesWorkContextService contextService,
                                     RecordingMediaVerifier mediaVerifier,
                                     SalesWorkVisitAssessmentService assessmentService,
                                     FileStorage fileStorage,
                                     SalesRecordingProperties properties,
                                     AuditSink auditSink,
                                     Clock clock, com.rigour.sales.application.port.out.SalesRecordingAnalysisRepository analysis) {
        this.recordingRepository = recordingRepository;
        this.visitRepository = visitRepository;
        this.queryRepository = queryRepository;
        this.contextService = contextService;
        this.mediaVerifier = mediaVerifier;
        this.assessmentService = assessmentService;
        this.fileStorage = fileStorage;
        this.properties = properties;
        this.auditSink = auditSink;
        this.clock = clock;
        this.analysis = analysis;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public RecordingClipView uploadClip(UUID visitId, MultipartFile file, String clientClipId, Long durationMs,
                                        Instant recordedFrom, Instant recordedTo) {
        return uploadClip(visitId,file,clientClipId,durationMs,recordedFrom,recordedTo,null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public RecordingClipView uploadClip(UUID visitId,MultipartFile file,String clientClipId,Long durationMs,
            Instant recordedFrom,Instant recordedTo,String captureSource) {
        CallerIdentity caller = requireCaller("sales:recording:own:write");
        if (visitId == null || file == null || file.isEmpty()) {
            throw invalid("录音文件不能为空");
        }
        if (file.getSize() > properties.getMaxClipBytes()) {
            throw invalid("录音片段超过大小限制 " + properties.getMaxClipBytes() + " 字节");
        }
        String normalizedClientClipId = normalizeClientClipId(clientClipId);
        if ("FILE_IMPORT".equals(captureSource)) throw invalid("只允许App现场录音");
        boolean nativeDurationUnknown = "APP_RECORDER".equals(captureSource) && durationMs == null;
        validateTiming(durationMs, recordedFrom, recordedTo, nativeDurationUnknown);
        Instant receivedAt = clock.instant();
        SalesWorkContextService.SalesIdentity identity = contextService.resolveIdentity(caller, receivedAt);
        VisitSnapshot visit = visitRepository
                .findVisit(caller.tenantId(), identity.profile().id(), visitId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        if (!"CHECKED_IN".equals(visit.status()) && !"CHECKED_OUT".equals(visit.status()) && !"CANCELLED".equals(visit.status())) {
            throw new BusinessException(ErrorCode.SALES_VISIT_INVALID_STATE, "当前拜访状态不允许上传录音", List.of());
        }
        var visitPolicy=queryRepository.findVisitPolicy(caller.tenantId(),visit.visitPolicyVersionId())
            .orElseThrow(()->new BusinessException(ErrorCode.SALES_VISIT_POLICY_NOT_FOUND));
        SalesCapturePolicyChecks.recording(visitPolicy,captureSource);
        if (recordedFrom.isBefore(visit.checkedInAt().minusSeconds(60))) {
            throw invalid("录音开始时间早于本次拜访");
        }
        Instant latestAllowed = visit.checkedOutAt() == null ? receivedAt.plusSeconds(60)
                : visit.checkedOutAt().plusSeconds(60);
        // 自动离店时间可按轨迹回写。先判断起录时刻，避免短片段利用通用的 60 秒结束宽限。
        if (visit.checkedOutAt() != null && (recordedFrom.isAfter(visit.checkedOutAt().plusSeconds(5))
                || recordedTo.isAfter(latestAllowed))) {
            Instant checkout = visit.checkedOutAt();
            Instant automaticReceipt = visitRepository.findCheckpoints(caller.tenantId(), visitId).stream()
                    .filter(cp -> "CHECK_OUT".equals(cp.checkpointType()) && cp.serverReceivedAt() != null)
                    .filter(cp -> {
                        String event = cp.deviceEventId() == null ? "" : cp.deviceEventId();
                        if (event.startsWith("visit-auto-check-out:")) return true;
                        // 旧记录没有明确前缀时，只有按现场时间回写的离店点才适用。
                        return !event.startsWith("visit-check-out:") && checkout.equals(cp.clientOccurredAt())
                                && cp.serverReceivedAt().isAfter(checkout);
                    })
                    .map(SalesWorkVisitRepository.VisitCheckpointSnapshot::serverReceivedAt)
                    .max(Instant::compareTo).orElse(null);
            if (automaticReceipt != null) {
                if (recordedFrom.isAfter(checkout.plusSeconds(5)))
                    throw invalid("录音开始时间超出本次拜访范围");
                if ("APP_RECORDER".equals(captureSource) && automaticReceipt.isAfter(checkout)) {
                    Instant extended = automaticReceipt.plusSeconds(90);
                    Instant ceiling = receivedAt.plusSeconds(60);
                    latestAllowed = extended.isBefore(ceiling) ? extended : ceiling;
                }
            }
        }
        if (recordedTo.isAfter(latestAllowed)) {
            throw invalid("录音结束时间超出本次拜访范围");
        }
        long minimumClipDurationMs = "APP_RECORDER".equals(captureSource) ? 0 : minimumClipDurationMs();
        if (durationMs != null && durationMs < minimumClipDurationMs) {
            throw invalid("录音片段不足 " + properties.getMinimumClipSeconds() + " 秒，不保存且不计入有效时长");
        }

        byte[] bytes = readBytes(file);
        String sha256 = sha256Hex(bytes);
        String contentType = file.getContentType() == null ? "application/octet-stream" : file.getContentType();
        if (!AUDIO_EXTENSIONS.containsKey(contentType)) {
            throw invalid("不支持的录音媒体类型: " + contentType);
        }
        var verification = mediaVerifier.verify(contentType, bytes);
        if ("INVALID".equals(verification.status())) {
            log.warn("录音媒体校验失败 requestId={} mediaType={} size={} reason={}",
                    RequestContext.getRequestId(), contentType, bytes.length, verification.reason());
            throw new BusinessException(ErrorCode.SALES_RECORDING_INVALID,
                    "录音文件不是完整有效的AAC音频",
                    List.of(new ApiErrorDetail("file", verification.reason(),
                            "录音容器或帧结构校验失败")));
        }
        Long decodedDurationMs = "VERIFIED".equals(verification.status())
                ? verification.observedDurationMs() : null;
        if (decodedDurationMs != null
                && decodedDurationMs + MINIMUM_CLIP_CODEC_PADDING_TOLERANCE_MS
                < minimumClipDurationMs) {
            throw invalid("服务端核验录音片段不足 " + properties.getMinimumClipSeconds()
                    + " 秒，不保存且不计入有效时长");
        }
        Long verifiedDurationMs = decodedDurationMs;
        String verifyStatus = "VERIFIED".equals(verification.status()) ? "VERIFIED" : "PENDING";
        if ("VERIFIED".equals(verifyStatus)) {
            long recordedIntervalMs = Duration.between(recordedFrom, recordedTo).toMillis();
            // Native onStop supplies a file path, not its duration. Count decoded audio only;
            // the device's elapsed timer must not turn missing audio into trusted time.
            boolean durationMismatch = nativeDurationUnknown
                    ? decodedDurationMs > recordedIntervalMs + durationVerificationTolerance()
                    : Math.abs(decodedDurationMs - durationMs) > durationVerificationTolerance();
            if (durationMismatch) {
                verifyStatus = "DURATION_MISMATCH";
                verifiedDurationMs = null;
            } else {
                verifiedDurationMs = Math.min(decodedDurationMs, nativeDurationUnknown
                        ? recordedIntervalMs : Math.min(durationMs, recordedIntervalMs));
            }
        }
        String decodedContentHash = verification.decodedContentHash();
        int maximumClipGapSeconds = queryRepository
                .findVisitPolicy(caller.tenantId(), visit.visitPolicyVersionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_POLICY_NOT_FOUND))
                .maximumClipGapSeconds();
        UUID sessionId = recordingRepository.ensureSession(UUID.randomUUID(), caller.tenantId(),
                visitId, receivedAt);
        recordingRepository.lockSession(caller.tenantId(), sessionId);
        var existing = recordingRepository.findClipByClientId(
                caller.tenantId(), sessionId, normalizedClientClipId);
        if (existing.isPresent()) {
            RecordingClipRow row = existing.get();
            if (!Objects.equals(row.sha256(), sha256)
                    || (!nativeDurationUnknown && !Objects.equals(row.clientDurationMs(), durationMs))
                    || !samePersistedInstant(row.recordedFrom(), recordedFrom)
                    || !samePersistedInstant(row.recordedTo(), recordedTo)) {
                throw invalid("clientClipId已被不同录音内容使用");
            }
            return clipView(row);
        }
        // Identical zero PCM cannot identify an individual recording. Its capture interval can.
        boolean silent = "VERIFIED".equals(verifyStatus) && verification.signal() != null && verification.signal().entirelySilent();
        var duplicateAudio = silent
                ? recordingRepository.findClipByContentAndInterval(caller.tenantId(), sessionId, decodedContentHash, recordedFrom, recordedTo)
                : recordingRepository.findClipBySha256(caller.tenantId(), sessionId, sha256);
        if (duplicateAudio.isPresent()) {
            if (silent) return duplicateReceipt(duplicateAudio.get(), normalizedClientClipId, receivedAt);
            recordingRepository.flagSessionForReview(caller.tenantId(), sessionId, receivedAt);
            appendAudit(caller, "SALES_RECORDING_DUPLICATE_AUDIO_DETECTED", visitId, Map.of(
                    "reasonCode", "DUPLICATE_AUDIO_HASH",
                    "attemptedClientClipId", normalizedClientClipId));
            if (!"CANCELLED".equals(visit.status())) assessmentService.assess(caller, visitId);
            return duplicateReceipt(duplicateAudio.get(), normalizedClientClipId, receivedAt);
        }
        if (!silent && decodedContentHash != null) {
            var duplicateDecodedContent = recordingRepository.findClipByDecodedContentHash(
                    caller.tenantId(), sessionId, decodedContentHash);
            if (duplicateDecodedContent.isPresent()) {
                recordingRepository.flagSessionForReview(caller.tenantId(), sessionId, receivedAt);
                appendAudit(caller, "SALES_RECORDING_DUPLICATE_AUDIO_DETECTED", visitId, Map.of(
                        "reasonCode", "DUPLICATE_DECODED_CONTENT",
                        "attemptedClientClipId", normalizedClientClipId));
                if (!"CANCELLED".equals(visit.status())) assessmentService.assess(caller, visitId);
                return duplicateReceipt(duplicateDecodedContent.get(), normalizedClientClipId, receivedAt);
            }
            recordingRepository.findClipByDecodedContentHashOutsideSession(
                            caller.tenantId(), sessionId, decodedContentHash)
                    .ifPresent(previous -> {
                        recordingRepository.flagSessionForReview(
                                caller.tenantId(), previous.sessionId(), receivedAt);
                        recordingRepository.flagSessionForReview(
                                caller.tenantId(), sessionId, receivedAt);
                        appendAudit(caller, "SALES_RECORDING_CROSS_SESSION_REUSE_DETECTED",
                                visitId, Map.of(
                                        "reasonCode", "DUPLICATE_DECODED_CONTENT_CROSS_SESSION",
                                        "attemptedClientClipId", normalizedClientClipId));
                    });
        }
        int clipIndex = recordingRepository.nextClipIndex(caller.tenantId(), sessionId);
        UUID clipId = UUID.nameUUIDFromBytes((caller.tenantId() + ":" + visitId + ":"
                + normalizedClientClipId).getBytes(StandardCharsets.UTF_8));
        String storageContentType = verification.detectedMediaType() == null
                ? contentType : verification.detectedMediaType();
        String objectKey = caller.tenantId() + "/visits/" + visitId + "/clips/" + clipId
                + AUDIO_EXTENSIONS.get(storageContentType);
        String originalFilename = Objects.equals(storageContentType, contentType)
                ? file.getOriginalFilename()
                : normalizedClientClipId + AUDIO_EXTENSIONS.get(storageContentType);

        fileStorage.put(new FileMetadata(caller.tenantId().toString(), objectKey,
                originalFilename == null ? objectKey : originalFilename,
                storageContentType, bytes.length, sha256,
                OffsetDateTime.ofInstant(receivedAt, ZoneOffset.UTC)), new ByteArrayInputStream(bytes));

        recordingRepository.insertClip(clipId, caller.tenantId(), sessionId, normalizedClientClipId,
                clipIndex, objectKey, storageContentType, bytes.length, sha256, decodedContentHash,
                durationMs,
                verifiedDurationMs, verifyStatus,
                recordedFrom, recordedTo, receivedAt);
        recordingRepository.recordClipSource(caller.tenantId(),clipId,captureSource);
        if (decodedDurationMs != null) recordingRepository.recordDecodedMedia(caller.tenantId(), clipId, decodedDurationMs, verification.signal());
        recordingRepository.incrementSessionClipCount(caller.tenantId(), sessionId);
        var clips = recordingRepository.findClips(caller.tenantId(), sessionId);
        var measuredSilence = recordingSilence(clips);
        recordingRepository.refreshSessionVerification(caller.tenantId(), sessionId, maximumClipGapSeconds, receivedAt, clips,
                measuredSilence == null ? null : measuredSilence.durationMs());
        appendAudit(caller, "SALES_RECORDING_CLIP_UPLOADED", visitId, Map.of(
                "clipIndex", Integer.toString(clipIndex),
                "objectSizeBytes", Long.toString(bytes.length),
                "verifyStatus", verifyStatus));
        // Publish every accepted clip: completion can commit while this upload is in flight.
        // READ_COMMITTED ensures the versioned outbox contains the latest committed visit facts.
        if (!"CANCELLED".equals(visit.status())) assessmentService.assess(caller, visitId);
        if (visitPolicy.aiAsrEnabled() && "APP_RECORDER".equals(captureSource)) {
            analysis.enqueue(caller.tenantId(), visitId, clipId, receivedAt);
        }
        return new RecordingClipView(clipId, sessionId, normalizedClientClipId,
                clipIndex, bytes.length, durationMs,
                "RECEIVED", receivedAt, decodedDurationMs != null ? decodedDurationMs : durationMs != null ? durationMs : Duration.between(recordedFrom,recordedTo).toMillis(),
                decodedDurationMs == null, verifyStatus, verifiedDurationMs, silentDuration(verification.signal()));
    }

    public record RecordingPlayback(String mediaType, byte[] bytes) {}

    @org.springframework.beans.factory.annotation.Autowired private SalesRecordingPlaybackService playback;
    private CallerIdentity requireOwnPlayback(UUID visitId) {
        var caller=requireCaller("sales:recording:own:read");
        var identity=contextService.resolveIdentity(caller,clock.instant());
        visitRepository.findVisit(caller.tenantId(),identity.profile().id(),visitId)
                .orElseThrow(()->new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        return caller;
    }
    public com.rigour.sales.api.v1.model.VisitRecordingPlayback prepareOwnPlayback(UUID visitId) {
        return playback.prepare(requireOwnPlayback(visitId).tenantId(),visitId);
    }
    public RecordingPlayback playOwnRecording(UUID visitId,String version) {
        var caller=requireOwnPlayback(visitId);
        var bytes=playback.content(caller.tenantId(),visitId,version);
        appendAudit(caller,"SALES_RECORDING_OWN_PLAY",visitId,Map.of("version",version));
        return new RecordingPlayback("audio/mp4",bytes);
    }

    public RecordingPlayback playOwnClip(UUID visitId, UUID clipId) {
        CallerIdentity caller = requireCaller("sales:recording:own:read");
        var identity=contextService.resolveIdentity(caller,clock.instant());
        visitRepository.findVisit(caller.tenantId(),identity.profile().id(),visitId)
                .orElseThrow(()->new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        var recording=recordingRepository.findSession(caller.tenantId(),visitId)
                .orElseThrow(()->invalid("拜访没有可播放的录音"));
        var clip=recordingRepository.findClips(caller.tenantId(),recording.id()).stream()
                .filter(item->item.id().equals(clipId)).findFirst().orElseThrow(()->invalid("录音片段不存在"));
        try(var input=fileStorage.open(caller.tenantId().toString(),clip.objectKey())) {
            byte[] bytes=input.readAllBytes();
            if(bytes.length!=clip.objectSizeBytes()) throw new IOException("recording size mismatch");
            appendAudit(caller,"SALES_RECORDING_OWN_PLAY",visitId,Map.of("clipId",clipId.toString()));
            return new RecordingPlayback(clip.mediaType(),bytes);
        } catch(IOException error) { throw new BusinessException(ErrorCode.SALES_RECORDING_STORAGE_FAILED,"录音片段读取失败",List.of()); }
    }

    public RecordingSessionView recordings(UUID visitId) {
        CallerIdentity caller = requireCaller("sales:recording:own:read");
        SalesWorkContextService.SalesIdentity identity = contextService.resolveIdentity(caller, clock.instant());
        VisitSnapshot visit = visitRepository.findVisit(caller.tenantId(), identity.profile().id(), visitId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        var policy = queryRepository.findVisitPolicy(caller.tenantId(), visit.visitPolicyVersionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_POLICY_NOT_FOUND));
        return recordingRepository.findSession(caller.tenantId(), visitId)
                .map(session -> {
                    var clips = recordingRepository.findClips(caller.tenantId(), session.id());
                    return new RecordingSessionView(session.id(), visitId, session.status(),
                        session.evidenceStatus(),
                        session.clipCount(), recordingRepository.uploadedTotalDurationMs(
                                caller.tenantId(), session.id()), session.verifiedTotalDurationMs(),
                        policy.recordingEnabled(), policy.minimumRecordingSeconds(),
                        0,
                        clips.stream().map(SalesWorkRecordingService::clipView).toList(),
                        "REVIEW_REQUIRED".equals(session.evidenceStatus()) && recordingRepository.hasDuplicateAudioAudit(caller.tenantId(), visitId),
                        recordingSilence(clips), session.voiceActivityEnabled() ? recordingRepository.voiceActivity(caller.tenantId(), visitId) : null,
                        session.voiceActivityEnabled());
                })
                .orElseGet(() -> new RecordingSessionView(null, visitId, "NOT_STARTED", "PENDING", 0,
                        0L, 0L, policy.recordingEnabled(), policy.minimumRecordingSeconds(),
                        0, List.of(), false, null, null, null));
    }

    /**
     * 登记客户端主动丢弃的短录音。只保留时长、原因和拜访关联审计，不创建录音会话、
     * 不写对象存储，避免误触音频进入敏感证据库。
     */
    @Transactional
    public DiscardRecordingClipView discardClip(UUID visitId, DiscardRecordingClipCommand command) {
        CallerIdentity caller = requireCaller("sales:recording:own:write");
        if (visitId == null || command == null) throw invalid("短录音登记参数不能为空");
        String clientClipId = normalizeClientClipId(command.clientClipId());
        validateDiscardTiming(command.durationMs(), command.recordedFrom(), command.recordedTo());
        if (command.durationMs() >= minimumClipDurationMs()) {
            throw invalid("达到最低时长的录音必须上传，不允许按短录音丢弃");
        }
        if (!"TOO_SHORT".equals(command.reason())) {
            throw invalid("短录音丢弃原因仅支持TOO_SHORT");
        }
        // 首次响应与 MySQL DATETIME(6) 读取后的幂等响应使用相同精度。
        Instant recordedAt = clock.instant().plusNanos(500).truncatedTo(ChronoUnit.MICROS);
        SalesWorkContextService.SalesIdentity identity = contextService.resolveIdentity(caller, recordedAt);
        VisitSnapshot visit = visitRepository
                .findVisit(caller.tenantId(), identity.profile().id(), visitId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        if (!"CHECKED_IN".equals(visit.status()) && !"CHECKED_OUT".equals(visit.status()) && !"CANCELLED".equals(visit.status())) {
            throw new BusinessException(ErrorCode.SALES_VISIT_INVALID_STATE,
                    "当前拜访状态不允许登记短录音", List.of());
        }
        if (command.recordedFrom().isBefore(visit.checkedInAt().minusSeconds(60))) {
            throw invalid("录音开始时间早于本次拜访");
        }
        Instant latestAllowed = visit.checkedOutAt() == null ? recordedAt.plusSeconds(60)
                : visit.checkedOutAt().plusSeconds(60);
        if (command.recordedTo().isAfter(latestAllowed)) {
            throw invalid("录音结束时间超出本次拜访范围");
        }
        var existing = recordingRepository.findDiscardByClientId(
                caller.tenantId(), visitId, clientClipId);
        if (existing.isPresent()) {
            RecordingDiscardRow row = existing.get();
            if (row.clientDurationMs() != command.durationMs()
                    || !samePersistedInstant(row.recordedFrom(), command.recordedFrom())
                    || !samePersistedInstant(row.recordedTo(), command.recordedTo())
                    || !row.reason().equals(command.reason())) {
                throw invalid("clientClipId已被不同短录音登记使用");
            }
            return new DiscardRecordingClipView(row.clientClipId(), row.clientDurationMs(),
                    row.disposition(), row.createdAt());
        }
        UUID discardId = UUID.nameUUIDFromBytes((caller.tenantId() + ":" + visitId + ":discard:"
                + clientClipId).getBytes(StandardCharsets.UTF_8));
        recordingRepository.insertDiscard(discardId, caller.tenantId(), visitId, clientClipId,
                command.durationMs(), command.recordedFrom(), command.recordedTo(),
                command.reason(), recordedAt);
        appendAudit(caller, "SALES_RECORDING_CLIP_DISCARDED_SHORT", visitId, Map.of(
                "clientClipId", clientClipId,
                "durationMs", Long.toString(command.durationMs()),
                "reason", command.reason()));
        return new DiscardRecordingClipView(clientClipId, command.durationMs(),
                "DISCARDED_NOT_STORED", recordedAt);
    }

    private static RecordingClipView duplicateReceipt(RecordingClipRow original, String attemptedId, Instant receivedAt) {
        return new RecordingClipView(original.id(), original.sessionId(), attemptedId, original.clipIndex(),
                original.objectSizeBytes(), null, "DUPLICATE_NOT_COUNTED", receivedAt, 0L, false, "DUPLICATE", 0L, null);
    }

    private static RecordingClipView clipView(RecordingClipRow row) {
        return new RecordingClipView(row.id(), row.sessionId(), row.clientClipId(), row.clipIndex(),
                row.objectSizeBytes(), row.clientDurationMs(), row.uploadStatus(), row.createdAt(),
                row.mediaDurationMs() != null ? row.mediaDurationMs() : row.clientDurationMs() != null ? row.clientDurationMs() : Duration.between(row.recordedFrom(),row.recordedTo()).toMillis(),
                row.mediaDurationMs() == null, row.verifyStatus(), row.verifiedDurationMs(), silentDuration(row.signal()));
    }

    private static Long silentDuration(SignalMeasurement signal) {
        return signal == null ? null : signal.silentDurationMs();
    }

    static RecordingSilence recordingSilence(List<RecordingClipRow> clips) {
        var periods = new ArrayList<RecordingSilence.Period>();
        int measured = 0;
        for (var clip : clips) {
            if (clip.signal() == null || clip.recordedFrom() == null || clip.recordedTo() == null) continue;
            measured++;
            long window = Duration.between(clip.recordedFrom(), clip.recordedTo()).toMillis();
            for (var range : clip.signal().ranges()) {
                long end = Math.min(range.endMs(), window);
                if (range.startMs() < end) periods.add(new RecordingSilence.Period(
                        clip.recordedFrom().plusMillis(range.startMs()), clip.recordedFrom().plusMillis(end)));
            }
        }
        if (measured == 0) return null;
        periods.sort(Comparator.comparing(RecordingSilence.Period::from));
        var merged = new ArrayList<RecordingSilence.Period>();
        for (var next : periods) {
            if (merged.isEmpty() || merged.getLast().to().isBefore(next.from())) merged.add(next);
            else if (next.to().isAfter(merged.getLast().to()))
                merged.set(merged.size() - 1, new RecordingSilence.Period(merged.getLast().from(), next.to()));
        }
        long total = merged.stream().mapToLong(r -> Duration.between(r.from(), r.to()).toMillis()).sum();
        return new RecordingSilence(total, measured == clips.size(), List.copyOf(merged));
    }

    private static String normalizeClientClipId(String value) {
        if (value == null || value.isBlank()) throw invalid("clientClipId不能为空");
        String normalized = value.trim();
        if (normalized.length() > 128) throw invalid("clientClipId长度不能超过128");
        return normalized;
    }

    private static void validateTiming(Long durationMs, Instant recordedFrom, Instant recordedTo,
                                       boolean nativeDurationUnknown) {
        if (!nativeDurationUnknown && (durationMs == null || durationMs <= 0 || durationMs > MAX_CLIP_DURATION_MS)) {
            throw invalid("durationMs必须在1到600000之间");
        }
        if (recordedFrom == null || recordedTo == null || !recordedFrom.isBefore(recordedTo)) {
            throw invalid("recordedFrom和recordedTo必须构成有效时间范围");
        }
        long wallClockDuration = Duration.between(recordedFrom, recordedTo).toMillis();
        if (nativeDurationUnknown && wallClockDuration > MAX_CLIP_DURATION_MS + DURATION_CLOCK_TOLERANCE_MS) {
            throw invalid("录音起止时间超过单片段时长限制");
        }
        if (!nativeDurationUnknown && Math.abs(wallClockDuration - durationMs) > DURATION_CLOCK_TOLERANCE_MS) {
            throw invalid("durationMs与录音起止时间不一致");
        }
    }

    private static void validateDiscardTiming(Long durationMs, Instant recordedFrom, Instant recordedTo) {
        if (durationMs == null || durationMs < 0 || durationMs > MAX_CLIP_DURATION_MS) {
            throw invalid("短录音durationMs必须在0到600000之间");
        }
        if (recordedFrom == null || recordedTo == null || recordedFrom.isAfter(recordedTo)) {
            throw invalid("短录音recordedFrom和recordedTo必须构成有效时间范围");
        }
        long wallClockDuration = Duration.between(recordedFrom, recordedTo).toMillis();
        if (Math.abs(wallClockDuration - durationMs) > DURATION_CLOCK_TOLERANCE_MS) {
            throw invalid("短录音durationMs与录音起止时间不一致");
        }
    }

    private long minimumClipDurationMs() {
        if (properties.getMinimumClipSeconds() <= 0 || properties.getMinimumClipSeconds() > 600) {
            throw new IllegalStateException("sales.recording.minimum-clip-seconds必须在1到600之间");
        }
        return properties.getMinimumClipSeconds() * 1_000L;
    }

    private static long durationVerificationTolerance() {
        return DURATION_CLOCK_TOLERANCE_MS;
    }

    private static boolean samePersistedInstant(Instant persisted, Instant requested) {
        // 与 MySQL DATETIME(6) 的微秒四舍五入口径一致，不比较数据库无法保留的纳秒尾数。
        return persisted==null && requested==null || persisted != null && requested != null
                && persisted.plusNanos(500).truncatedTo(ChronoUnit.MICROS)
                .equals(requested.plusNanos(500).truncatedTo(ChronoUnit.MICROS));
    }

    private byte[] readBytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException error) {
            throw new BusinessException(ErrorCode.SALES_RECORDING_STORAGE_FAILED,
                    "录音片段读取失败", List.of());
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256不可用", error);
        }
    }

    private CallerIdentity requireCaller(String permission) {
        CallerIdentity caller = SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission(permission);
        return caller;
    }

    private void appendAudit(CallerIdentity caller, String action, UUID visitId,
                             Map<String, String> attributes) {
        auditSink.append(new AuditEvent(caller.tenantId().toString(), RequestContext.getRequestId(),
                caller.userId().toString(), action, "SALES_VISIT", visitId.toString(), attributes,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.SALES_RECORDING_INVALID, message, List.of());
    }
}
