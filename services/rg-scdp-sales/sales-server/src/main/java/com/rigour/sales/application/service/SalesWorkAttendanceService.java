package com.rigour.sales.application.service;

import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.UnfinishedVisitView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.AttendanceMonthDayView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.AttendanceMonthView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.CheckInCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.ResumeWorkCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkPeriodView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.CheckOutCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.InterruptionCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationBatchCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationBatchResult;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationEvidence;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationPointCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPointView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackTravelSegmentView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackVisitView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkDayTrackView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkDayView;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository.NewLocationPoint;
import com.rigour.sales.application.port.out.AmapPoiClient;
import com.rigour.sales.application.port.out.AmapPoiException;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository.WorkDaySnapshot;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository.FieldPolicy;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitSnapshot;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitTargetSnapshot;
import com.rigour.sales.infrastructure.persistence.JdbcSalesIdempotencyStore;
import com.rigour.sales.infrastructure.persistence.JdbcSalesIdempotencyStore.Reservation;
import com.rigour.sales.infrastructure.persistence.JdbcSalesIdempotencyStore.Status;
import com.rigour.shared.audit.AuditEvent;
import com.rigour.shared.audit.AuditSink;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.core.api.ApiErrorDetail;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.time.WorkbenchHistory;
import com.rigour.shared.outbox.OutboxMessage;
import com.rigour.shared.outbox.OutboxStore;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.web.multipart.MultipartFile;
import java.util.UUID;

/** 阶段 2 外勤考勤用例；以 Sales Work 事实、规则版本和事务边界为准。 */
@Service
public class SalesWorkAttendanceService {

    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(48);
    private static final int MAX_LOCATION_POINTS = 100;

    private final SalesWorkContextService contextService;
    private final SalesWorkAttendanceRepository repository;
    private final SalesWorkVisitRepository visitRepository;
    private final JdbcSalesIdempotencyStore idempotencyStore;
    private final OutboxStore outboxStore;
    private final AuditSink auditSink;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SalesFieldworkService fieldwork;
    private final SalesWorkDayExpiryWorker expiry;
    private final AmapPoiClient maps;
    private final SalesPunchPhotos photos;
    private final WorkbenchAdmission admission;
    private final com.rigour.sales.application.port.out.SalesFieldworkReviewRepository cases;
    @org.springframework.beans.factory.annotation.Autowired private SalesWorkVisitService automaticDeparture;

    public SalesWorkAttendanceService(
            SalesWorkContextService contextService,
            SalesWorkAttendanceRepository repository,
            SalesWorkVisitRepository visitRepository,
            JdbcSalesIdempotencyStore idempotencyStore,
            OutboxStore outboxStore,
            AuditSink auditSink,
            ObjectMapper objectMapper,
            Clock clock, SalesFieldworkService fieldwork, SalesWorkDayExpiryWorker expiry, AmapPoiClient maps,
            WorkbenchAdmission admission, com.rigour.sales.application.port.out.SalesFieldworkReviewRepository cases, SalesPunchPhotos photos) {
        this.photos = photos;
        this.admission = admission;
        this.cases = cases;
        this.contextService = contextService;
        this.repository = repository;
        this.visitRepository = visitRepository;
        this.idempotencyStore = idempotencyStore;
        this.outboxStore = outboxStore;
        this.auditSink = auditSink;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.fieldwork = fieldwork; this.expiry = expiry;
        this.maps = maps;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView checkIn(CheckInCommand command) {
        return checkIn(command, null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView checkIn(CheckInCommand command, MultipartFile file) {
        CallerIdentity caller = requireCaller("sales:work-day:write");
        validateCheckInCommand(command);
        Instant receivedAt = clock.instant();
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, receivedAt);
        expiry.expireOwn(caller.tenantId(), identity.profile().id());
        FieldPolicy policy =
                contextService.resolvePolicy(caller.tenantId(), identity.profile(), receivedAt);
        String key = key(command.idempotencyKey());
        var photo = photos.read(file);
        Reservation reservation = reserve(caller, "CHECK_IN", key, photo == null ? command : List.of(command, "initial", photo.sha256()));
        if (reservation.status() == Status.COMPLETED)
            return replayWorkDay(caller, identity.profile().id(), reservation);
        throwIfNotReserved(reservation);
        validatePunchLocation(command.location(), policy);
        admission.checkAction(caller.tenantId(), identity.profile());

        LocalDate businessDate = businessDate(receivedAt, policy);
        var existing =
                repository.findWorkDay(caller.tenantId(), identity.profile().id(), businessDate);
        if (existing.isPresent()) {
            if ("ACTIVE".equals(existing.get().status())) {
                throw new BusinessException(ErrorCode.SALES_WORK_DAY_ALREADY_ACTIVE);
            }
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE, "当天已签退，请填写原因后恢复作业", List.of());
        }

        UUID workDayId = UUID.randomUUID();
        UUID sessionId = policy.locationEnabled() ? UUID.randomUUID() : null;
        try {
            repository.insertWorkDay(
                    workDayId,
                    caller.tenantId(),
                    identity.projection().employeeId(),
                    identity.profile().id(),
                    businessDate,
                    policy.timezoneId(),
                    policy.id(),
                    receivedAt);
            UUID punchId = UUID.randomUUID();
            validatePunchPhoto(photo, policy.checkInPhotoRequired(), command.clientOccurredAt(), receivedAt, businessDate, policy);
            repository.insertPunchEvent(
                    punchId,
                    caller.tenantId(),
                    workDayId,
                    "CHECK_IN",
                    deviceEventKey("check-in", key),
                    command.clientOccurredAt(),
                    receivedAt,
                    longitude(command.location()),
                    latitude(command.location()),
                    accuracy(command.location()),
                    WorkbenchInstallation.punchHash(command.clientInstanceId(), bounded(command.deviceIdHash(), 128)),
                    bounded(command.networkType(), 32),
                    policy.id(), policy.checkInPhotoRequired(),
                    photos.save(caller.tenantId(), punchId, photo, receivedAt));
            if (sessionId != null) {
                repository.insertLocationSession(
                        sessionId,
                        caller.tenantId(),
                        workDayId,
                        receivedAt,
                        policy.locationIntervalMinutes(), Boolean.TRUE.equals(command.confirmedTrack()));
            }
        } catch (DataIntegrityViolationException duplicate) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_ALREADY_ACTIVE);
        }

