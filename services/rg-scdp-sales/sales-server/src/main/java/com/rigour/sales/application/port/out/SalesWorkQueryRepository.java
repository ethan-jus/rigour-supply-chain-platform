package com.rigour.sales.application.port.out;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Sales Work 阶段 1 查询端口；只读取本服务的身份、规则和CRM只读投影。 */
public interface SalesWorkQueryRepository {

    Optional<IdentityProjection> findIdentityProjection(UUID tenantId, UUID platformUserId, Instant at);

    Optional<SalesProfile> findActiveSalesProfile(UUID tenantId, UUID employeeId, Instant at);

    Optional<FieldPolicy> findActiveFieldPolicy(UUID tenantId, UUID salesProfileId, UUID cityOrgId, Instant at);

    Optional<FieldPolicy> findFieldPolicy(UUID tenantId, UUID fieldPolicyVersionId);

    Optional<VisitPolicy> findActiveVisitPolicy(UUID tenantId, UUID salesProfileId, UUID cityOrgId, Instant at);

    Optional<VisitPolicy> findVisitPolicy(UUID tenantId, UUID visitPolicyVersionId);

    Optional<StoreProjection> findStoreById(UUID tenantId, UUID storeId);

    boolean isStoreAssignedToProfile(UUID tenantId, UUID salesProfileId, UUID storeId, Instant at);

    boolean existsStore(UUID tenantId, UUID storeId);

    List<VisitTarget> findAssignedStoreTargets(UUID tenantId, UUID salesProfileId,
                                                String query, int limit, int offset, Instant at);

    long countAssignedStoreTargets(UUID tenantId, UUID salesProfileId, String query, Instant at);

    record IdentityProjection(UUID platformUserId, UUID employeeId, String status) {
    }

    record SalesProfile(UUID id, UUID employeeId, String salesNo, UUID cityOrgId, String status,
                        Long hrEmployeeId, String employeeCode) {
        public SalesProfile(UUID id, UUID employeeId, String salesNo, UUID cityOrgId, String status) {
            this(id, employeeId, salesNo, cityOrgId, status, null, null);
        }
    }

    record FieldPolicy(UUID id, String policyCode, String policyName, int versionNo,
                       String publishStatus, String timezoneId, LocalTime businessDayCutoff,
                       int standardWorkMinutes, int minimumWorkMinutes, boolean allowResume, boolean workHoursEnabled,
                       boolean allowAdjustment, Integer adjustmentDeadlineHours, boolean locationEnabled,
                       int locationIntervalMinutes, int locationSampleIntervalSeconds, int locationUploadIntervalSeconds,
                       BigDecimal minimumLocationAccuracyMeters,
                       int offlineUploadDeadlineMinutes, Instant effectiveFrom, boolean checkInPhotoRequired, boolean checkOutPhotoRequired) {
    }

    record VisitTarget(UUID projectionId, String targetType, UUID customerId, UUID storeId,
                       String customerName, String storeName, String storeAddress,
                       BigDecimal longitude, BigDecimal latitude, String storeStatus,
                       long sourceVersion, Instant sourceUpdatedAt) {
    }

    record VisitPolicy(UUID id, String policyCode, String policyName, int versionNo,
                       String publishStatus, boolean requireAssignedTarget, boolean allowProspectTarget,
                       int checkInRadiusMeters, int minimumDwellMinutes, int requiredPhotoCount,
                       boolean recordingEnabled, int minimumRecordingSeconds, int maximumClipGapSeconds,
                       com.rigour.sales.api.v1.model.SalesVisitPolicyModels.CaptureRules captureRules, boolean aiAsrEnabled) {
        public VisitPolicy(UUID id,String policyCode,String policyName,int versionNo,String publishStatus,
                boolean requireAssignedTarget,boolean allowProspectTarget,int checkInRadiusMeters,int minimumDwellMinutes,
                int requiredPhotoCount,boolean recordingEnabled,int minimumRecordingSeconds,int maximumClipGapSeconds,
                com.rigour.sales.api.v1.model.SalesVisitPolicyModels.CaptureRules captureRules) {
            this(id,policyCode,policyName,versionNo,publishStatus,requireAssignedTarget,allowProspectTarget,checkInRadiusMeters,
                minimumDwellMinutes,requiredPhotoCount,recordingEnabled,minimumRecordingSeconds,maximumClipGapSeconds,captureRules,false);
        }
        public VisitPolicy(UUID id,String policyCode,String policyName,int versionNo,String publishStatus,
                boolean requireAssignedTarget,boolean allowProspectTarget,int checkInRadiusMeters,int minimumDwellMinutes,
                int requiredPhotoCount,boolean recordingEnabled,int minimumRecordingSeconds,int maximumClipGapSeconds) {
            this(id,policyCode,policyName,versionNo,publishStatus,requireAssignedTarget,allowProspectTarget,checkInRadiusMeters,
                minimumDwellMinutes,requiredPhotoCount,recordingEnabled,minimumRecordingSeconds,maximumClipGapSeconds,null);
        }
    }

    record StoreProjection(UUID storeId, UUID customerId, String customerName, String storeName,
                           String storeAddress, BigDecimal longitude, BigDecimal latitude,
                           String storeStatus) {
    }
}
