package com.rigour.sales.api.v1;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.rigour.shared.core.api.ApiResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/** Authenticated, account-scoped mobile field diagnostics. Events contain no free-form payload. */
public interface SalesWorkDiagnosticApi {
    String PATH = "/api/v1/sales/me/work-diagnostics";

    record Batch(List<Event> events) {
        @JsonAnySetter public void rejectUnknown(String key, Object value) {
            throw new IllegalArgumentException("诊断批次字段不受支持");
        }
    }

    record Event(UUID eventId, Instant occurredAt, String platform, Integer build,
                 String action, String stage, String reason, UUID workDayId, UUID visitId,
                 String storeId, String operationId, Instant requestedAt, Instant sampledAt,
                 Long durationMs, Integer accuracyMeters, Integer distanceMeters, Integer count,
                 Integer httpStatus, String requestId, String serviceCode) {
        @JsonAnySetter public void rejectUnknown(String key, Object value) {
            throw new IllegalArgumentException("诊断事件字段不受支持");
        }
    }

    record Receipt(List<UUID> acceptedEventIds) {}

    @PostMapping(PATH)
    ApiResponse<Receipt> submit(@RequestBody Batch batch);
}
