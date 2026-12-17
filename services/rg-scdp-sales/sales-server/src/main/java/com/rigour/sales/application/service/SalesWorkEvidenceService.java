package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.VisitEvidenceSummaryView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.VisitPhotoEvidenceView;
import com.rigour.sales.application.port.out.SalesWorkEvidenceRepository;
import com.rigour.sales.application.port.out.SalesWorkEvidenceRepository.PhotoEvidenceRow;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitSnapshot;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository.VisitPolicy;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitTargetSnapshot;
import com.rigour.sales.infrastructure.config.SalesEvidenceProperties;
import com.rigour.shared.audit.AuditEvent;
import com.rigour.shared.audit.AuditSink;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.file.FileMetadata;
import com.rigour.shared.file.FileStorage;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

/**
 * 现场门头照证据用例。服务端校验采集来源、图片、拍摄时间和幂等标识。开始拜访和签退后回店补拍时核对到店范围。
 * captureSource 不是设备级密码学证明，照片是否真正包含门头仍需后续图像分析或主管抽检。
 */
@Service
public class SalesWorkEvidenceService {

    private static final Logger log = LoggerFactory.getLogger(SalesWorkEvidenceService.class);

    private final SalesWorkEvidenceRepository evidenceRepository;
    private final SalesWorkVisitRepository visitRepository;
    private final SalesWorkQueryRepository queryRepository;
    private final SalesWorkContextService contextService;
    private final SalesWorkVisitAssessmentService assessmentService;
    private final FileStorage fileStorage;
    private final SalesEvidenceProperties properties;
    private final AuditSink auditSink;
    private final Clock clock;

