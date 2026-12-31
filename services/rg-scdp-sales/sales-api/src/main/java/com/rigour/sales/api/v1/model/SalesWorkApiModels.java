package com.rigour.sales.api.v1.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Sales Work V1 H5作业契约模型；不暴露数据库记录和跨域内部字段。 */
public final class SalesWorkApiModels {

    private SalesWorkApiModels() {
    }

    public record AttendanceContextView(LocalDate businessDate, Instant captureUntil, Instant serverTime,
                                        boolean locationEnabled, int locationIntervalMinutes,
                                        int locationSampleIntervalSeconds, int locationUploadIntervalSeconds,
                                        BigDecimal minimumLocationAccuracyMeters,
                                        int offlineUploadDeadlineMinutes, boolean allowResume, WorkDayView workDay,
                                        boolean checkInPhotoRequired, boolean checkOutPhotoRequired) {}

    public record FieldPolicyView(
            UUID id, String policyCode, String policyName, int versionNo, String publishStatus,
            String timezoneId, LocalTime businessDayCutoff,
            int standardWorkMinutes, int minimumWorkMinutes, boolean allowResume, boolean workHoursEnabled,
            boolean allowAdjustment, Integer adjustmentDeadlineHours, boolean locationEnabled,
            int locationIntervalMinutes, int locationSampleIntervalSeconds, int locationUploadIntervalSeconds,
            BigDecimal minimumLocationAccuracyMeters,
            int offlineUploadDeadlineMinutes, Instant effectiveFrom) {
    }

    public record SalesContextView(
            UUID userId, UUID employeeId, UUID salesProfileId, String salesNo, UUID cityOrgId,
            String profileStatus, Set<String> permissions, FieldPolicyView fieldPolicy,
            String hrEmployeeId, String employeeCode) {
        public SalesContextView {
            permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        }
    }

    public record VisitTargetView(
            UUID projectionId, String targetType, UUID customerId, UUID storeId,
            String customerName, String storeName, String storeAddress,
            BigDecimal longitude, BigDecimal latitude, String storeStatus,
            long sourceVersion, Instant sourceUpdatedAt) {
    }

    public record VisitTargetPageView(List<VisitTargetView> items, int page, int pageSize, long total) {
        public VisitTargetPageView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record LocationEvidence(
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters, String source) {
    }

    public record CheckInCommand(
            String idempotencyKey, String clientInstanceId, Instant clientOccurredAt,
            LocationEvidence location, String deviceIdHash, String networkType,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean confirmedTrack) {
        public CheckInCommand(String key, String client, Instant at, LocationEvidence location, String device, String network) {
            this(key, client, at, location, device, network, null);
        }
    }

    public record LocationPointCommand(
            String deviceEventId, BigDecimal longitude, BigDecimal latitude,
            BigDecimal accuracyMeters, Instant clientOccurredAt, String source,
            BigDecimal rawLongitude, BigDecimal rawLatitude, String rawCoordinateSystem,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> routePath) {
        public LocationPointCommand {
            routePath = routePath == null ? List.of() : List.copyOf(routePath);
        }
        public LocationPointCommand(String deviceEventId, BigDecimal longitude, BigDecimal latitude,
                BigDecimal accuracyMeters, Instant clientOccurredAt, String source, BigDecimal rawLongitude,
                BigDecimal rawLatitude, String rawCoordinateSystem) {
            this(deviceEventId, longitude, latitude, accuracyMeters, clientOccurredAt, source,
                    rawLongitude, rawLatitude, rawCoordinateSystem, List.of());
        }
        public LocationPointCommand(String deviceEventId, BigDecimal longitude, BigDecimal latitude,
                BigDecimal accuracyMeters, Instant clientOccurredAt, String source) {
            this(deviceEventId, longitude, latitude, accuracyMeters, clientOccurredAt, source, null, null, null);
        }
    }

    public record LocationBatchCommand(String idempotencyKey, List<LocationPointCommand> points, UUID locationSessionId) {
        public LocationBatchCommand {
            points = points == null ? List.of() : List.copyOf(points);
        }
    }

    public record ResumeWorkCommand(String idempotencyKey, String clientInstanceId,
            Instant clientOccurredAt, LocationEvidence location, String deviceIdHash,
            String networkType, String reason, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean confirmedTrack) {
        public ResumeWorkCommand(String key, String client, Instant at, LocationEvidence location, String device,
                String network, String reason) {
            this(key, client, at, location, device, network, reason, null);
        }
    }

    public record WorkPeriodView(Instant startedAt, Instant endedAt, String reason) {}

