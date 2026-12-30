package com.rigour.sales.infrastructure.persistence;

import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.encode;
import static org.assertj.core.api.Assertions.assertThat;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.UnfinishedVisitView;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class SalesUnfinishedVisitsTest {
    private final UUID tenant = UUID.randomUUID(), profile = UUID.randomUUID(), day = UUID.randomUUID();
    private final Instant start = Instant.parse("2026-12-30T06:00:00Z");
    private final SingleConnectionDataSource db = new SingleConnectionDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "", true);
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final JdbcSalesWorkAttendanceRepository repository = new JdbcSalesWorkAttendanceRepository(jdbc);

    @BeforeEach
    void schema() {
        jdbc.execute("""
                CREATE TABLE sales_visit (
                    id BINARY(16) PRIMARY KEY, tenant_id BINARY(16), sales_profile_id BINARY(16), work_day_id BINARY(16),
                    store_id BINARY(16), crm_visit_id BIGINT, crm_store_id BIGINT, status VARCHAR(32),
                    checked_in_at TIMESTAMP, checked_out_at TIMESTAMP, submitted_at TIMESTAMP,
                    result_submitted_at TIMESTAMP, finalized_at TIMESTAMP, final_reason_code VARCHAR(64))
                """);
        jdbc.execute("""
                CREATE TABLE sales_visit_target_snapshot (
                    tenant_id BINARY(16), visit_id BINARY(16), store_name VARCHAR(256))
                """);
    }

    @AfterEach
    void close() {
        db.destroy();
    }

    @Test
    void allUnfinishedRowsAreScopedToTheOwnerAndDayEvenWhenSnapshotsAreMissing() {
        UUID legacyStore = UUID.randomUUID();
        UUID pending = insert(tenant, profile, day, "CHECKED_OUT", false, 0);
        UUID active = insert(tenant, profile, day, "CHECKED_IN", true, 100);
        jdbc.update("UPDATE sales_visit SET store_id=? WHERE id=?", encode(legacyStore), encode(active));
        jdbc.update("UPDATE sales_visit SET crm_store_id=9223372036854775806, crm_visit_id=9007199254740993 WHERE id=?",
                encode(pending));
        jdbc.update("INSERT INTO sales_visit_target_snapshot VALUES (?, ?, '签到时名称')", encode(tenant), encode(pending));
        jdbc.update("INSERT INTO sales_visit_target_snapshot VALUES (?, ?, '其他租户')", encode(UUID.randomUUID()), encode(pending));
        insert(UUID.randomUUID(), profile, day, "CHECKED_IN", false, 1);
        insert(tenant, UUID.randomUUID(), day, "CHECKED_OUT", false, 2);
        insert(tenant, profile, UUID.randomUUID(), "CHECKED_OUT", false, 3);
        for (int i = 1; i <= 25; i++) insert(tenant, profile, day, "CHECKED_OUT", false, i);

        var rows = repository.findUnfinishedVisits(tenant, profile, day);
        assertThat(rows).hasSize(27);
        assertThat(rows.getFirst()).isEqualTo(new UnfinishedVisitView(active, null, legacyStore.toString(), null,
                start.plusSeconds(100), null, "CHECKED_IN", true));
        assertThat(rows.get(1)).isEqualTo(new UnfinishedVisitView(pending, "9007199254740993", "9223372036854775806",
                "签到时名称", start, start.plusSeconds(20), "CHECKED_OUT", false));
        assertThat(rows.getLast().checkedInAt()).isEqualTo(start.plusSeconds(25));
    }

    @Test
    void submittedCancelledInterruptedAndFinalizedVisitsDoNotBlockCheckout() {
        insert(tenant, profile, day, "CHECKED_OUT", true, 0);
        insert(tenant, profile, day, "CANCELLED", false, 1);
        insert(tenant, profile, day, "PENDING_REVIEW", false, 2);
        var finalized = insert(tenant, profile, day, "CHECKED_OUT", false, 3);
        jdbc.update("UPDATE sales_visit SET finalized_at=CURRENT_TIMESTAMP WHERE id=?", encode(finalized));
        var historical = insert(tenant, profile, day, "CHECKED_OUT", false, 4);
        jdbc.update("UPDATE sales_visit SET final_reason_code='TEMPORARY_H5' WHERE id=?", encode(historical));
        assertThat(repository.findUnfinishedVisits(tenant, profile, day)).isEmpty();
    }

    private UUID insert(UUID tenantId, UUID profileId, UUID workDayId, String status, boolean submitted, int seconds) {
        UUID id = UUID.randomUUID();
        Timestamp arrival = Timestamp.from(start.plusSeconds(seconds));
        Timestamp departure = status.equals("CHECKED_IN") ? null : Timestamp.from(start.plusSeconds(seconds + 20));
        jdbc.update("""
                INSERT INTO sales_visit (id, tenant_id, sales_profile_id, work_day_id, status,
                    checked_in_at, checked_out_at, submitted_at, result_submitted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, encode(id), encode(tenantId), encode(profileId), encode(workDayId), status, arrival,
                departure, departure, submitted ? arrival : null);
        return id;
    }
}