    public SalesWorkEvidenceService(
            SalesWorkEvidenceRepository evidenceRepository,
            SalesWorkVisitRepository visitRepository,
            SalesWorkQueryRepository queryRepository,
            SalesWorkContextService contextService,
            SalesWorkVisitAssessmentService assessmentService,
            FileStorage fileStorage,
            SalesEvidenceProperties properties,
            AuditSink auditSink,
            Clock clock) {
        this.evidenceRepository = evidenceRepository;
        this.visitRepository = visitRepository;
        this.queryRepository = queryRepository;
        this.contextService = contextService;
        this.assessmentService = assessmentService;
        this.fileStorage = fileStorage;
        this.properties = properties;
        this.auditSink = auditSink;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public VisitPhotoEvidenceView uploadStorefrontPhoto(
            UUID visitId, MultipartFile file, String clientEvidenceId, String captureSource,
            Instant capturedAt, BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters) {
        CallerIdentity caller = requireCaller("sales:evidence:own:write");
        String normalizedClientId = required(clientEvidenceId, "clientEvidenceId", 128);
        if (visitId == null || file == null || file.isEmpty()) throw invalid("门头照片不能为空");
        if (properties.getMaxPhotoBytes() <= 0 || file.getSize() > properties.getMaxPhotoBytes()) {
            throw invalid("门头照片超过大小限制 " + properties.getMaxPhotoBytes() + " 字节");
        }

        Instant receivedAt = clock.instant();
        SalesWorkContextService.SalesIdentity identity = contextService.resolveIdentity(caller, receivedAt);
        visitRepository.lockSalesProfile(caller.tenantId(), identity.profile().id());
        VisitSnapshot visit = visitRepository.findVisit(caller.tenantId(), identity.profile().id(), visitId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        if (!"CHECKED_IN".equals(visit.status()) && !"CHECKED_OUT".equals(visit.status()) && !"CANCELLED".equals(visit.status())) {
            throw new BusinessException(ErrorCode.SALES_VISIT_INVALID_STATE,
                    "当前拜访状态不允许拍摄门头照", List.of());
        }
        if ("FILE_IMPORT".equals(captureSource) && capturedAt!=null) throw invalid("相册导入不能声明现场拍摄时间");
        var policy = queryRepository.findVisitPolicy(caller.tenantId(), visit.visitPolicyVersionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_POLICY_NOT_FOUND));
        SalesCapturePolicyChecks.photo(policy,captureSource);
        BigDecimal distance = null;
        if (validLocation(longitude, latitude)) {
            VisitTargetSnapshot target = visitRepository.findTargetSnapshot(caller.tenantId(), visitId).orElse(null);
            if (target != null && target.longitude() != null && target.latitude() != null) {
                distance = BigDecimal.valueOf(distanceMeters(longitude, latitude, target.longitude(), target.latitude()));
            }
            if (accuracyMeters != null && (accuracyMeters.signum() < 0
                    || accuracyMeters.compareTo(new BigDecimal("999999.99")) > 0)) accuracyMeters = null;
        } else {
            longitude = null;
            latitude = null;
            accuracyMeters = null;
        }

        var photo = SalesPhotoFile.read(file, properties);
        byte[] bytes = photo.bytes();
        String mediaType = photo.mediaType();
        String hash = photo.sha256();
        var existing = evidenceRepository.findPhotoByClientEvidenceId(
                caller.tenantId(), visitId, normalizedClientId);
        if (existing.isPresent()) {
            PhotoEvidenceRow row = existing.get();
            if ("WITHDRAWN".equals(row.evidenceStatus())) throw invalid("照片已撤回");
            if (!Objects.equals(row.contentHash(), hash)) {
                throw invalid("clientEvidenceId已被不同照片内容使用");
            }
            return view(row);
        }

        if (!"FILE_IMPORT".equals(captureSource)) {
            validateCaptureTime(visit, capturedAt, receivedAt, captureSource, policy, distance, accuracyMeters);
        }
        UUID evidenceId = photoId(caller.tenantId(), visitId, normalizedClientId);
        String extension = "image/png".equals(mediaType) ? ".png" : ".jpg";
        String objectKey = caller.tenantId() + "/visits/" + visitId + "/photos/"
                + evidenceId + "-" + hash + extension;
        try {
            fileStorage.put(new FileMetadata(caller.tenantId().toString(), objectKey,
                    file.getOriginalFilename() == null ? objectKey : file.getOriginalFilename(),
                    mediaType, bytes.length, hash, OffsetDateTime.ofInstant(receivedAt, ZoneOffset.UTC)),
                    new ByteArrayInputStream(bytes));
        } catch (RuntimeException error) {
            throw storageFailure("门头照片存储失败", error);
        }
        try {
            evidenceRepository.insertStorefrontPhoto(evidenceId, caller.tenantId(), visitId,
                    normalizedClientId, objectKey, mediaType, bytes.length, hash, captureSource,
                    capturedAt, longitude, latitude, accuracyMeters, distance,
                    caller.userId(), receivedAt);
        } catch (DataIntegrityViolationException duplicate) {
            var concurrent = evidenceRepository.findPhotoByClientEvidenceId(
                    caller.tenantId(), visitId, normalizedClientId);
            if (concurrent.isPresent() && Objects.equals(concurrent.get().contentHash(), hash)) {
                return view(concurrent.get());
            }
            deleteUnreferencedObject(caller.tenantId(), objectKey);
            throw invalid("clientEvidenceId已被不同照片内容使用");
        }
        appendAudit(caller, visitId, evidenceId, bytes.length, distance);
        if ("CHECKED_OUT".equals(visit.status())) assessmentService.assess(caller, visitId);
        return evidenceRepository.findPhotoByClientEvidenceId(caller.tenantId(), visitId, normalizedClientId)
                .map(SalesWorkEvidenceService::view)
                .orElseThrow(() -> new IllegalStateException("门头照写入后不可见"));
    }

    private static UUID photoId(UUID tenant, UUID visit, String clientId) {
        return UUID.nameUUIDFromBytes((tenant + ":" + visit + ":photo:" + clientId).getBytes(StandardCharsets.UTF_8));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void withdrawPhoto(UUID visitId, String clientEvidenceId) {
        CallerIdentity caller = requireCaller("sales:evidence:own:write");
        String clientId = required(clientEvidenceId, "clientEvidenceId", 128);
        Instant now = clock.instant();
        UUID profile = contextService.resolveIdentity(caller, now).profile().id();
        visitRepository.lockSalesProfile(caller.tenantId(), profile);
        VisitSnapshot visit = visitRepository.findVisit(caller.tenantId(), profile, visitId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        var existing = evidenceRepository.findPhotoByClientEvidenceId(caller.tenantId(), visitId, clientId);
        if (existing.isPresent() && "WITHDRAWN".equals(existing.get().evidenceStatus())) return;
        if (visit.resultSubmittedAt() != null || !("CHECKED_IN".equals(visit.status()) || "CHECKED_OUT".equals(visit.status()))
                || "PERMISSION_LOST".equals(visit.finalReasonCode())) {
            throw new BusinessException(ErrorCode.SALES_VISIT_INVALID_STATE, "拜访已提交或结束，无法移除照片", List.of());
        }
        UUID id = photoId(caller.tenantId(), visitId, clientId);
        evidenceRepository.withdrawPhoto(id, caller.tenantId(), visitId, clientId, caller.userId(), now);
        auditSink.append(new AuditEvent(caller.tenantId().toString(), RequestContext.getRequestId(),
                caller.userId().toString(), "SALES_STOREFRONT_PHOTO_WITHDRAWN", "SALES_VISIT", visitId.toString(),
                Map.of("evidenceId", id.toString()), OffsetDateTime.ofInstant(now, ZoneOffset.UTC)));
    }

    public VisitEvidenceSummaryView evidence(UUID visitId) {
        CallerIdentity caller = requireCaller("sales:evidence:own:read");
        SalesWorkContextService.SalesIdentity identity = contextService.resolveIdentity(caller, clock.instant());
        VisitSnapshot visit = visitRepository.findVisit(caller.tenantId(), identity.profile().id(), visitId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_NOT_FOUND));
        var policy = queryRepository.findVisitPolicy(caller.tenantId(), visit.visitPolicyVersionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_VISIT_POLICY_NOT_FOUND));
        List<VisitPhotoEvidenceView> photos = evidenceRepository
                .findStorefrontPhotos(caller.tenantId(), visitId).stream()
                .map(SalesWorkEvidenceService::view)
                .toList();
        int required = Math.max(1, policy.requiredPhotoCount());
        long accepted = photos.stream()
                .filter(photo -> "TECHNICALLY_VERIFIED".equals(photo.evidenceStatus()))
                .count();
        return new VisitEvidenceSummaryView(visitId, required, photos.size(), accepted >= required, photos);
    }

    private static VisitPhotoEvidenceView view(PhotoEvidenceRow row) {
        return new VisitPhotoEvidenceView(row.id(), row.visitId(), row.clientEvidenceId(),
                row.evidenceRole(), row.captureSource(), row.capturedAt(), row.mediaType(),
                row.objectSizeBytes(), row.contentHash(), row.longitude(), row.latitude(),
                row.accuracyMeters(), row.distanceToTargetMeters(), row.evidenceStatus(),
                row.serverReceivedAt());
    }

    static void validateCaptureTime(VisitSnapshot visit, Instant capturedAt, Instant receivedAt,
                                    String source, VisitPolicy policy, BigDecimal distance, BigDecimal accuracy) {
        if (capturedAt == null || capturedAt.isBefore(visit.checkedInAt().minusSeconds(60))) {
            throw invalid("门头照拍摄时间早于本次拜访");
        }
        if (capturedAt.isAfter(receivedAt.plusSeconds(60))) throw invalid("门头照拍摄时间超出本次拜访范围");
        if (visit.checkedOutAt() == null || !capturedAt.isAfter(visit.checkedOutAt())) return;
        // Legacy photos already being taken at checkout have no location; allow their original grace period.
        if (distance==null && accuracy==null && !capturedAt.isAfter(visit.checkedOutAt().plusSeconds(60))) return;
        if (!"CHECKED_OUT".equals(visit.status()) || visit.resultSubmittedAt()!=null
                || visit.finalizedAt()!=null || !"APP_CAMERA".equals(source)) {
            throw invalid("当前拜访不能补拍门头照");
        }
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        if (!capturedAt.atZone(zone).toLocalDate().equals(visit.checkedInAt().atZone(zone).toLocalDate())) {
            throw invalid("仅限拜访当天补拍门头照");
        }
        if (distance==null || accuracy==null || accuracy.signum()<=0) throw invalid("补拍门头照需要获取当前位置");
        SalesCapturePolicyChecks.location(policy,accuracy);
        if (distance.compareTo(BigDecimal.valueOf(policy.checkInRadiusMeters()))>0) throw invalid("请回到门店范围内补拍门头照");
    }

    private static boolean validLocation(BigDecimal longitude, BigDecimal latitude) {
        return longitude != null && latitude != null
                && longitude.abs().compareTo(BigDecimal.valueOf(180)) <= 0
                && latitude.abs().compareTo(BigDecimal.valueOf(90)) <= 0;
    }

    private static double distanceMeters(
            BigDecimal longitude, BigDecimal latitude,
            BigDecimal targetLongitude, BigDecimal targetLatitude) {
        double lat1 = Math.toRadians(latitude.doubleValue());
        double lat2 = Math.toRadians(targetLatitude.doubleValue());
        double dLat = Math.toRadians(targetLatitude.subtract(latitude).doubleValue());
        double dLng = Math.toRadians(targetLongitude.subtract(longitude).doubleValue());
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1) * Math.cos(lat2)
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * 6_371_000 * Math.asin(Math.sqrt(a));
    }