    public record CheckOutCommand(
            String idempotencyKey, Instant clientOccurredAt, LocationEvidence location,
            String deviceIdHash, String networkType, @JsonInclude(JsonInclude.Include.NON_NULL) String clientInstanceId) {
        public CheckOutCommand(String key, Instant at, LocationEvidence location, String device, String network) {
            this(key, at, location, device, network, null);
        }
    }

    public record InterruptionCommand(
            String idempotencyKey, String interruptionType, Instant startedAt,
            Instant endedAt, Integer durationSeconds, String clientDetail, UUID locationSessionId, String episodeId) {
        public InterruptionCommand(String key, String type, Instant start, Instant end, Integer duration, String detail) {
            this(key, type, start, end, duration, detail, null, null);
        }
    }

    /** captureId 为 Sales 采集编号。CRM 拜访、门店编号按字符串返回，旧版非 CRM 拜访无 visitId。 */
    public record UnfinishedVisitView(
            UUID captureId, String visitId, String storeId, String storeName,
            Instant checkedInAt, Instant checkedOutAt, String status, boolean resultSubmitted) {
    }

    public record WorkDayView(
            UUID id, UUID employeeId, UUID salesProfileId, LocalDate businessDate,
            String timezoneId, UUID fieldPolicyVersionId, String status,
            Instant checkedInAt, Instant checkedOutAt, UUID locationSessionId,
            int locationPointCount, int interruptionCount, int verifiedWorkMinutes,
            String evidenceQuality, String hrEmployeeId, List<WorkPeriodView> workPeriods, int totalWorkMinutes, boolean adjustmentAllowed, Instant adjustmentDeadline,
            boolean confirmedTrack) {
    }

    /** 月历中的单日事实；scheduleStatus=UNKNOWN时不得据此推断休息或旷工。 */
    public record AttendanceMonthDayView(
            LocalDate businessDate, UUID workDayId, String scheduleStatus, String attendanceStatus,
            Instant checkedInAt, Instant checkedOutAt, int verifiedWorkMinutes,
            Integer minimumWorkMinutes, String evidenceQuality) {
    }

    public record AttendanceMonthView(
            String month, LocalDate today, List<AttendanceMonthDayView> days) {
        public AttendanceMonthView {
            days = days == null ? List.of() : List.copyOf(days);
        }
    }

    public record LocationBatchResult(
            UUID workDayId, int acceptedCount, int duplicateCount, int rejectedCount,
            Instant lastReceivedAt) {
    }

    public record NearbyStoreView(
            String poiId, String name, String address, String type, String typeCode,
            BigDecimal longitude, BigDecimal latitude, BigDecimal distanceMeters,
            UUID storeId, boolean alreadyInMyStores, String source) {
    }

    public record NearbyStorePageView(List<NearbyStoreView> items, int page, int pageSize, long total) {
        public NearbyStorePageView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /** 主管计划在销售本人侧的只读视图；临时拜访不生成计划记录。 */
    public record VisitPlanView(
            UUID planId, LocalDate plannedDate, String targetType,
            UUID customerId, UUID storeId, String customerName, String storeName,
            String storeAddress, BigDecimal longitude, BigDecimal latitude,
            String objective, String status, UUID visitId, long version, String crmStoreId, String actionCode) {
    }

    public record VisitPlanListView(LocalDate date, List<VisitPlanView> items) {
        public VisitPlanListView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /** pendingCount 是待办总数，pendingVisitCount 是其中需要到店的计划数。 */
    public record VisitPlanSummaryView(LocalDate date, long pendingCount, long pendingVisitCount) {}

    public record PoiTargetCommand(
            String poiId, String name, String address,
            BigDecimal longitude, BigDecimal latitude, BigDecimal distanceMeters) {
    }

    public record CreateVisitCommand(
            String idempotencyKey, UUID workDayId, UUID visitPlanId, String targetType, UUID storeId,
            PoiTargetCommand poi, LocationEvidence location,
            Instant clientOccurredAt, String deviceEventId) {
    }

    public record CheckOutVisitCommand(
            String idempotencyKey, Instant clientOccurredAt, LocationEvidence location,
            String deviceEventId) {
    }

    public record AutoDepartureContext(boolean enabled, String status, int radiusMeters,
            Integer maximumLocationAccuracyMeters, BigDecimal longitude, BigDecimal latitude) {}

    public record VisitTargetSnapshotView(
            String targetType, UUID customerId, UUID storeId, String customerName,
            String storeName, String storeAddress, BigDecimal longitude, BigDecimal latitude,
            UUID assignedSalesProfileId) {
    }

