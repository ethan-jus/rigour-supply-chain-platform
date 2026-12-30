package com.rigour.sales.infrastructure.persistence;

import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.encode;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView;
import com.rigour.sales.application.port.out.PunchAddressHistory;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcPunchAddressHistory implements PunchAddressHistory {
    private final JdbcTemplate jdbc;
    private final boolean enabled;
    public JdbcPunchAddressHistory(JdbcTemplate jdbc,
            @org.springframework.beans.factory.annotation.Value("${rigour.amap.provider-result-cache-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    @Override
    public Optional<String> previous(UUID tenant, UUID profile, TrackPunchView punch) {
        if (!enabled) return Optional.empty();
        return jdbc.query("""
                SELECT formatted_address FROM sales_punch_address_history
                 WHERE tenant_id=? AND sales_profile_id=? AND longitude=? AND latitude=? AND received_at<=?
                 ORDER BY received_at DESC LIMIT 1
                """, (rs, n) -> rs.getString(1), encode(tenant), encode(profile), punch.longitude(),
                punch.latitude(), Timestamp.from(punch.serverReceivedAt())).stream().findFirst();
    }

    @Override
    public void remember(UUID tenant, UUID profile, TrackPunchView punch, String address) {
        if (!enabled || address == null || address.isBlank() || address.length() > 1024) return;
        // 只允许把结果关联到同一工作日的真实事件。并发读者复用首次成功结果。
        jdbc.update("""
                INSERT INTO sales_punch_address_history
                    (tenant_id,punch_id,sales_profile_id,longitude,latitude,received_at,formatted_address,resolved_at)
                SELECT e.tenant_id,e.id,d.sales_profile_id,e.longitude,e.latitude,e.server_received_at,?,UTC_TIMESTAMP(6)
                  FROM sales_punch_event e JOIN sales_work_day d ON d.tenant_id=e.tenant_id AND d.id=e.work_day_id
                 WHERE e.tenant_id=? AND e.id=? AND d.sales_profile_id=? AND e.longitude=? AND e.latitude=?
                   AND e.event_type IN ('CHECK_IN','CHECK_OUT')
                ON DUPLICATE KEY UPDATE punch_id=sales_punch_address_history.punch_id
                """,address,encode(tenant),encode(punch.punchId()),encode(profile),punch.longitude(),punch.latitude());
    }
}