    private CallerIdentity requireCaller(String permission) {
        CallerIdentity caller = SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission(permission);
        return caller;
    }

    private void appendAudit(
            CallerIdentity caller, UUID visitId, UUID evidenceId, long size, BigDecimal distance) {
        Map<String, String> details = new HashMap<>();
        details.put("evidenceId", evidenceId.toString());
        details.put("objectSizeBytes", Long.toString(size));
        if (distance != null) details.put("distanceMeters", Long.toString(Math.round(distance.doubleValue())));
        auditSink.append(new AuditEvent(caller.tenantId().toString(), RequestContext.getRequestId(),
                caller.userId().toString(), "SALES_STOREFRONT_PHOTO_UPLOADED", "SALES_VISIT",
                visitId.toString(), details,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
    }

    private static String required(String value, String field, int maxLength) {
        if (!StringUtils.hasText(value)) throw invalid(field + "不能为空");
        String normalized = value.trim();
        if (normalized.length() > maxLength) throw invalid(field + "长度不能超过" + maxLength);
        return normalized;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.SALES_EVIDENCE_INVALID, message, List.of());
    }

    private static BusinessException storageFailure(String message, RuntimeException cause) {
        BusinessException exception = new BusinessException(
                ErrorCode.SALES_EVIDENCE_STORAGE_FAILED, message, List.of());
        exception.initCause(cause);
        return exception;
    }

    private void deleteUnreferencedObject(UUID tenantId, String objectKey) {
        try {
            fileStorage.delete(tenantId.toString(), objectKey);
        } catch (RuntimeException cleanupError) {
            log.warn("并发照片证据清理失败 tenantId={} reason={}",
                    tenantId, cleanupError.getClass().getSimpleName());
        }
    }
}
