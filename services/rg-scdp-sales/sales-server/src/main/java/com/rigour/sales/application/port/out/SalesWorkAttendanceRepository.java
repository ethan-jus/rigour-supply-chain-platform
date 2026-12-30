package com.rigour.sales.application.port.out;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.UnfinishedVisitView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackHeartbeat;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 阶段 2 外勤事实持久化端口；只操作 Sales Work 自有 Schema。 */
public interface SalesWorkAttendanceRepository {

    record ExpiryCandidate(UUID tenantId, UUID salesProfileId, UUID workDayId, Instant cutoff) {}
    List<ExpiryCandidate> findExpiredWorkDays(Instant now);
    List<ExpiryCandidate> findExpiredWorkDays(Instant now, UUID tenantId, UUID salesProfileId);
    int expireWorkDay(UUID tenantId, UUID workDayId, Instant cutoff);

    Optional<WorkDaySnapshot> findWorkDay(UUID tenantId, UUID salesProfileId, UUID workDayId);

    Optional<WorkDaySnapshot> findWorkDay(
            UUID tenantId, UUID salesProfileId, LocalDate businessDate);

    List<UnfinishedVisitView> findUnfinishedVisits(UUID tenantId, UUID salesProfileId, UUID workDayId);

    List<WorkDaySnapshot> findWorkDays(
            UUID tenantId, UUID salesProfileId, LocalDate from, LocalDate to);

    void insertWorkDay(
            UUID id,
            UUID tenantId,
            UUID employeeId,
            UUID salesProfileId,
            LocalDate businessDate,
            String timezoneId,
            UUID fieldPolicyVersionId,
            Instant checkedInAt);

    void insertPunchEvent(
            UUID id,
            UUID tenantId,
            UUID workDayId,
            String eventType,
            String deviceEventId,
            Instant clientOccurredAt,
            Instant serverReceivedAt,
            BigDecimal longitude,
            BigDecimal latitude,
            BigDecimal accuracyMeters,
            String deviceIdHash,
            String networkType,
            UUID policyVersionId, boolean photoRequired, PunchPhotoObject photo);

    record PunchPhotoObject(String objectKey, String mediaType, String sha256) {}
    Optional<PunchPhotoObject> findPunchPhoto(UUID tenantId, UUID profileId, UUID punchId);

    void setResumeReason(UUID tenantId, UUID workDayId, String deviceEventId, String reason);

    void insertLocationSession(
            UUID id, UUID tenantId, UUID workDayId, Instant startedAt, int expectedIntervalMinutes, boolean confirmedTrack);

    record LocationSessionSnapshot(UUID id, Instant startedAt, Instant endedAt, String status, boolean confirmedTrack) {}
    Optional<LocationSessionSnapshot> findLocationSession(UUID tenantId, UUID workDayId, UUID sessionId);

    List<String> findExistingLocationEventIds(UUID tenantId, List<String> deviceEventIds);

    record NewLocationPoint(UUID id, String deviceEventId, BigDecimal longitude, BigDecimal latitude,
                            BigDecimal accuracyMeters, Instant clientOccurredAt, String source, String qualityStatus,
                            BigDecimal rawLongitude, BigDecimal rawLatitude, String rawCoordinateSystem,
                            List<String> routePath) {}

    void insertLocationPoints(UUID tenantId, UUID locationSessionId, UUID workDayId, Instant receivedAt,
                              List<NewLocationPoint> points);

    int incrementLocationPointCount(
            UUID tenantId, UUID workDayId, UUID locationSessionId, int amount);

    void insertInterruption(
            UUID id,
            UUID tenantId,
            UUID workDayId,
            String interruptionType,
            Instant startedAt,
            Instant endedAt,
            Integer durationSeconds,
            String clientDetail);

    void savePermissionInterruption(UUID id, UUID tenant, UUID day, UUID session, String type,
                                    Instant observed, Instant recovered, Instant received);
    List<UUID> recoverOpenInterruptions(UUID tenant, UUID session, List<String> types, Instant recovered);
    boolean hasOpenPermissionInterruption(UUID tenant, UUID profile);