    public record VisitCheckpointView(
            UUID id, String checkpointType, String deviceEventId,
            Instant clientOccurredAt, Instant serverReceivedAt,
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters,
            BigDecimal distanceToTargetMeters, String evidenceStatus) {
    }

    public record VisitView(
            UUID id, UUID workDayId, UUID salesProfileId, String targetType,
            UUID customerId, UUID storeId, String status,
            Instant checkedInAt, Instant checkedOutAt, UUID visitPolicyVersionId,
            VisitTargetSnapshotView targetSnapshot, List<VisitCheckpointView> checkpoints,
            Instant createdAt, String contactOutcome, String kpName, String kpPhone, String intentionLevel,
            String resultNote, Instant resultSubmittedAt, String visitType, String reviewStatus, String endReason) {
        public VisitView {
            checkpoints = checkpoints == null ? List.of() : List.copyOf(checkpoints);
        }
    }

    /** 拜访结果采集：实际接触时填写KP资料；关门、KP不在等未接触场景必须填写现场说明。 */
    public record VisitResultCommand(
            String contactOutcome, String kpName, String kpPhone, String intentionLevel, String resultNote,
            com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft fieldwork) {
        public VisitResultCommand(String contactOutcome,String kpName,String kpPhone,String intentionLevel,String resultNote){this(contactOutcome,kpName,kpPhone,intentionLevel,resultNote,null);}
    }

    public record CompleteVisitCommand(VisitResultCommand result, CheckOutVisitCommand checkout, Instant offlineEndedAt) {
        public CompleteVisitCommand(VisitResultCommand result,CheckOutVisitCommand checkout) { this(result,checkout,null); }
    }
    public record CancelVisitCommand(String reason, LocationEvidence location, Instant locationAt) {
        public CancelVisitCommand(String reason) { this(reason, null, null); }
    }

    public record RecordingClipView(
            UUID clipId, UUID sessionId, String clientClipId, int clipIndex, long objectSizeBytes,
            Long clientDurationMs, String uploadStatus, Instant createdAt, Long durationMs, boolean durationEstimated,
            String verifyStatus, Long verifiedDurationMs, Long silentDurationMs) {
    }

    /** 短录音只登记审计元数据，不保存音频字节，也不计入有效录音时长。 */
    public record DiscardRecordingClipCommand(
            String clientClipId, Long durationMs, Instant recordedFrom, Instant recordedTo,
            String reason) {
    }

    public record DiscardRecordingClipView(
            String clientClipId, Long durationMs, String disposition, Instant recordedAt) {
    }

    public record RecordingSessionView(
            UUID sessionId, UUID visitId, String status, String evidenceStatus, int clipCount,
            long uploadedTotalDurationMs, long verifiedTotalDurationMs,
            boolean recordingEnabled, int minimumRecordingSeconds, int minimumClipSeconds,
            List<RecordingClipView> clips, boolean duplicateAudioDetected, RecordingSilence silence, RecordingVoiceActivity voiceActivity, Boolean voiceActivityEnabled) {
        public RecordingSessionView {
            clips = clips == null ? List.of() : List.copyOf(clips);
        }
        @com.fasterxml.jackson.annotation.JsonProperty("recordingDurationMs")
        public Long recordingDurationMs() {
            return clips.stream().anyMatch(RecordingClipView::durationEstimated) ? null
                    : clips.stream().mapToLong(RecordingClipView::durationMs).sum();
        }
    }

    /** 现场门头照的技术证据；图片内容语义仍由后续AI或主管复核，不由客户端自证。 */
    public record VisitPhotoEvidenceView(
            UUID evidenceId, UUID visitId, String clientEvidenceId,
            String evidenceRole, String captureSource, Instant capturedAt,
            String mediaType, long objectSizeBytes, String contentHash,
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters,
            BigDecimal distanceToTargetMeters, String evidenceStatus, Instant serverReceivedAt) {
    }

    public record VisitEvidenceSummaryView(
            UUID visitId, int requiredStorefrontPhotoCount, int storefrontPhotoCount,
            boolean storefrontPhotoSatisfied, List<VisitPhotoEvidenceView> photos) {
        public VisitEvidenceSummaryView {
            photos = photos == null ? List.of() : List.copyOf(photos);
        }
    }