        appendOutbox(
                caller,
                workDayId,
                "SalesWorkDayCheckedIn",
                Map.of(
                        "workDayId", workDayId.toString(),
                        identity.profile().hrEmployeeId() == null ? "employeeId" : "hrEmployeeId", identity.employeeReference(),
                        "salesProfileId", identity.profile().id().toString(),
                        "businessDate", businessDate.toString(),
                        "fieldPolicyVersionId", policy.id().toString(),
                        "checkedInAt", receivedAt.toString()));
        appendAudit(
                caller,
                "SALES_WORK_DAY_CHECK_IN",
                workDayId,
                Map.of(
                        "businessDate",
                        businessDate.toString(),
                        "fieldPolicyVersionId",
                        policy.id().toString()));
        complete(caller, "CHECK_IN", key, workDayId.toString());
        return view(
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), workDayId)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND)));
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public LocationBatchResult uploadLocationPoints(UUID workDayId, LocationBatchCommand command) {
        CallerIdentity caller = requireCaller("sales:location:write");
        validateLocationBatchCommand(workDayId, command);
        Instant receivedAt = clock.instant();
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, receivedAt);
        WorkDaySnapshot workDay =
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), workDayId)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        FieldPolicy policy =
                contextService.resolvePolicyVersion(
                        caller.tenantId(), workDay.fieldPolicyVersionId());
        if (!policy.locationEnabled() || workDay.locationSessionId() == null) {
            throw new BusinessException(
                    ErrorCode.SALES_LOCATION_INVALID, "当前工作日未启用定位会话", List.of());
        }

        String key = key(command.idempotencyKey());
        Reservation reservation = reserve(caller, "LOCATION_BATCH", key, command);
        if (reservation.status() == Status.COMPLETED) return replayLocationBatch(reservation);
        throwIfNotReserved(reservation);
        UUID sessionId = command.locationSessionId();
        if (sessionId == null) throw badRequest("定位会话不能为空");
        var capture = repository.findLocationSession(caller.tenantId(), workDay.id(), sessionId)
                .orElseThrow(() -> badRequest("定位会话不属于本次作业"));
        Instant cutoff = workDay.businessDate().plusDays(1).atTime(policy.businessDayCutoff())
                .atZone(ZoneId.of(policy.timezoneId())).toInstant();
        Instant end = capture.endedAt() == null ? receivedAt : capture.endedAt();
        if (end.isAfter(cutoff)) end = cutoff;
        if ((capture.endedAt() != null || !receivedAt.isBefore(cutoff))
                && receivedAt.isAfter(end.plusSeconds(policy.offlineUploadDeadlineMinutes() * 60L)))
            throw badRequest("已超过原定位会话补传期限");
        for (var point : command.points()) {
            if (point.clientOccurredAt() == null || point.clientOccurredAt().isBefore(capture.startedAt().minusSeconds(60))
                    || point.clientOccurredAt().isAfter(end.plusSeconds(60)) || !point.clientOccurredAt().isBefore(cutoff))
                throw badRequest("定位点不在原作业时段内");
            if (!capture.confirmedTrack() && !point.routePath().isEmpty())
                throw badRequest("原定位会话未启用确认轨迹");
        }

        List<LocationPointCommand> uniquePoints = uniquePoints(command.points());
        Set<String> existingIds =
                new HashSet<>(
                        repository.findExistingLocationEventIds(
                                caller.tenantId(),
                                uniquePoints.stream()
                                        .map(LocationPointCommand::deviceEventId)
                                        .toList()));
        var pending = uniquePoints.stream().filter(point -> !existingIds.contains(point.deviceEventId())).toList();
        int acceptedCount = pending.size();
        int duplicateCount = command.points().size() - acceptedCount;
        if (acceptedCount > 0) {
            var converted = convertTrackCoordinates(pending).iterator();
            var inserts = new ArrayList<NewLocationPoint>(acceptedCount);
            for (var point : pending) {
                var position = point.longitude() == null ? converted.next()
                        : new AmapPoiClient.Coordinates(point.longitude(), point.latitude(), "GCJ02");
                inserts.add(new NewLocationPoint(UUID.randomUUID(), point.deviceEventId(), position.longitude(),
                        position.latitude(), point.accuracyMeters(), point.clientOccurredAt(),
                        normalizeSource(point.source()), qualityStatus(point.accuracyMeters(), policy),
                        point.rawLongitude(), point.rawLatitude(), point.rawCoordinateSystem(), point.routePath()));
            }
            repository.insertLocationPoints(caller.tenantId(), sessionId, workDay.id(), receivedAt, inserts);
            if (repository.incrementLocationPointCount(
                            caller.tenantId(),
                            workDay.id(),
                            sessionId,
                            acceptedCount)
                    != 1) {
                throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
            }
            inserts.stream()
                    .filter(item -> "ACCEPTED".equals(item.qualityStatus()))
                    .map(NewLocationPoint::clientOccurredAt)
                    .max(Instant::compareTo)
                    .ifPresent(latestAcceptedAt -> recoverSessionInterruptions(
                            caller.tenantId(), sessionId,
                            List.of("LOCATION_SERVICE_DISABLED", "LOCATION_PERMISSION_REVOKED", "LOCATION_NOT_AUTHORIZED"),
                            latestAcceptedAt, receivedAt));
            repository.incrementWorkDayVersion(caller.tenantId(), workDay.id());
            appendOutbox(
                    caller,
                    workDay.id(),
                    "SalesLocationPointsReceived",
                    Map.of(
                            "workDayId",
                            workDay.id().toString(),
                            "acceptedCount",
                            acceptedCount,
                            "duplicateCount",
                            duplicateCount,
                            "receivedAt",
                            receivedAt.toString()));
            appendAudit(
                    caller,
                    "SALES_LOCATION_POINTS_RECEIVED",
                    workDay.id(),
                    Map.of(
                            "acceptedCount", Integer.toString(acceptedCount),
                            "duplicateCount", Integer.toString(duplicateCount)));
        }
        String reference =
                batchReference(workDay.id(), acceptedCount, duplicateCount, 0, receivedAt);
        complete(caller, "LOCATION_BATCH", key, reference);
        if(acceptedCount>0 && automaticDeparture!=null
                && org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() {
                            try { automaticDeparture.reconcileAutomaticDeparture(workDay.id()); }
                            catch(RuntimeException failure) { org.slf4j.LoggerFactory.getLogger(SalesWorkAttendanceService.class)
                                    .warn("Automatic departure deferred workDay={} cause={}",workDay.id(),failure.getClass().getSimpleName()); }
                        }
                    });
        }
        return new LocationBatchResult(workDay.id(), acceptedCount, duplicateCount, 0, receivedAt);
    }

    private List<AmapPoiClient.Coordinates> convertTrackCoordinates(List<LocationPointCommand> pending) {
        var raw = pending.stream().filter(point -> point.longitude() == null)
                .map(point -> new AmapPoiClient.GpsPoint(point.rawLongitude(), point.rawLatitude())).toList();
        var converted = new ArrayList<AmapPoiClient.Coordinates>(raw.size());
        try {
            for (int offset = 0; offset < raw.size(); offset += AmapPoiClient.MAX_COORDINATES_PER_REQUEST) {
                var chunk = raw.subList(offset, Math.min(raw.size(), offset + AmapPoiClient.MAX_COORDINATES_PER_REQUEST));
                var result = maps.convertGpsBatch(chunk);
                if (result == null || result.size() != chunk.size() || result.stream().anyMatch(point ->
                        point == null || !"GCJ02".equals(point.coordinateSystem()) || point.longitude() == null
                                || point.latitude() == null || point.longitude().abs().doubleValue() > 180
                                || point.latitude().abs().doubleValue() > 90))
                    throw new AmapPoiException("轨迹坐标转换结果无效");
                converted.addAll(result);
            }
        } catch (AmapPoiException e) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, e.getMessage(), List.of());
        }
        return converted;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView checkOut(UUID workDayId, CheckOutCommand command) {
        return checkOut(workDayId, command, null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView checkOut(UUID workDayId, CheckOutCommand command, MultipartFile file) {
        CallerIdentity caller = requireCaller("sales:work-day:write");
        validateCheckOutCommand(workDayId, command);
        Instant receivedAt = clock.instant();
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, receivedAt);
        visitRepository.lockSalesProfile(caller.tenantId(), identity.profile().id());
        WorkDaySnapshot workDay =
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), workDayId)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        FieldPolicy policy =
                contextService.resolvePolicyVersion(
                        caller.tenantId(), workDay.fieldPolicyVersionId());
        String key = key(command.idempotencyKey());
        var photo = photos.read(file);
        Reservation reservation = reserve(caller, "CHECK_OUT", key, photo == null ? command : List.of(command, workDayId, photo.sha256()));
        if (reservation.status() == Status.COMPLETED)
            return replayWorkDay(caller, identity.profile().id(), reservation);
        throwIfNotReserved(reservation);
        validatePunchLocation(command.location(), policy);
        if (!"ACTIVE".equals(workDay.status())) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
        }
        if (visitRepository
                .findActiveVisit(caller.tenantId(), identity.profile().id())
                .isPresent()) {
            throw unfinishedVisitsConflict("请先结束进行中的拜访再签退工作日");
        }
        ensureCurrentWorkDay(workDay, policy, receivedAt);
        // 签退本身只要求工作日写权限。持有销售档案锁时重新核对，不依赖客户端是否预查。
        if (!repository.findUnfinishedVisits(caller.tenantId(), identity.profile().id(), workDay.id()).isEmpty()) {
            throw unfinishedVisitsConflict("还有已离店但未提交结果的拜访，请先补交或取消后再签退工作日");
        }
        int verifiedMinutes = totalWorkMinutes(caller.tenantId(), workDay, receivedAt);
        UUID punchId = UUID.randomUUID();
        validatePunchPhoto(photo, policy.checkOutPhotoRequired(), command.clientOccurredAt(), receivedAt, workDay.businessDate(), policy);
        repository.insertPunchEvent(
                punchId,
                caller.tenantId(),
                workDay.id(),
                "CHECK_OUT",
                deviceEventKey("check-out", key),
                command.clientOccurredAt(),
                receivedAt,
                longitude(command.location()),
                latitude(command.location()),
                accuracy(command.location()),
                WorkbenchInstallation.punchHash(command.clientInstanceId(), bounded(command.deviceIdHash(), 128)),
                bounded(command.networkType(), 32),
                policy.id(), policy.checkOutPhotoRequired(),
                photos.save(caller.tenantId(), punchId, photo, receivedAt));
        if (repository.finishWorkDay(caller.tenantId(), workDay.id(), receivedAt, verifiedMinutes)
                != 1) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
        }
        if (workDay.locationSessionId() != null
                && repository.closeLocationSession(
                                caller.tenantId(),
                                workDay.id(),
                                workDay.locationSessionId(),
                                receivedAt)
                        != 1) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
        }
        repository.insertWorkDaySummary(
                UUID.randomUUID(),
                caller.tenantId(),
                workDay.id(),
                workDay.checkedInAt(),
                receivedAt,
                verifiedMinutes,
                workDay.locationPointCount(),
                workDay.interruptionCount(),
                "PENDING",
                receivedAt,
                repository.nextSummaryVersion(caller.tenantId(), workDay.id()));

        appendOutbox(
                caller,
                workDay.id(),
                "SalesWorkDayFinalized",
                Map.of(
                        "workDayId", workDay.id().toString(),
                        "summaryStatus", "PENDING_REVIEW",
                        "verifiedWorkMinutes", verifiedMinutes,
                        "locationPointCount", workDay.locationPointCount(),
                        "interruptionCount", workDay.interruptionCount(),
                        "fieldPolicyVersionId", policy.id().toString(),
                        "finalizedAt", receivedAt.toString()));
        appendAudit(
                caller,
                "SALES_WORK_DAY_CHECK_OUT",
                workDay.id(),
                Map.of(
                        "verifiedWorkMinutes", Integer.toString(verifiedMinutes),
                        "fieldPolicyVersionId", policy.id().toString()));
        complete(caller, "CHECK_OUT", key, workDay.id().toString());
        return view(
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), workDay.id())
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND)));
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView reportInterruption(UUID workDayId, InterruptionCommand command) {
        CallerIdentity caller = requireCaller("sales:location:write");
        validateInterruptionCommand(workDayId, command);
        Instant receivedAt = clock.instant();
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, receivedAt);
        WorkDaySnapshot workDay =
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), workDayId)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        if (workDay.locationSessionId() == null) {
            throw new BusinessException(ErrorCode.SALES_LOCATION_INVALID, "当前工作日没有定位会话", List.of());
        }
        String key = key(command.idempotencyKey());
        Reservation reservation = reserve(caller, "LOCATION_INTERRUPTION", key, command);
        if (reservation.status() == Status.COMPLETED)
            return replayWorkDay(caller, identity.profile().id(), reservation);
        throwIfNotReserved(reservation);
        if (command.episodeId() != null || command.locationSessionId() != null) {
            recordPermissionObservation(caller.tenantId(), identity.profile().id(), workDay, command, receivedAt);
            complete(caller, "LOCATION_INTERRUPTION", key, workDay.id().toString());
            return view(repository.findWorkDay(caller.tenantId(),identity.profile().id(),workDay.id()).orElseThrow());
        }
        if (!"ACTIVE".equals(workDay.status())) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
        }
        Integer duration = command.durationSeconds();
        if (command.endedAt() != null) {
            duration =
                    Math.toIntExact(
                            Duration.between(command.startedAt(), command.endedAt()).getSeconds());
        }
        repository.insertInterruption(
                UUID.randomUUID(),
                caller.tenantId(),
                workDay.id(),
                normalizedType(command.interruptionType()),
                command.startedAt(),
                command.endedAt(),
                duration,
                bounded(command.clientDetail(), 512));
        if (repository.incrementInterruptionCount(
                        caller.tenantId(), workDay.id(), workDay.locationSessionId())
                != 1) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
        }
        repository.incrementWorkDayVersion(caller.tenantId(), workDay.id());
        appendOutbox(
                caller,
                workDay.id(),
                "SalesLocationInterrupted",
                Map.of(
                        "workDayId", workDay.id().toString(),
                        "interruptionType", normalizedType(command.interruptionType()),
                        "startedAt", command.startedAt().toString(),
                        "endedAt", command.endedAt() == null ? "" : command.endedAt().toString()));
        appendAudit(
                caller,
                "SALES_LOCATION_INTERRUPTED",
                workDay.id(),
                Map.of("interruptionType", normalizedType(command.interruptionType())));
        complete(caller, "LOCATION_INTERRUPTION", key, workDay.id().toString());
        return view(
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), workDay.id())
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND)));
    }

    public com.rigour.sales.api.v1.model.SalesWorkApiModels.AttendanceContextView attendanceContext() {
        var caller=requireCaller("sales:context:read");
        var now=clock.instant();
        var identity=contextService.resolveIdentity(caller,now);
        expiry.expireOwn(caller.tenantId(),identity.profile().id());
        var policy=contextService.resolvePolicy(caller.tenantId(),identity.profile(),now);
        var date=businessDate(now,policy);
        var day=repository.findWorkDay(caller.tenantId(),identity.profile().id(),date).map(this::view).orElse(null);
        if(day!=null) policy=contextService.resolvePolicyVersion(caller.tenantId(),day.fieldPolicyVersionId());
        var until=date.plusDays(1).atTime(policy.businessDayCutoff()).atZone(java.time.ZoneId.of(policy.timezoneId())).toInstant();
        return new com.rigour.sales.api.v1.model.SalesWorkApiModels.AttendanceContextView(date,until,now,
                policy.locationEnabled(),policy.locationIntervalMinutes(),policy.locationSampleIntervalSeconds(),
                policy.locationUploadIntervalSeconds(),policy.minimumLocationAccuracyMeters(),
                policy.offlineUploadDeadlineMinutes(),policy.allowResume(),day,policy.checkInPhotoRequired(),policy.checkOutPhotoRequired());
    }

    public List<UnfinishedVisitView> unfinishedVisits(UUID workDayId) {
        var caller = requireCaller("sales:visit:own:read");
        var profileId = contextService.resolveIdentity(caller, clock.instant()).profile().id();
        repository.findWorkDay(caller.tenantId(), profileId, workDayId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        return repository.findUnfinishedVisits(caller.tenantId(), profileId, workDayId);
    }

    private static BusinessException unfinishedVisitsConflict(String message) {
        return new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE, message,
                List.of(new ApiErrorDetail("workDayId", "UNFINISHED_VISITS", message)));
    }

    public WorkDayView workDay(LocalDate date) {
        CallerIdentity caller = requireCaller("sales:context:read");
        WorkbenchHistory.at(clock).requireRange(date, date);
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, clock.instant());
        return view(
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), date)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND)));
    }

    /** 销售本人月度出勤事实。当前没有HR排班/请假投影，因此无工作日记录只返回NO_RECORD， 绝不在Sales Work内推断休息或旷工。 */
    public AttendanceMonthView attendanceMonth(String monthValue) {
        CallerIdentity caller = requireCaller("sales:context:read");
        YearMonth month;
        try {
            month = YearMonth.parse(monthValue);
        } catch (RuntimeException error) {
            throw badRequest("month必须使用yyyy-MM格式");
        }
        var history = WorkbenchHistory.at(clock);
        LocalDate from = month.atDay(1);
        history.requireRange(from, from);
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, clock.instant());
        FieldPolicy currentPolicy =
                contextService.resolvePolicy(
                        caller.tenantId(), identity.profile(), clock.instant());
        LocalDate today = businessDate(clock.instant(), currentPolicy);
        LocalDate to = month.atEndOfMonth().isAfter(history.today()) ? history.today() : month.atEndOfMonth();
        Map<LocalDate, WorkDaySnapshot> recorded = new java.util.HashMap<>();
        for (WorkDaySnapshot row :
                repository.findWorkDays(caller.tenantId(), identity.profile().id(), from, to)) {
            recorded.put(row.businessDate(), row);
        }
        List<AttendanceMonthDayView> days = new ArrayList<>(month.lengthOfMonth());
        for (int day = 1; day <= month.lengthOfMonth(); day++) {
            LocalDate date = month.atDay(day);
            WorkDaySnapshot row = recorded.get(date);
            if (row == null) {
                days.add(
                        new AttendanceMonthDayView(
                                date,
                                null,
                                "UNKNOWN",
                                date.isAfter(today) ? "FUTURE" : "NO_RECORD",
                                null,
                                null,
                                0,
                                null,
                                null));
                continue;
            }
            FieldPolicy pinned =
                    contextService.resolvePolicyVersion(
                            caller.tenantId(), row.fieldPolicyVersionId());
            days.add(
                    new AttendanceMonthDayView(
                            date,
                            row.id(),
                            "WORK_RECORDED",
                            attendanceStatus(row, date, today, pinned.workHoursEnabled() ? pinned.minimumWorkMinutes() : 0),
                            row.checkedInAt(),
                            row.checkedOutAt(),
                            row.verifiedWorkMinutes(),
                            pinned.minimumWorkMinutes(),
                            row.evidenceQuality()));
        }
        return new AttendanceMonthView(month.toString(), today, days);
    }

    static String attendanceStatus(
            WorkDaySnapshot row, LocalDate date, LocalDate today, int minimumWorkMinutes) {
        if ("ACTIVE".equals(row.status())) {
            return date.isBefore(today) ? "MISSING_CHECK_OUT" : "IN_PROGRESS";
        }
        if (row.checkedOutAt() == null) return "MISSING_CHECK_OUT";
        if ("PENDING_REVIEW".equals(row.status())) return "PENDING_REVIEW";
        return row.verifiedWorkMinutes() >= minimumWorkMinutes ? "MEETS_MINIMUM" : "SHORT";
    }

    /** 本人当日轨迹：定位点 + 签到/签退打点；仅限本人工作日，精确位置不出租户。 */
    public WorkDayTrackView track(LocalDate date) {
        CallerIdentity caller = requireCaller("sales:track:own:read");
        WorkbenchHistory.at(clock).requireRange(date, date);
        SalesWorkContextService.SalesIdentity identity =
                contextService.resolveIdentity(caller, clock.instant());
        return buildTrack(caller.tenantId(), identity.profile().id(), date, false);
    }

    /** 管理端精确轨迹查询；独立敏感权限控制并记录查看审计。 */
    private CallerIdentity requireManagedLocation(UUID profile) {
        var caller = requireCaller("sales:location:sensitive:read");
        fieldwork.requireProfile(profile, SalesManagementScope.FIELDWORK_READ);
        fieldwork.requireProfile(profile, "sales:location:sensitive:read");
        return caller;
    }

    record AuthorizedPunches(UUID tenant, UUID profile, List<TrackPunchView> punches) {}

    AuthorizedPunches ownPunches(LocalDate date) {
        var caller = requireCaller("sales:track:own:read");
        WorkbenchHistory.at(clock).requireRange(date, date);
        var profile = contextService.resolveIdentity(caller,clock.instant()).profile().id();
        return authorizedPunches(caller.tenantId(),profile,date);
    }

    AuthorizedPunches managementPunches(UUID profile, LocalDate date) {
        if (profile == null) throw badRequest("销售人员不能为空");
        return authorizedPunches(requireManagedLocation(profile).tenantId(),profile,date);
    }

    private AuthorizedPunches authorizedPunches(UUID tenant, UUID profile, LocalDate date) {
        if (date == null) throw badRequest("业务日期不能为空");
        var day = repository.findWorkDay(tenant,profile,date)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        return new AuthorizedPunches(tenant,profile,punchViews(tenant,day.id()));
    }

    public SalesWorkManagementService.EvidenceContent punchPhoto(UUID profile, UUID punchId) {
        var caller = requireManagedLocation(profile);
        var content = photos.content(caller.tenantId(), profile, punchId);
        appendAudit(caller, "SALES_PUNCH_PHOTO_READ", punchId, Map.of("salesProfileId", profile.toString()));
        return content;
    }

    public WorkDayTrackView managementTrack(UUID salesProfileId, LocalDate date) {
        if (salesProfileId == null || date == null) throw badRequest("销售人员和业务日期不能为空");
        var caller = requireManagedLocation(salesProfileId);
        WorkDayTrackView result = buildTrack(caller.tenantId(), salesProfileId, date, true);
        appendAudit(
                caller,
                "SALES_LOCATION_SENSITIVE_READ",
                result.workDayId(),
                Map.of(
                        "salesProfileId",
                        salesProfileId.toString(),
                        "businessDate",
                        date.toString()));
        return result;
    }

    private List<TrackPunchView> punchViews(UUID tenantId, UUID day) {
        return repository.findPunchEvents(tenantId, day).stream()
                .map(row -> new TrackPunchView(row.eventType(), row.clientOccurredAt(), row.serverReceivedAt(),
                        row.longitude(), row.latitude(), row.accuracyMeters(), row.evidenceStatus(), row.resumeReason(),
                        row.punchId(), row.photoRequired(), row.hasPhoto())).toList();
    }

    private WorkDayTrackView buildTrack(UUID tenantId, UUID salesProfileId, LocalDate date, boolean includeCheckInSegment) {
        WorkDaySnapshot workDay =
                repository
                        .findWorkDay(tenantId, salesProfileId, date)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        var pointRows = repository.findLocationPoints(tenantId, workDay.id());
        var policy = contextService.resolvePolicyVersion(tenantId, workDay.fieldPolicyVersionId());
        var metrics = SalesTrackMetrics.calculate(pointRows, policy.locationSampleIntervalSeconds());
        List<TrackPointView> points =
                pointRows.stream()
                        .map(
                                row ->
                                        new TrackPointView(
                                                row.longitude(),
                                                row.latitude(),
                                                row.accuracyMeters(),
                                                row.clientOccurredAt(),
                                                row.serverReceivedAt(),
                                                row.source(),
                                                row.qualityStatus()))
                        .toList();
        List<TrackPunchView> punches = punchViews(tenantId, workDay.id());
        List<VisitSnapshot> allVisits =
                visitRepository.findVisitsByWorkDay(tenantId, salesProfileId, workDay.id()).stream()
                        .sorted(java.util.Comparator.comparing(VisitSnapshot::checkedInAt).thenComparing(VisitSnapshot::id))
                        .toList();
        var visitRows = allVisits.stream().filter(visit -> !"CANCELLED".equals(visit.status())).toList();
        Map<UUID, VisitTargetSnapshot> targets = new java.util.HashMap<>();
        for (VisitTargetSnapshot target :
                visitRepository.findTargetSnapshots(
                        tenantId, allVisits.stream().map(VisitSnapshot::id).toList())) {
            targets.put(target.visitId(), target);
        }
        var revisited = visitRows.isEmpty() ? java.util.Set.<UUID>of()
                : visitRepository.findRevisitedVisitIds(tenantId, salesProfileId, workDay.id());
        var actions = visitRepository.findWorkDayActions(tenantId, salesProfileId, workDay.id()).stream()
                .collect(java.util.stream.Collectors.groupingBy(SalesWorkVisitRepository.RecordedAction::visitId,
                        java.util.stream.Collectors.mapping(SalesWorkVisitRepository.RecordedAction::action, java.util.stream.Collectors.toList())));
        List<TrackVisitView> visits = new ArrayList<>();
        List<TrackVisitView> cancelledVisits = new ArrayList<>();
        for (var visit : allVisits) {
            boolean cancelled = "CANCELLED".equals(visit.status());
            VisitTargetSnapshot target = targets.get(visit.id());
            int dwellMinutes =
                    (int)
                            Math.max(
                                    0,
                                    Duration.between(
                                                    visit.checkedInAt(),
                                                    visit.checkedOutAt() == null
                                                            ? clock.instant()
                                                            : visit.checkedOutAt())
                                            .toMinutes());
            String visitType = revisited.contains(visit.id()) ? "REVISIT" : "FIRST_VISIT";
            (cancelled ? cancelledVisits : visits).add(
                    new TrackVisitView(
                            visit.id(),
                            cancelled ? 0 : visits.size() + 1,
                            visit.storeId(),
                            target == null ? "门店名称未留存" : target.storeName(),
                            target == null ? null : target.longitude(),
                            target == null ? null : target.latitude(),
                            visit.status(),
                            visit.checkedInAt(),
                            visit.checkedOutAt(),
                            dwellMinutes,
                            visitType,
                            reviewStatus(visit), target == null ? null : target.storeAddress(), visit.finalReasonCode(), actions.getOrDefault(visit.id(), List.of())));
        }
        List<TrackTravelSegmentView> segments =
                travelSegments(visitRows, targets, metrics.observedEdges(), includeCheckInSegment ? workDay.checkedInAt() : null);
        var latestSession = workDay.locationSessionId() == null ? null
                : repository.findLocationSession(tenantId,workDay.id(),workDay.locationSessionId()).orElse(null);
        Instant lastReport = latestSession == null ? null : pointRows.stream()
                .filter(point -> latestSession.id().equals(point.sessionId()))
                .map(SalesWorkAttendanceRepository.LocationPointRow::serverReceivedAt)
                .filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null);
        Instant baseline = lastReport != null ? lastReport : latestSession == null ? null : latestSession.startedAt();
        boolean overdue = "ACTIVE".equals(workDay.status()) && latestSession != null && "ACTIVE".equals(latestSession.status())
                && policy.locationEnabled() && baseline != null && policy.locationUploadIntervalSeconds() > 0
                && clock.instant().isAfter(baseline.plusSeconds(3L * policy.locationUploadIntervalSeconds()));
        var heartbeat = latestSession == null ? null : repository.latestTrackHeartbeat(tenantId, workDay.id(), workDay.salesProfileId(), latestSession.id()).orElse(null);
        boolean heartbeatOverdue = heartbeat != null && "ACTIVE".equals(workDay.status()) && "ACTIVE".equals(latestSession.status()) && policy.locationEnabled()
                && clock.instant().isAfter(heartbeat.observedAt().plusSeconds(3L * Math.max(60, policy.locationUploadIntervalSeconds())));
        return new WorkDayTrackView(
                workDay.id(),
                workDay.businessDate(),
                workDay.status(),
                metrics.distanceMeters(),
                metrics.trackedMinutes(),
                points,
                punches,
                visits,
                segments, metrics.available(), metrics.rejected(), metrics.legs(), metrics.gaps(),
                pointRows.stream().anyMatch(SalesWorkAttendanceRepository.LocationPointRow::confirmedTrack),
                SalesTrackMetrics.references(pointRows, metrics), lastReport, overdue, cancelledVisits, heartbeat, heartbeatOverdue);
    }

    static List<TrackTravelSegmentView> travelSegments(
            List<VisitSnapshot> visits,
            Map<UUID, VisitTargetSnapshot> targets,
            List<SalesTrackMetrics.ObservedEdge> edges, Instant checkedInAt) {
        List<TrackTravelSegmentView> segments = new ArrayList<>();
        for (int index = checkedInAt == null ? 1 : 0; index < visits.size(); index++) {
            VisitSnapshot previous = index == 0 ? null : visits.get(index - 1);
            VisitSnapshot visit = visits.get(index);
            Instant from = previous == null ? checkedInAt : previous.checkedOutAt();
            Instant to = visit.checkedInAt();
            boolean hasTravelPeriod = from != null && to != null && !to.isBefore(from);
            var measured = edges.stream()
                    .filter(edge -> hasTravelPeriod && !edge.from().isBefore(from) && !edge.to().isAfter(to))
                    .mapToDouble(SalesTrackMetrics.ObservedEdge::meters).summaryStatistics();
            var origin = previous == null ? null : targets.get(previous.id());
            var destination = targets.get(visit.id());
            segments.add(new TrackTravelSegmentView(
                    previous == null ? null : previous.id(), visit.id(), index, index + 1,
                    previous == null ? "签到" : origin == null ? null : origin.storeName(),
                    destination == null ? null : destination.storeName(), (int)Math.round(measured.getSum()),
                    hasTravelPeriod ? (int)Duration.between(from, to).toMinutes() : 0,
                    measured.getCount() > 0 ? "OBSERVED_ESTIMATE" : "UNAVAILABLE",
                    origin == null || destination == null ? null : SalesTrackMetrics.storeDistance(
                            origin.longitude(), origin.latitude(), destination.longitude(), destination.latitude())));
        }
        return List.copyOf(segments);
    }

    private static String reviewStatus(VisitSnapshot visit) {
        if (visit.checkedOutAt() == null && "CHECKED_IN".equals(visit.status())) return "IN_PROGRESS";
        if (visit.finalizedAt() == null) return "PENDING_REVIEW";
        return "EFFECTIVE".equals(visit.finalReasonCode()) ? "EFFECTIVE" : "INEFFECTIVE";
    }

    private static double distanceMeters(
            BigDecimal longitude1,
            BigDecimal latitude1,
            BigDecimal longitude2,
            BigDecimal latitude2) {
        if (longitude1 == null || latitude1 == null || longitude2 == null || latitude2 == null)
            return 0;
        double lat1 = Math.toRadians(latitude1.doubleValue());
        double lat2 = Math.toRadians(latitude2.doubleValue());
        double deltaLat = lat2 - lat1;
        double deltaLon = Math.toRadians(longitude2.doubleValue() - longitude1.doubleValue());
        double haversine =
                Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2)
                        + Math.cos(lat1)
                                * Math.cos(lat2)
                                * Math.sin(deltaLon / 2)
                                * Math.sin(deltaLon / 2);
        return 6_371_000 * 2 * Math.atan2(Math.sqrt(haversine), Math.sqrt(1 - haversine));
    }

    private record Coordinate(BigDecimal longitude, BigDecimal latitude) {}

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView resumeWork(UUID workDayId, ResumeWorkCommand command) {
        return resumeWork(workDayId, command, null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public WorkDayView resumeWork(UUID workDayId, ResumeWorkCommand command, MultipartFile file) {
        var caller = requireCaller("sales:work-day:write");
        if (workDayId == null || command == null || !StringUtils.hasText(command.reason()) || command.reason().trim().length() > 500)
            throw badRequest("请填写恢复作业原因（最多500字）");
        validateCheckInCommand(new CheckInCommand(command.idempotencyKey(), command.clientInstanceId(),
                command.clientOccurredAt(), command.location(), command.deviceIdHash(), command.networkType()));
        Instant receivedAt = clock.instant();
        var identity = contextService.resolveIdentity(caller, receivedAt);
        var finished = repository.findWorkDay(caller.tenantId(), identity.profile().id(), workDayId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND));
        var pinned = contextService.resolvePolicyVersion(caller.tenantId(), finished.fieldPolicyVersionId());
        String key = key(command.idempotencyKey());
        var photo = photos.read(file);
        var reservation = reserve(caller, "RESUME_WORK", key, photo == null ? command : List.of(command, workDayId, photo.sha256()));
        if (reservation.status() == Status.COMPLETED) return replayWorkDay(caller, identity.profile().id(), reservation);
        throwIfNotReserved(reservation);
        admission.checkAction(caller.tenantId(), identity.profile());
        ensureCurrentWorkDay(finished, pinned, receivedAt);
        if (!pinned.allowResume()) throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE, "当前规则不允许签退后恢复作业", List.of());
        validatePunchLocation(command.location(), pinned);
        if (!"FINISHED".equals(finished.status())) {
            throw new BusinessException(
                    ErrorCode.SALES_WORK_DAY_INVALID_STATE, "当前状态不能恢复作业", List.of());
        }
        UUID sessionId = null;
        if (pinned.locationEnabled()) {
            sessionId = UUID.randomUUID();
        }
        if (repository.reopenWorkDay(caller.tenantId(), finished.id()) != 1) {
            throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE);
        }
        UUID punchId = UUID.randomUUID();
        validatePunchPhoto(photo, pinned.checkInPhotoRequired(), command.clientOccurredAt(), receivedAt, finished.businessDate(), pinned);
        repository.insertPunchEvent(
                punchId,
                caller.tenantId(),
                finished.id(),
                "CHECK_IN",
                deviceEventKey("resume", key),
                command.clientOccurredAt(),
                receivedAt,
                longitude(command.location()),
                latitude(command.location()),
                accuracy(command.location()),
                WorkbenchInstallation.punchHash(command.clientInstanceId(), bounded(command.deviceIdHash(), 128)),
                bounded(command.networkType(), 32),
                finished.fieldPolicyVersionId(), pinned.checkInPhotoRequired(),
                photos.save(caller.tenantId(), punchId, photo, receivedAt));
        repository.setResumeReason(caller.tenantId(), finished.id(), deviceEventKey("resume", key), command.reason().trim());
        if (sessionId != null) {
            repository.insertLocationSession(
                    sessionId,
                    caller.tenantId(),
                    finished.id(),
                    receivedAt,
                    pinned.locationIntervalMinutes(), Boolean.TRUE.equals(command.confirmedTrack()));
        }
        appendOutbox(
                caller,
                finished.id(),
                "SalesWorkDayReopened",
                Map.of(
                        "workDayId", finished.id().toString(),
                        identity.profile().hrEmployeeId() == null ? "employeeId" : "hrEmployeeId", identity.employeeReference(),
                        "salesProfileId", identity.profile().id().toString(),
                        "businessDate", finished.businessDate().toString(),
                        "reopenedAt", receivedAt.toString()));
        appendAudit(
                caller,
                "SALES_WORK_DAY_REOPEN",
                finished.id(),
                Map.of("businessDate", finished.businessDate().toString(), "reason", command.reason().trim()));
        complete(caller, "RESUME_WORK", key, finished.id().toString());
        return view(
                repository
                        .findWorkDay(caller.tenantId(), identity.profile().id(), finished.id())
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND)));
    }

    private static void validatePunchPhoto(SalesPhotoFile photo, boolean required, Instant captured, Instant received,
                                           LocalDate workDate, FieldPolicy policy) {
        if (required && photo == null) throw badRequest("本次打卡需要现场拍照，请在支持拍照的新版销售工作台继续");
        if (photo != null && (captured == null || captured.isAfter(received.plusSeconds(60))
                || !businessDate(captured, policy).equals(workDate)))
            throw badRequest("照片拍摄时间不属于本次作业日，请重新拍照");
    }

    private CallerIdentity requireCaller(String permission) {
        CallerIdentity caller = SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission(permission);
        return caller;
    }

    private Reservation reserve(
            CallerIdentity caller, String operation, String key, Object command) {
        return idempotencyStore.reserveCommand(
                caller.tenantId(),
                caller.userId(),
                operation,
                key,
                JdbcSalesIdempotencyStore.sha256(operation + "|" + writeJson(command)),
                IDEMPOTENCY_TTL);
    }

    private void complete(CallerIdentity caller, String operation, String key, String reference) {
        idempotencyStore.complete(
                new com.rigour.shared.idempotency.IdempotencyKey(
                        caller.tenantId().toString(), operation, key),
                reference);
    }

    private void throwIfNotReserved(Reservation reservation) {
        if (reservation.status() == Status.CONFLICT) {
            throw new BusinessException(ErrorCode.SALES_IDEMPOTENCY_CONFLICT);
        }
        if (reservation.status() == Status.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.SALES_IDEMPOTENCY_IN_PROGRESS);
        }
    }

    private WorkDayView replayWorkDay(
            CallerIdentity caller, UUID profileId, Reservation reservation) {
        UUID workDayId = parseReference(reservation.reference());
        return view(
                repository
                        .findWorkDay(caller.tenantId(), profileId, workDayId)
                        .orElseThrow(
                                () -> new BusinessException(ErrorCode.SALES_WORK_DAY_NOT_FOUND)));
    }

    private LocationBatchResult replayLocationBatch(Reservation reservation) {
        String[] fields =
                reservation.reference() == null
                        ? new String[0]
                        : reservation.reference().split("\\|", -1);
        if (fields.length != 5) throw new BusinessException(ErrorCode.SALES_IDEMPOTENCY_CONFLICT);
        try {
            return new LocationBatchResult(
                    UUID.fromString(fields[0]),
                    Integer.parseInt(fields[1]),
                    Integer.parseInt(fields[2]),
                    Integer.parseInt(fields[3]),
                    Instant.parse(fields[4]));
        } catch (RuntimeException error) {
            throw new BusinessException(ErrorCode.SALES_IDEMPOTENCY_CONFLICT);
        }
    }

    private static String batchReference(
            UUID workDayId, int accepted, int duplicate, int rejected, Instant receivedAt) {
        return String.join(
                "|",
                workDayId.toString(),
                Integer.toString(accepted),
                Integer.toString(duplicate),
                Integer.toString(rejected),
                receivedAt.toString());
    }

    private void appendOutbox(
            CallerIdentity caller, UUID workDayId, String eventType, Map<String, Object> payload) {
        outboxStore.append(
                new OutboxMessage(
                        UUID.randomUUID(),
                        caller.tenantId().toString(),
                        "SALES_WORK_DAY",
                        workDayId.toString(),
                        eventType,
                        1,
                        writeJson(payload),
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
    }

    private void appendAudit(
            CallerIdentity caller, String action, UUID workDayId, Map<String, String> attributes) {
        auditSink.append(
                new AuditEvent(
                        caller.tenantId().toString(),
                        RequestContext.getRequestId(),
                        caller.userId().toString(),
                        action,
                        "SALES_WORK_DAY",
                        workDayId.toString(),
                        attributes,
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (RuntimeException error) {
            throw new IllegalStateException("销售工作请求序列化失败", error);
        }
    }

    private boolean expired(WorkDaySnapshot day) {
        if (!"ACTIVE".equals(day.status())) return false;
        var policy = contextService.resolvePolicyVersion(SalesWorkContextService.requireTenantCaller().tenantId(), day.fieldPolicyVersionId());
        return !clock.instant().isBefore(day.businessDate().plusDays(1).atTime(policy.businessDayCutoff()).atZone(zone(policy)).toInstant());
    }

    private WorkDayView view(WorkDaySnapshot snapshot) {
        var tenantId = SalesWorkContextService.requireTenantCaller().tenantId();
        var policy = contextService.resolvePolicyVersion(tenantId, snapshot.fieldPolicyVersionId());
        Instant deadline = policy.adjustmentDeadlineHours() == null ? null : snapshot.businessDate().plusDays(1)
                .atTime(policy.businessDayCutoff()).atZone(zone(policy)).toInstant().plusSeconds(policy.adjustmentDeadlineHours() * 3600L);
        return new WorkDayView(
                snapshot.id(),
                snapshot.employeeId(),
                snapshot.salesProfileId(),
                snapshot.businessDate(),
                snapshot.timezoneId(),
                snapshot.fieldPolicyVersionId(),
                expired(snapshot) ? "MISSING_CHECK_OUT" : snapshot.status(),
                snapshot.checkedInAt(),
                snapshot.checkedOutAt(),
                snapshot.locationSessionId(),
                snapshot.locationPointCount(),
                snapshot.interruptionCount(),
                snapshot.verifiedWorkMinutes(),
                snapshot.evidenceQuality(),
                snapshot.hrEmployeeId() == null ? null : snapshot.hrEmployeeId().toString(),
                workPeriods(tenantId, snapshot),
                totalWorkMinutes(tenantId, snapshot, clock.instant()),
                policy.allowAdjustment() && deadline != null && !clock.instant().isAfter(deadline), deadline,
                snapshot.locationSessionId() != null && repository.findLocationSession(tenantId, snapshot.id(), snapshot.locationSessionId())
                        .map(SalesWorkAttendanceRepository.LocationSessionSnapshot::confirmedTrack).orElse(false));
    }

    private static LocalDate businessDate(Instant instant, FieldPolicy policy) {
        ZonedDateTime local = instant.atZone(zone(policy));
        if (policy.effectiveFrom() != null) {
            LocalDate firstDate = policy.effectiveFrom().atZone(zone(policy)).toLocalDate();
            Instant firstEnd = firstDate.plusDays(1).atTime(policy.businessDayCutoff()).atZone(zone(policy)).toInstant();
            if (!instant.isBefore(policy.effectiveFrom()) && instant.isBefore(firstEnd)) return firstDate;
        }
        return local.toLocalTime().isBefore(policy.businessDayCutoff())
                ? local.toLocalDate().minusDays(1)
                : local.toLocalDate();
    }

    private static void ensureCurrentWorkDay(WorkDaySnapshot day, FieldPolicy policy, Instant now) {
        Instant end = day.businessDate().plusDays(1).atTime(policy.businessDayCutoff()).atZone(zone(policy)).toInstant();
        if (!now.isBefore(end)) throw new BusinessException(ErrorCode.SALES_WORK_DAY_INVALID_STATE, "该作业日已结束，请进入今日作业", List.of());
    }

    private List<WorkPeriodView> workPeriods(UUID tenantId, WorkDaySnapshot day) {
        var periods = new ArrayList<WorkPeriodView>();
        Instant start = null; String reason = null;
        for (var event : repository.findPunchEvents(tenantId, day.id())) {
            if ("CHECK_IN".equals(event.eventType())) { start = event.serverReceivedAt(); reason = event.resumeReason(); }
            else if ("CHECK_OUT".equals(event.eventType()) && start != null) {
                periods.add(new WorkPeriodView(start, event.serverReceivedAt(), reason)); start = null; reason = null;
            }
        }
        if (start != null) periods.add(new WorkPeriodView(start, null, reason));
        return List.copyOf(periods);
    }

    private int totalWorkMinutes(UUID tenantId, WorkDaySnapshot day, Instant now) {
        var policy = contextService.resolvePolicyVersion(tenantId, day.fieldPolicyVersionId());
        Instant cutoff = day.businessDate().plusDays(1).atTime(policy.businessDayCutoff()).atZone(zone(policy)).toInstant();
        long seconds = 0;
        for (var period : workPeriods(tenantId, day)) {
            Instant end = period.endedAt();
            if (end == null && "ACTIVE".equals(day.status()) && now.isBefore(cutoff)) end = now;
            if (end != null) seconds += Math.max(0, Duration.between(period.startedAt(), end).getSeconds());
        }
        return Math.toIntExact(seconds / 60);
    }

    private static ZoneId zone(FieldPolicy policy) {
        try {
            return ZoneId.of(policy.timezoneId());
        } catch (RuntimeException error) {
            throw new BusinessException(ErrorCode.SALES_POLICY_NOT_FOUND);
        }
    }

    private static String qualityStatus(BigDecimal accuracy, FieldPolicy policy) {
        if (accuracy == null || policy.minimumLocationAccuracyMeters() == null) return "UNKNOWN";
        return accuracy.compareTo(policy.minimumLocationAccuracyMeters()) <= 0
                ? "ACCEPTED"
                : "LOW_ACCURACY";
    }

    private static List<LocationPointCommand> uniquePoints(List<LocationPointCommand> points) {
        Map<String, LocationPointCommand> unique = new LinkedHashMap<>();
        for (LocationPointCommand point : points) {
            LocationPointCommand previous = unique.putIfAbsent(point.deviceEventId(), point);
            if (previous != null && !previous.equals(point)) {
                throw new BusinessException(
                        ErrorCode.SALES_IDEMPOTENCY_CONFLICT, "同一设备事件包含不同定位内容", List.of());
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static void validateCheckInCommand(CheckInCommand command) {
        if (command == null) throw badRequest("签到请求不能为空");
        required(command.clientInstanceId(), "clientInstanceId", 128);
        required(command.idempotencyKey(), "idempotencyKey", 128);
        validateString(command.deviceIdHash(), 128, "deviceIdHash");
        validateString(command.networkType(), 32, "networkType");
    }

    private static void validateCheckOutCommand(UUID workDayId, CheckOutCommand command) {
        if (workDayId == null || command == null) throw badRequest("签退请求不能为空");
        required(command.idempotencyKey(), "idempotencyKey", 128);
        validateString(command.deviceIdHash(), 128, "deviceIdHash");
        validateString(command.networkType(), 32, "networkType");
    }

    private static void validateLocationBatchCommand(UUID workDayId, LocationBatchCommand command) {
        if (workDayId == null || command == null) throw badRequest("定位批次请求不能为空");
        required(command.idempotencyKey(), "idempotencyKey", 128);
        if (command.points().isEmpty()) throw badRequest("定位批次不能为空");
        if (command.points().size() > MAX_LOCATION_POINTS) {
            throw new BusinessException(ErrorCode.SALES_LOCATION_BATCH_TOO_LARGE);
        }
        for (LocationPointCommand point : command.points()) validatePoint(point);
    }

    private static void validatePoint(LocationPointCommand point) {
        if (point == null) throw new BusinessException(ErrorCode.SALES_LOCATION_INVALID);
        required(point.deviceEventId(), "deviceEventId", 128);
        boolean needsConversion = point.longitude() == null && point.latitude() == null;
        if (needsConversion && !"WGS84".equals(point.rawCoordinateSystem())) throw badRequest("缺少原始 GPS 坐标");
        if (!needsConversion) validateCoordinates(point.longitude(), point.latitude(), point.accuracyMeters());
        required(point.source(), "source", 24);
        var path = point.routePath();
        if (!path.isEmpty() && (path.size() < 2 || path.size() > 8
                || path.stream().anyMatch(id -> !id.matches("[a-zA-Z0-9_-]{1,64}"))
                || new HashSet<>(path).size() != path.size()))
            throw badRequest("轨迹引用点无效");
        if (point.rawLongitude()!=null || point.rawLatitude()!=null || point.rawCoordinateSystem()!=null) {
            validateCoordinates(point.rawLongitude(),point.rawLatitude(),point.accuracyMeters());
            if (!Set.of("WGS84","GCJ02").contains(point.rawCoordinateSystem()==null?"":point.rawCoordinateSystem()))
                throw badRequest("原始定位坐标系无效");
        }
    }

    private void recordPermissionObservation(UUID tenant, UUID profile, WorkDaySnapshot day,
            InterruptionCommand command, Instant received) {
        if (command.episodeId() == null || command.locationSessionId() == null) throw badRequest("缺少设备中断记录或定位会话");
        var session = repository.findLocationSession(tenant, day.id(), command.locationSessionId())
                .orElseThrow(() -> badRequest("定位会话不属于本次工作日"));
        required(command.episodeId(),"episodeId",100);
        var start = command.startedAt();
        if (start.isBefore(session.startedAt().minusSeconds(60)) || start.isAfter(received.plusSeconds(60))
                || session.endedAt() != null && start.isAfter(session.endedAt())
                || command.endedAt() != null && command.endedAt().isAfter(received.plusSeconds(60)))
            throw badRequest("权限检测时间不在本次作业范围内");
        String type = normalizedType(command.interruptionType());
        String title = switch(type) {
            case "LOCATION_PERMISSION_REVOKED" -> "手机检测到定位授权已撤销，轨迹采集中断";
            case "LOCATION_FOREGROUND_ONLY" -> "手机定位仅限使用期间，后台轨迹可能缺失";
            case "LOCATION_NOT_AUTHORIZED" -> "手机检测到定位未授权，轨迹无法采集";
            case "LOCATION_SERVICE_DISABLED" -> "手机系统定位服务已关闭，轨迹无法采集";
            case "MICROPHONE_PERMISSION_DENIED" -> "手机检测到麦克风未授权";
            default -> throw badRequest("无法识别的设备权限状态");
        };
        if (command.episodeId().startsWith("reconcile:")) {
            if (command.endedAt() != null) {
                recoverSessionInterruptions(tenant, session.id(), List.of(type), command.endedAt(), received);
            }
            return;
        }
        UUID id = UUID.nameUUIDFromBytes((tenant + ":" + day.id() + ":" + session.id() + ":" + type + ":" + command.episodeId())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        repository.savePermissionInterruption(id,tenant,day.id(),session.id(),type,start,command.endedAt(),received);
        String evidenceKey = "permission:" + id;
        cases.detect(tenant,profile,day.id(),null,evidenceKey,type,title,writeJson(Map.of(
                "observedAt",start.toString(),"receivedAt",received.toString(),"sessionId",session.id().toString())),received);
        if (command.endedAt() != null) {
            cases.recordRecovery(tenant,evidenceKey,command.endedAt(),received);
            recoverSessionInterruptions(tenant, session.id(), List.of(type), command.endedAt(), received);
        }
    }

    private void recoverSessionInterruptions(UUID tenant, UUID sessionId, List<String> types,
            Instant recoveredAt, Instant receivedAt) {
        for (UUID closedId : repository.recoverOpenInterruptions(tenant, sessionId, types, recoveredAt)) {
            cases.recordRecovery(tenant, "permission:" + closedId, recoveredAt, receivedAt);
        }
    }

    private static void validateInterruptionCommand(UUID workDayId, InterruptionCommand command) {
        if (workDayId == null || command == null) throw badRequest("定位中断请求不能为空");
        required(command.idempotencyKey(), "idempotencyKey", 128);
        normalizedType(command.interruptionType());
        if (command.startedAt() == null) throw badRequest("startedAt不能为空");
        if (command.endedAt() != null && command.endedAt().isBefore(command.startedAt())) {
            throw badRequest("endedAt不能早于startedAt");
        }
        if (command.durationSeconds() != null && command.durationSeconds() < 0) {
            throw badRequest("durationSeconds不能为负数");
        }
        validateString(command.clientDetail(), 512, "clientDetail");
    }

    private static void validatePunchLocation(LocationEvidence location, FieldPolicy policy) {
        if (location == null) throw new BusinessException(ErrorCode.SALES_LOCATION_INVALID);
        validateCoordinates(location.longitude(), location.latitude(), location.accuracyMeters());
        required(location.source(), "source", 24);
        BigDecimal precision = location.accuracyMeters();
        if (precision == null || precision.signum() == 0)
            throw new BusinessException(ErrorCode.LOCATION_ACCURACY_INSUFFICIENT, "未取得定位精度，请重新定位", List.of());
        BigDecimal maximum = policy.minimumLocationAccuracyMeters();
        if (maximum != null && precision.compareTo(maximum) > 0)
            throw new BusinessException(ErrorCode.LOCATION_ACCURACY_INSUFFICIENT,
                    "定位误差超过 " + maximum.stripTrailingZeros().toPlainString() + " 米，请重新定位", List.of());
    }

    private static void validateCoordinates(
            BigDecimal longitude, BigDecimal latitude, BigDecimal accuracy) {
        if (longitude == null
                || latitude == null
                || longitude.compareTo(BigDecimal.valueOf(-180)) < 0
                || longitude.compareTo(BigDecimal.valueOf(180)) > 0
                || latitude.compareTo(BigDecimal.valueOf(-90)) < 0
                || latitude.compareTo(BigDecimal.valueOf(90)) > 0
                || (accuracy != null && accuracy.signum() < 0)) {
            throw new BusinessException(ErrorCode.SALES_LOCATION_INVALID);
        }
    }

    private static String normalizedType(String value) {
        String normalized = required(value, "interruptionType", 32).toUpperCase(Locale.ROOT);
        if (!normalized.matches("[A-Z0-9_-]+")) throw badRequest("interruptionType格式无效");
        return normalized;
    }

    private static String normalizeSource(String value) {
        return required(value, "source", 24).toUpperCase(Locale.ROOT);
    }

    private static String key(String value) {
        return required(value, "idempotencyKey", 128);
    }

    private static String required(String value, String field, int maxLength) {
        if (!StringUtils.hasText(value) || value.trim().length() > maxLength) {
            throw badRequest(field + "不能为空且长度不能超过" + maxLength);
        }
        return value.trim();
    }

    private static void validateString(String value, int maxLength, String field) {
        if (value != null && value.length() > maxLength) throw badRequest(field + "长度超限");
    }

    private static String bounded(String value, int maxLength) {
        return value == null ? null : value.substring(0, Math.min(maxLength, value.length()));
    }

    private static String deviceEventKey(String prefix, String key) {
        String value = prefix + ":" + key;
        return value.substring(0, Math.min(128, value.length()));
    }

    private static BigDecimal longitude(LocationEvidence location) {
        return location == null ? null : location.longitude();
    }

    private static BigDecimal latitude(LocationEvidence location) {
        return location == null ? null : location.latitude();
    }

    private static BigDecimal accuracy(LocationEvidence location) {
        return location == null ? null : location.accuracyMeters();
    }

    private static UUID parseReference(String reference) {
        try {
            return UUID.fromString(reference);
        } catch (RuntimeException error) {
            throw new BusinessException(ErrorCode.SALES_IDEMPOTENCY_CONFLICT);
        }
    }

    private static BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message, List.of());
    }
}