    int incrementInterruptionCount(UUID tenantId, UUID workDayId, UUID locationSessionId);

    int finishWorkDay(UUID tenantId, UUID workDayId, Instant checkedOutAt, int verifiedWorkMinutes);

    /** 填写原因后同一业务日恢复作业：仅允许 FINISHED 重开为 ACTIVE，保留累计时长与历史 Punch。 */
    int reopenWorkDay(UUID tenantId, UUID workDayId);

    /** 下一个日结版本号；重新签退时版本递增，不改写已发出的日结事实。 */
    int nextSummaryVersion(UUID tenantId, UUID workDayId);

    int closeLocationSession(
            UUID tenantId, UUID workDayId, UUID locationSessionId, Instant endedAt);

    void insertWorkDaySummary(
            UUID id,
            UUID tenantId,
            UUID workDayId,
            Instant checkInAt,
            Instant checkOutAt,
            int verifiedWorkMinutes,
            int locationPointCount,
            int interruptionCount,
            String evidenceQuality,
            Instant finalizedAt,
            int summaryVersion);

    Optional<TrackHeartbeat> latestTrackHeartbeat(
            UUID tenantId, UUID dayId, UUID profileId, UUID sessionId);
    List<LocationPointRow> findLocationPoints(UUID tenantId, UUID workDayId);

    List<PunchEventRow> findPunchEvents(UUID tenantId, UUID workDayId);

    int incrementWorkDayVersion(UUID tenantId, UUID workDayId);

    record WorkDaySnapshot(
            UUID id,
            UUID employeeId,
            UUID salesProfileId,
            LocalDate businessDate,
            String timezoneId,
            UUID fieldPolicyVersionId,
            String status,
            Instant checkedInAt,
            Instant checkedOutAt,
            UUID locationSessionId,
            int locationPointCount,
            int interruptionCount,
            int verifiedWorkMinutes,
            String evidenceQuality, Long hrEmployeeId) {
        public WorkDaySnapshot(UUID id, UUID employeeId, UUID salesProfileId, LocalDate businessDate,
                String timezoneId, UUID fieldPolicyVersionId, String status, Instant checkedInAt,
                Instant checkedOutAt, UUID locationSessionId, int locationPointCount,
                int interruptionCount, int verifiedWorkMinutes, String evidenceQuality) {
            this(id, employeeId, salesProfileId, businessDate, timezoneId, fieldPolicyVersionId, status,
                    checkedInAt, checkedOutAt, locationSessionId, locationPointCount, interruptionCount,
                    verifiedWorkMinutes, evidenceQuality, null);
        }
    }

    record LocationPointRow(
            BigDecimal longitude,
            BigDecimal latitude,
            BigDecimal accuracyMeters,
            Instant clientOccurredAt,
            Instant serverReceivedAt,
            String source,
            String qualityStatus, UUID sessionId, boolean confirmedTrack, String deviceEventId, List<String> routePath,
            BigDecimal rawLongitude, BigDecimal rawLatitude) {
        public LocationPointRow(BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters,
                Instant clientOccurredAt, Instant serverReceivedAt, String source, String qualityStatus, UUID sessionId) {
            this(longitude, latitude, accuracyMeters, clientOccurredAt, serverReceivedAt, source, qualityStatus,
                    sessionId, false, null, List.of(), null, null);
        }
        public LocationPointRow(BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters,
                Instant clientOccurredAt, Instant serverReceivedAt, String source, String qualityStatus) {
            this(longitude, latitude, accuracyMeters, clientOccurredAt, serverReceivedAt, source, qualityStatus, null);
        }
    }

    record PunchEventRow(
            String eventType,
            Instant clientOccurredAt,
            Instant serverReceivedAt,
            BigDecimal longitude,
            BigDecimal latitude,
            BigDecimal accuracyMeters,
            String evidenceStatus, String resumeReason, UUID punchId, Boolean photoRequired, boolean hasPhoto) {}
}