    public record VisitPageView(List<VisitView> items, int page, int pageSize, long total) {
        public VisitPageView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /** 销售本人某一日期区间的执行摘要；有效拜访只统计已经完成最终复核的事实。 */
    public record VisitActivitySummaryView(
            LocalDate from, LocalDate to, long totalVisitCount, long completedVisitCount,
            long inProgressVisitCount, long effectiveVisitCount, long pendingReviewVisitCount,
            long firstVisitCount, long revisitCount, long uniqueStoreCount,
            long assignedStoreCount) {
    }

    /** 当日轨迹定位点；按服务端接收时间升序。 */
    public record TrackPointView(
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters,
            Instant clientOccurredAt, Instant serverReceivedAt, String source, String qualityStatus) {
    }

    /** 签到/签退等 Punch 打点；位置为打卡时实时定位证据。 */
    public record TrackPunchView(
            String eventType, Instant clientOccurredAt, Instant serverReceivedAt,
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters, String evidenceStatus, String resumeReason,
            UUID punchId, Boolean photoRequired, boolean hasPhoto) {
    }

    /** 轨迹地图上的拜访节点；门店位置来自拜访发生时快照。 */
    public record TrackVisitView(
            UUID visitId, int sequence, UUID storeId, String storeName,
            BigDecimal longitude, BigDecimal latitude, String status,
            Instant checkedInAt, Instant checkedOutAt, int dwellMinutes,
            String visitType, String reviewStatus, String storeAddress, String endReason, List<TrackVisitAction> actions) {
    }

    /** Checkpoint coordinates are recorded in the same GCJ02 frame as the immutable target. */
    public record TrackVisitAction(String type, Instant occurredAt, Instant receivedAt,
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters, BigDecimal distanceMeters) {
    }

    /** 到站行程；管理端首段从工作日签到开始（fromSequence 为 0，fromVisitId 为空）。轨迹距离与相邻门店快照的直线距离独立返回，首段无门店直线距离。 */
    public record TrackTravelSegmentView(
            UUID fromVisitId, UUID toVisitId, int fromSequence, int toSequence,
            String fromStoreName, String toStoreName, int distanceMeters,
            int durationMinutes, String distanceSource, Integer straightDistanceMeters) {
    }

    public record TrackLegView(int distanceMeters, List<TrackPointView> points, boolean confirmed) {
        public TrackLegView { points = List.copyOf(points); }
        public TrackLegView(int distanceMeters, List<TrackPointView> points) { this(distanceMeters, points, false); }
    }
    /** Display-only connections across unconfirmed samples; never included in mileage. */
    public record TrackReferenceView(List<TrackPointView> points) {
        public TrackReferenceView { points = List.copyOf(points); }
    }
    public record TrackGapView(Instant from, Instant to, String reason) {}

    public record TrackHeartbeat(Instant observedAt, Instant receivedAt, Instant sampledAt, Integer pendingPoints) {}

    public record WorkDayTrackView(
            UUID workDayId, LocalDate businessDate, String status,
            int totalDistanceMeters, int trackedDurationMinutes,
            List<TrackPointView> points, List<TrackPunchView> punches,
            List<TrackVisitView> visits, List<TrackTravelSegmentView> segments,
            boolean distanceAvailable, int rejectedPointCount,
            List<TrackLegView> legs, List<TrackGapView> gaps, boolean confirmedTrack, List<TrackReferenceView> references,
            Instant lastReportAt, boolean reportOverdue, List<TrackVisitView> cancelledVisits, TrackHeartbeat heartbeat, boolean heartbeatOverdue) {
        public WorkDayTrackView(UUID workDayId, LocalDate businessDate, String status,
                int totalDistanceMeters, int trackedDurationMinutes, List<TrackPointView> points,
                List<TrackPunchView> punches, List<TrackVisitView> visits, List<TrackTravelSegmentView> segments) {
            this(workDayId, businessDate, status, totalDistanceMeters, trackedDurationMinutes,
                    points, punches, visits, segments, false, 0, List.of(), List.of(), false, List.of(), null, false, List.of(), null, false);
        }
        public WorkDayTrackView {
            cancelledVisits = cancelledVisits == null ? List.of() : List.copyOf(cancelledVisits);
            points = points == null ? List.of() : List.copyOf(points);
            punches = punches == null ? List.of() : List.copyOf(punches);
            visits = visits == null ? List.of() : List.copyOf(visits);
            segments = segments == null ? List.of() : List.copyOf(segments);
            legs = legs == null ? List.of() : List.copyOf(legs);
            gaps = gaps == null ? List.of() : List.copyOf(gaps);
            references = references == null ? List.of() : List.copyOf(references);
        }
    }
}
