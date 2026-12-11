package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.SalesWorkDiagnosticApi.*;
import com.rigour.sales.application.port.out.SalesWorkDiagnosticStore;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SalesWorkDiagnosticService {
    private static final Set<String> PLATFORMS = Set.of("ANDROID", "IOS", "HARMONY");
    private static final Set<String> ACTIONS = Set.of(
            "CHECK_IN", "CHECK_OUT", "RESUME", "VISIT_START", "VISIT_ARRIVED", "VISIT_CONTINUE",
            "VISIT_DISTANCE", "VISIT_ENTRY", "VISIT_COMPLETE", "VISIT_CANCEL", "RECORDING", "RECORDING_UPLOAD",
            "PHOTO_UPLOAD", "VOICE_ENROLLMENT", "TRACK_SUBSCRIPTION", "TRACK_FIX_GAP", "TRACK_BATCH", "TRACK_NETWORK", "TRACK_HEARTBEAT", "TRACK_TASK_REMOVED");
    private static final Set<String> STAGES = Set.of(
            "STARTED", "SUCCEEDED", "FAILED", "HTTP_FAILED", "HTTP_ACCEPTED", "INTERRUPTED", "SAVED", "REPLAYED",
            "STOPPED", "DETECTED", "RECOVERED", "OFFLINE", "ONLINE", "FIX_ACQUIRED", "FIX_REJECTED");
    private static final Set<String> REASONS = Set.of(
            "USER_PAUSE", "USER_RESUME", "NETWORK", "TIMEOUT", "PERMISSION", "LOCATION", "ACCURACY", "CANCELLED", "STORAGE", "SERVER",
            "INVALID_MEDIA", "REJECTED", "UNKNOWN", "OUTSIDE_RADIUS", "LOCATION_UNAVAILABLE",
            "RECEIPT_INCOMPLETE", "STORAGE_FAILED", "DEADLINE_EXPIRED", "STORE_COORDINATES_MISSING", "STALE_FIX");
    private static final Set<String> SERVICE_CODES = Set.of(
            "SALES_VOICE_ENROLLMENT_DISABLED", "SALES_VOICE_PROFILE_REQUIRED", "LOCATION_ACCURACY_INSUFFICIENT",
            "SALES_VISIT_OUTSIDE_RADIUS", "CRM_STORE_VISIT_OUTSIDE_RADIUS", "CRM_STORE_OWNERSHIP_CHANGED",
            "SALES_IDEMPOTENCY_IN_PROGRESS", "SALES_IDEMPOTENCY_CONFLICT", "VALIDATION_FAILED", "CONFLICT",
            "INTERNAL_ERROR", "FORBIDDEN", "UNAUTHORIZED");
    private static final String UUID_TEXT = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final Pattern STORE = Pattern.compile(UUID_TEXT + "|[1-9][0-9]{0,18}");
    private static final Pattern OPERATION = Pattern.compile(UUID_TEXT + "|crm-[0-9a-z]{1,13}-[0-9a-z]{1,12}|[0-9]{13}-[0-9]{1,6}");
    private static final Pattern REQUEST = Pattern.compile(UUID_TEXT + "|[0-9a-fA-F]{32}");
    private static final Instant LATEST_SAMPLE = Instant.parse("2100-01-01T00:00:00Z");
    private final SalesWorkDiagnosticStore store;
    private final Clock clock;

    public SalesWorkDiagnosticService(SalesWorkDiagnosticStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Transactional
    public Receipt submit(Batch batch) {
        var caller = SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission("sales:context:read");
        if (batch == null || batch.events() == null || batch.events().isEmpty() || batch.events().size() > 32)
            throw new RequestValidationException("每批应包含 1 至 32 条作业诊断事件");
        Instant now = clock.instant();
        var ids = new HashSet<UUID>();
        for (var event : batch.events()) {
            if (event == null || event.eventId() == null || !ids.add(event.eventId()))
                throw new RequestValidationException("诊断事件编号缺失或批内重复");
            validate(event, now);
        }
        // Lock overlapping retry batches in a consistent order.
        var sorted = batch.events().stream().sorted(Comparator.comparing(Event::eventId)).toList();
        store.append(caller.tenantId(), caller.userId(), sorted, now);
        return new Receipt(batch.events().stream().map(Event::eventId).toList());
    }

    private static void validate(Event e, Instant now) {
        if (e.occurredAt() == null || e.occurredAt().isBefore(now.minus(Duration.ofDays(8)))
                || e.occurredAt().isAfter(now.plus(Duration.ofMinutes(10)))
                || !diagnosticTime(e.sampledAt()) || !diagnosticTime(e.requestedAt()))
            throw new RequestValidationException("诊断事件时间无效");
        if (e.platform() == null || !PLATFORMS.contains(e.platform()) || e.build() == null || e.build() < 1
                || e.action() == null || !ACTIONS.contains(e.action()) || e.stage() == null || !STAGES.contains(e.stage())
                || (e.reason() != null && !REASONS.contains(e.reason()))
                || (e.serviceCode() != null && !SERVICE_CODES.contains(e.serviceCode())))
            throw new RequestValidationException("诊断事件类别无效");
        if ((e.storeId() != null && !STORE.matcher(e.storeId()).matches())
                || (e.operationId() != null && !OPERATION.matcher(e.operationId()).matches())
                || (e.requestId() != null && !REQUEST.matcher(e.requestId()).matches()))
            throw new RequestValidationException("诊断关联编号无效");
        if ((e.durationMs() != null && (e.durationMs() < 0 || e.durationMs() > Duration.ofDays(8).toMillis()))
                || (e.accuracyMeters() != null && (e.accuracyMeters() < 0 || e.accuracyMeters() > 20040000))
                || (e.distanceMeters() != null && (e.distanceMeters() < 0 || e.distanceMeters() > 20040000))
                || (e.count() != null && e.count() < 0)
                || (e.httpStatus() != null && (e.httpStatus() < 100 || e.httpStatus() > 599)))
            throw new RequestValidationException("诊断测量值无效");
    }

    private static boolean diagnosticTime(Instant value) {
        return value == null || (!value.isBefore(Instant.EPOCH) && value.isBefore(LATEST_SAMPLE));
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void prune() {
        store.deleteReceivedBefore(clock.instant().minus(Duration.ofDays(30)));
    }
}
