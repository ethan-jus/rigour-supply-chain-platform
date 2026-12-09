package com.rigour.sales.infrastructure.persistence;

import com.rigour.sales.api.v1.SalesWorkDiagnosticApi.Event;
import com.rigour.sales.application.port.out.SalesWorkDiagnosticStore;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.encode;

@Repository
public class JdbcSalesWorkDiagnosticStore implements SalesWorkDiagnosticStore {
    private final JdbcTemplate jdbc;

    public JdbcSalesWorkDiagnosticStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void append(UUID tenant, UUID actor, List<Event> events, Instant receivedAt) {
        var rows = events.stream().map(e -> new Object[]{
                encode(tenant), encode(actor), encode(e.eventId()), time(e.occurredAt()), time(receivedAt),
                e.platform(), e.build(), e.action(), e.stage(), e.reason(), encode(e.workDayId()), encode(e.visitId()),
                e.storeId(), e.operationId(), time(e.requestedAt()), time(e.sampledAt()), e.durationMs(),
                e.accuracyMeters(), e.distanceMeters(), e.count(), e.httpStatus(), e.requestId(), e.serviceCode()
        }).toList();
        jdbc.batchUpdate("""
                INSERT INTO sales_work_diagnostic_event
                    (tenant_id,actor_id,event_id,occurred_at,received_at,platform,build,action,stage,reason,
                     work_day_id,visit_id,store_id,operation_id,requested_at,sampled_at,duration_ms,
                     accuracy_meters,distance_meters,event_count,http_status,request_id,service_code)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE event_id=event_id
                """, rows);
    }

    @Override
    public int deleteReceivedBefore(Instant cutoff) {
        return jdbc.update("DELETE FROM sales_work_diagnostic_event WHERE received_at < ? ORDER BY received_at LIMIT 5000", time(cutoff));
    }

    private static LocalDateTime time(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
