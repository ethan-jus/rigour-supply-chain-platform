package com.rigour.analytics.infrastructure.persistence.repository;

import com.rigour.analytics.application.port.out.CollectionResultsStore;
import com.rigour.analytics.application.service.BiDataScopeService.ScopedSelection;

import com.rigour.analytics.api.v1.model.CollectionOrder;
import com.rigour.analytics.application.model.BiBusinessTime;
import com.rigour.analytics.application.port.out.ReceivablesStore;
import com.rigour.analytics.infrastructure.persistence.scope.BiScopedQueries;
import com.rigour.analytics.infrastructure.persistence.scope.OperatingCitySql;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcCollectionResultsStore implements CollectionResultsStore {
    private final NamedParameterJdbcTemplate jdbc;
    private final ReceivablesStore receivables;
    private final String lockMembers;
    private final String results;

    public JdbcCollectionResultsStore(DataSource source, ReceivablesStore receivables) throws IOException {
        jdbc = new NamedParameterJdbcTemplate(source);
        this.receivables = receivables;
        lockMembers = sql("lock-members");
        results = sql("results").replace("/*REGION_SCOPE*/", OperatingCitySql.JDBC_REGION_SCOPE);
    }

    private static String sql(String name) throws IOException {
        return new ClassPathResource("collection/" + name + ".sql").getContentAsString(StandardCharsets.UTF_8);
    }

    private static Timestamp nextDay(LocalDate day) {
        return Timestamp.from(day.plusDays(1).atStartOfDay(BiBusinessTime.ZONE).toInstant());
    }

    @Override
    @Transactional
    public List<CollectionOrder> report(ScopedSelection scope, LocalDate day, LocalDate through, LocalDate start,
                                        LocalDate end, Instant now) {
        var today = now.atZone(BiBusinessTime.ZONE).toLocalDate();
        var args = new MapSqlParameterSource("tenant", scope.tenantId()).addValue("day", day)
                .addValue("cut", nextDay(day)).addValue("now", Timestamp.from(now))
                .addValue("until", through.equals(today) ? Timestamp.from(now.plusNanos(1000)) : nextDay(through))
                .addValue("start", start).addValue("end", end)
                .addValue("region", scope.regionCode()).addValue("owner", scope.ownerStaffCode());
        // An empty cohort is final too. The row lock serializes concurrent first reads of the same day.
        jdbc.update("INSERT INTO bi_collection_cohort(tenant_id,recognized_on) VALUES (:tenant,:day) "
                + "ON DUPLICATE KEY UPDATE recognized_on=:day", args);
        var ready = jdbc.queryForObject("SELECT ready FROM bi_collection_cohort WHERE tenant_id=:tenant "
                + "AND recognized_on=:day FOR UPDATE", args, Boolean.class);
        if (!Boolean.TRUE.equals(ready)) {
            var completed = jdbc.queryForObject("SELECT MAX(started_time) FROM bi_etl_run WHERE tenant_id=:tenant "
                    + "AND status_code='SUCCESS' AND job_code IN ('SUPPLY_DASHBOARD_HOURLY','SUPPLY_DASHBOARD_MANUAL')",
                    args, Timestamp.class);
            if (receivables.projectedAt(scope.tenantId()) == null || completed == null || completed.before(nextDay(day)))
                throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "认定日结束后的订单和资金同步尚未完成", List.of());
            jdbc.update(lockMembers, args);
            jdbc.update("UPDATE bi_collection_cohort SET ready=1,locked_at=:now "
                    + "WHERE tenant_id=:tenant AND recognized_on=:day", args);
        }
        return BiScopedQueries.query(jdbc, results, args, (r, n) -> {
            var enteredAt = r.getTimestamp("last_receipt_entered_at");
            return new CollectionOrder(r.getString("order_id"), r.getString("order_no"), r.getString("customer_name"),
                    r.getDate("order_day").toLocalDate(), r.getString("owner_name"), r.getString("region_name"),
                    r.getString("risk_level"), r.getBigDecimal("opening_amount"), r.getBigDecimal("net_amount"),
                    enteredAt == null ? null : enteredAt.toInstant(), r.getInt("activity_count"));
        });
    }
}
