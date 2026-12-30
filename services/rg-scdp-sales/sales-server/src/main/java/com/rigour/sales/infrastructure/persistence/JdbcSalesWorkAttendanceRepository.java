package com.rigour.sales.infrastructure.persistence;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.UnfinishedVisitView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackHeartbeat;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Sales Work 外勤事实 JDBC 仓储；不创建 CRM 或 HR 的写模型。 */
@Repository
public class JdbcSalesWorkAttendanceRepository implements SalesWorkAttendanceRepository {

    private final JdbcTemplate jdbc;

    public JdbcSalesWorkAttendanceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<ExpiryCandidate> findExpiredWorkDays(Instant now) {
        return findExpiredWorkDays(now, null, null);
    }

    @Override
    public List<ExpiryCandidate> findExpiredWorkDays(Instant now, UUID tenantId, UUID salesProfileId) {
        var parameters = new ArrayList<Object>();
        parameters.add(now.atZone(java.time.ZoneOffset.UTC).toLocalDate());
        if (tenantId != null) { parameters.add(bin(tenantId)); parameters.add(bin(salesProfileId)); }
        return jdbc.query("""
                SELECT d.tenant_id,d.sales_profile_id,d.id,d.business_date,d.timezone_id,p.business_day_cutoff
                FROM sales_work_day d JOIN sales_field_policy_version p
                  ON p.tenant_id=d.tenant_id AND p.id=d.field_policy_version_id
                WHERE d.status='ACTIVE' AND d.business_date<=?
                """ + (tenantId == null ? "" : " AND d.tenant_id=? AND d.sales_profile_id=?"), (rs, row) -> new ExpiryCandidate(SalesUuidCodec.decode(rs.getBytes("tenant_id")), SalesUuidCodec.decode(rs.getBytes("sales_profile_id")),
                SalesUuidCodec.decode(rs.getBytes("id")), rs.getObject("business_date", LocalDate.class)
                .plusDays(1).atTime(rs.getObject("business_day_cutoff", java.time.LocalTime.class))
                .atZone(java.time.ZoneId.of(rs.getString("timezone_id"))).toInstant()),
                parameters.toArray())
                .stream().filter(row -> !now.isBefore(row.cutoff())).toList();
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public int expireWorkDay(UUID tenantId, UUID workDayId, Instant cutoff) {
        int changed = jdbc.update("""
                UPDATE sales_work_day SET status='MISSING_CHECK_OUT',evidence_quality='PENDING',
                  version=version+1,updated_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND id=? AND status='ACTIVE'
                """, bin(tenantId), bin(workDayId));
        if (changed == 0) return 0;
        jdbc.update("""
                UPDATE sales_location_session SET status='CLOSED',ended_at=?,version=version+1,updated_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND work_day_id=? AND status='ACTIVE'
                """, timestamp(cutoff), bin(tenantId), bin(workDayId));
        // Preserve evidence and the absent checkout: an expired visit is not a valid completion.
        jdbc.update("""
                UPDATE sales_visit SET status='PENDING_REVIEW',final_reason_code='WORK_DAY_CUTOFF',
                  version=version+1,updated_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND work_day_id=? AND status='CHECKED_IN'
                """, bin(tenantId), bin(workDayId));
        return changed;
    }

    @Override
    public java.util.Optional<WorkDaySnapshot> findWorkDay(
            UUID tenantId, UUID salesProfileId, UUID workDayId) {
        List<WorkDaySnapshot> rows =
                jdbc.query(
                        workDaySql("d.id=?"),
                        (rs, row) -> snapshot(rs),
                        bin(tenantId),
                        bin(salesProfileId),
                        bin(workDayId));
        return rows.stream().findFirst();
    }

    @Override
    public java.util.Optional<WorkDaySnapshot> findWorkDay(
            UUID tenantId, UUID salesProfileId, LocalDate businessDate) {
        List<WorkDaySnapshot> rows =
                jdbc.query(
                        workDaySql("d.business_date=?"),
                        (rs, row) -> snapshot(rs),
                        bin(tenantId),
                        bin(salesProfileId),
                        businessDate);
        return rows.stream().findFirst();
    }

    @Override
    public List<UnfinishedVisitView> findUnfinishedVisits(UUID tenantId, UUID salesProfileId, UUID workDayId) {
        // 自动离店会写 submitted_at，只有 result_submitted_at 表示销售已提交拜访结果。
        return jdbc.query("""
                SELECT v.id, v.crm_visit_id, v.crm_store_id, v.store_id, t.store_name,
                       v.checked_in_at, v.checked_out_at, v.status, v.result_submitted_at
                  FROM sales_visit v
                  LEFT JOIN sales_visit_target_snapshot t ON t.tenant_id=v.tenant_id AND t.visit_id=v.id
                 WHERE v.tenant_id=? AND v.sales_profile_id=? AND v.work_day_id=?
                   AND (v.status='CHECKED_IN' OR (v.status='CHECKED_OUT' AND v.result_submitted_at IS NULL
                        AND v.finalized_at IS NULL AND v.final_reason_code IS NULL))
                 ORDER BY CASE WHEN v.status='CHECKED_IN' THEN 0 ELSE 1 END, v.checked_in_at, v.id
                """, (rs, row) -> {
            String storeId = rs.getString("crm_store_id");
            if (storeId == null) storeId = java.util.Objects.toString(uuid(rs, "store_id"), null);
            return new UnfinishedVisitView(uuid(rs, "id"), rs.getString("crm_visit_id"), storeId,
                    rs.getString("store_name"), instant(rs.getTimestamp("checked_in_at")),
                    instant(rs.getTimestamp("checked_out_at")), rs.getString("status"),
                    rs.getTimestamp("result_submitted_at") != null);
        }, bin(tenantId), bin(salesProfileId), bin(workDayId));
    }

    @Override
    public List<WorkDaySnapshot> findWorkDays(
            UUID tenantId, UUID salesProfileId, LocalDate from, LocalDate to) {
        return jdbc.query(
                workDaySelect()
                        + """
                           WHERE d.tenant_id=? AND d.sales_profile_id=?
                             AND d.business_date BETWEEN ? AND ?
                           ORDER BY d.business_date
                          """,
                (rs, row) -> snapshot(rs),
                bin(tenantId),
                bin(salesProfileId),
                from,
                to);
    }

    @Override
    public void insertWorkDay(
            UUID id,
            UUID tenantId,
            UUID employeeId,
            UUID salesProfileId,
            LocalDate businessDate,
            String timezoneId,
            UUID fieldPolicyVersionId,
            Instant checkedInAt) {
        jdbc.update(
                """
INSERT INTO sales_work_day
    (id, tenant_id, employee_id, sales_profile_id, business_date, timezone_id,
     field_policy_version_id, status, checked_in_at, evidence_quality,
     created_at, updated_at, hr_employee_id)
VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, 'PENDING', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6),
        (SELECT hr_employee_id FROM sales_profile WHERE tenant_id=? AND id=?))
""",
                bin(id),
                bin(tenantId),
                bin(employeeId),
                bin(salesProfileId),
                businessDate,
                timezoneId,
                bin(fieldPolicyVersionId),
                timestamp(checkedInAt), bin(tenantId), bin(salesProfileId));
    }

    @Override
    public void insertPunchEvent(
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
            UUID policyVersionId, boolean photoRequired, PunchPhotoObject photo) {
        jdbc.update(
                """
                INSERT INTO sales_punch_event
                    (id, tenant_id, work_day_id, event_type, device_event_id, client_occurred_at,
                     server_received_at, longitude, latitude, accuracy_meters, device_id_hash,
                     network_type, evidence_status, policy_version_id, photo_required, photo_object_key, photo_media_type, photo_sha256, device_review_state, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED', ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                """,
                bin(id),
                bin(tenantId),
                bin(workDayId),
                eventType,
                deviceEventId,
                timestamp(clientOccurredAt),
                timestamp(serverReceivedAt),
                longitude,
                latitude,
                accuracyMeters,
                deviceIdHash,
                networkType,
                bin(policyVersionId), photoRequired, photo == null ? null : photo.objectKey(),
                photo == null ? null : photo.mediaType(), photo == null ? null : photo.sha256(),
                com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.collected(deviceIdHash) ? "PENDING" : null);
    }

    @Override
    public void insertLocationSession(
            UUID id,
            UUID tenantId,
            UUID workDayId,
            Instant startedAt,
            int expectedIntervalMinutes, boolean confirmedTrack) {
        jdbc.update(
                """
                INSERT INTO sales_location_session
                    (id, tenant_id, work_day_id, status, started_at, expected_interval_minutes, confirmed_track,
                     created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """,
                bin(id),
                bin(tenantId),
                bin(workDayId),
                timestamp(startedAt),
                expectedIntervalMinutes, confirmedTrack);
    }

    @Override
    public Optional<LocationSessionSnapshot> findLocationSession(UUID tenantId, UUID workDayId, UUID sessionId) {
        return jdbc.query("SELECT id, started_at, ended_at, status, confirmed_track FROM sales_location_session WHERE tenant_id=? AND work_day_id=? AND id=?",
                (rs, row) -> new LocationSessionSnapshot(uuid(rs, "id"), instant(rs.getTimestamp("started_at")),
                        instant(rs.getTimestamp("ended_at")), rs.getString("status"), rs.getBoolean("confirmed_track")),
                bin(tenantId), bin(workDayId), bin(sessionId)).stream().findFirst();
    }

    @Override
    public List<String> findExistingLocationEventIds(UUID tenantId, List<String> deviceEventIds) {
        if (deviceEventIds == null || deviceEventIds.isEmpty()) return List.of();
        String placeholders =
                String.join(",", java.util.Collections.nCopies(deviceEventIds.size(), "?"));
        List<Object> args = new ArrayList<>(deviceEventIds.size() + 1);
        args.add(bin(tenantId));
        args.addAll(deviceEventIds);
        return jdbc.queryForList(
                """
                SELECT device_event_id FROM sales_location_point
                 WHERE tenant_id=? AND device_event_id IN ("""
                        + placeholders
                        + ")",
                String.class,
                args.toArray());
    }

    @Override
    public void insertLocationPoints(UUID tenantId, UUID locationSessionId, UUID workDayId, Instant receivedAt,
                                     List<NewLocationPoint> points) {
        if (points.isEmpty()) return;
        var args = new ArrayList<Object>(points.size() * 16);
        for (var point : points) {
            java.util.Collections.addAll(args, bin(point.id()), bin(tenantId), bin(locationSessionId), bin(workDayId),
                    point.deviceEventId(), point.longitude(), point.latitude(), point.accuracyMeters(),
                    timestamp(point.clientOccurredAt()), timestamp(receivedAt), point.source(), point.qualityStatus(),
                    point.rawLongitude(), point.rawLatitude(), point.rawCoordinateSystem(),
                    point.routePath().isEmpty() ? null : String.join(",", point.routePath()));
        }
        String values = String.join(",", java.util.Collections.nCopies(points.size(),
                "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))"));
        jdbc.update("""
                INSERT INTO sales_location_point
                    (id, tenant_id, location_session_id, work_day_id, device_event_id,
                     longitude, latitude, accuracy_meters, client_occurred_at, server_received_at,
                     source, quality_status, raw_longitude, raw_latitude, raw_coordinate_system, route_path, created_at)
                VALUES
                """ + values, args.toArray());
    }

    @Override
    public int incrementLocationPointCount(
            UUID tenantId, UUID workDayId, UUID locationSessionId, int amount) {
        return jdbc.update(
                """
                UPDATE sales_location_session
                   SET point_count=point_count+?, version=version+1, updated_at=UTC_TIMESTAMP(6)
                 WHERE tenant_id=? AND work_day_id=? AND id=? AND status IN ('ACTIVE','CLOSED')
                """,
                amount,
                bin(tenantId),
                bin(workDayId),
                bin(locationSessionId));
    }

    @Override
    public void insertInterruption(
            UUID id,
            UUID tenantId,
            UUID workDayId,
            String interruptionType,
            Instant startedAt,
            Instant endedAt,
            Integer durationSeconds,
            String clientDetail) {
        jdbc.update(
                """
                INSERT INTO sales_work_interruption
                    (id, tenant_id, work_day_id, interruption_type, started_at, ended_at,
                     duration_seconds, client_detail, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                """,
                bin(id),
                bin(tenantId),
                bin(workDayId),
                interruptionType,
                timestamp(startedAt),
                timestamp(endedAt),
                durationSeconds,
                clientDetail);
    }

    @Override
    public void savePermissionInterruption(UUID id, UUID tenant, UUID day, UUID session, String type,
                                           Instant observed, Instant recovered, Instant received) {
        try {
            jdbc.update("""
                    INSERT INTO sales_work_interruption
                        (id,tenant_id,work_day_id,location_session_id,interruption_type,started_at,ended_at,duration_seconds,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """,bin(id),bin(tenant),bin(day),bin(session),type,Timestamp.from(observed),
                    recovered == null ? null : Timestamp.from(recovered),
                    recovered == null ? null : java.time.Duration.between(observed,recovered).getSeconds(),Timestamp.from(received));
        } catch (org.springframework.dao.DuplicateKeyException existing) {
            if (recovered != null) jdbc.update("""
                    UPDATE sales_work_interruption
                       SET ended_at=?,duration_seconds=TIMESTAMPDIFF(SECOND,started_at,?)
                     WHERE tenant_id=? AND id=? AND ended_at IS NULL AND started_at<=?
                    """,Timestamp.from(recovered),Timestamp.from(recovered),bin(tenant),bin(id),Timestamp.from(recovered));
            return;
        }
        jdbc.update("UPDATE sales_location_session SET interruption_count=interruption_count+1,version=version+1 WHERE tenant_id=? AND work_day_id=? AND id=?",
                bin(tenant),bin(day),bin(session));
        incrementWorkDayVersion(tenant,day);
    }

    @Override
    public List<UUID> recoverOpenInterruptions(UUID tenant, UUID session, List<String> types, Instant recovered) {
        if (session == null || types == null || types.isEmpty() || recovered == null) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(types.size(), "?"));
        var queryArgs = new ArrayList<Object>(types.size() + 3);
        queryArgs.add(bin(tenant));
        queryArgs.add(bin(session));
        queryArgs.add(Timestamp.from(recovered));
        queryArgs.addAll(types);
        List<UUID> openIds = jdbc.query(
                "SELECT id FROM sales_work_interruption "
                        + "WHERE tenant_id=? AND location_session_id=? AND ended_at IS NULL AND started_at<=? "
                        + "AND interruption_type IN (" + placeholders + ")",
                (rs, row) -> SalesUuidCodec.decode(rs.getBytes("id")),
                queryArgs.toArray());
        if (openIds.isEmpty()) return List.of();
        var recoveredTs = Timestamp.from(recovered);
        List<UUID> closed = new ArrayList<>(openIds.size());
        for (UUID id : openIds) {
            int updated = jdbc.update("""
                    UPDATE sales_work_interruption
                       SET ended_at=?,duration_seconds=GREATEST(0,TIMESTAMPDIFF(SECOND,started_at,?))
                     WHERE tenant_id=? AND id=? AND ended_at IS NULL AND started_at<=?
                    """, recoveredTs, recoveredTs, bin(tenant), bin(id), recoveredTs);
            if (updated == 1) closed.add(id);
        }
        return closed;
    }

    @Override
    public boolean hasOpenPermissionInterruption(UUID tenant, UUID profile) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sales_work_day d JOIN sales_location_session s
                    ON s.tenant_id=d.tenant_id AND s.work_day_id=d.id AND s.status='ACTIVE'
                  JOIN sales_work_interruption i ON i.tenant_id=s.tenant_id AND i.location_session_id=s.id
                  WHERE d.tenant_id=? AND d.sales_profile_id=? AND d.status='ACTIVE' AND i.ended_at IS NULL)
                """,Boolean.class,bin(tenant),bin(profile)));
    }

    @Override
    public int incrementInterruptionCount(UUID tenantId, UUID workDayId, UUID locationSessionId) {
        return jdbc.update(
                """
                UPDATE sales_location_session
                   SET interruption_count=interruption_count+1, version=version+1,
                       updated_at=UTC_TIMESTAMP(6)
                 WHERE tenant_id=? AND work_day_id=? AND id=? AND status='ACTIVE'
                """,
                bin(tenantId),
                bin(workDayId),
                bin(locationSessionId));
    }

    @Override
    public int finishWorkDay(
            UUID tenantId, UUID workDayId, Instant checkedOutAt, int verifiedWorkMinutes) {
        return jdbc.update(
                """
                UPDATE sales_work_day
                   SET status='FINISHED', checked_out_at=?, verified_work_minutes=?,
                       version=version+1, updated_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND id=? AND status='ACTIVE'
                """,
                timestamp(checkedOutAt),
                verifiedWorkMinutes,
                bin(tenantId),
                bin(workDayId));
    }

    @Override
    public int reopenWorkDay(UUID tenantId, UUID workDayId) {
        return jdbc.update(
                """
                UPDATE sales_work_day
                   SET status='ACTIVE', checked_out_at=NULL, version=version+1,
                       updated_at=UTC_TIMESTAMP(6)
                 WHERE tenant_id=? AND id=? AND status='FINISHED'
                """,
                bin(tenantId),
                bin(workDayId));
    }

    @Override
    public int nextSummaryVersion(UUID tenantId, UUID workDayId) {
        Integer current =
                jdbc.queryForObject(
                        """
                        SELECT COALESCE(MAX(summary_version), 0) FROM sales_work_day_summary
                         WHERE tenant_id=? AND work_day_id=?
                        """,
                        Integer.class,
                        bin(tenantId),
                        bin(workDayId));
        return (current == null ? 0 : current) + 1;
    }

    @Override
    public int closeLocationSession(
            UUID tenantId, UUID workDayId, UUID locationSessionId, Instant endedAt) {
        return jdbc.update(
                """
                UPDATE sales_location_session
                   SET status='CLOSED', ended_at=?, version=version+1, updated_at=UTC_TIMESTAMP(6)
                 WHERE tenant_id=? AND work_day_id=? AND id=? AND status='ACTIVE'
                """,
                timestamp(endedAt),
                bin(tenantId),
                bin(workDayId),
                bin(locationSessionId));
    }

    @Override
    public void insertWorkDaySummary(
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
            int summaryVersion) {
        jdbc.update(
                """
INSERT INTO sales_work_day_summary
    (id, tenant_id, work_day_id, summary_version, status, check_in_at, check_out_at,
     verified_work_minutes, location_point_count, interruption_count,
     submitted_visit_count, effective_visit_count, pending_review_visit_count,
     evidence_quality, exception_codes_json, finalized_at, created_at)
VALUES (?, ?, ?, ?, 'PENDING_REVIEW', ?, ?, ?, ?, ?, 0, 0, 0, ?, JSON_ARRAY(), ?, UTC_TIMESTAMP(6))
""",
                bin(id),
                bin(tenantId),
                bin(workDayId),
                summaryVersion,
                timestamp(checkInAt),
                timestamp(checkOutAt),
                verifiedWorkMinutes,
                locationPointCount,
                interruptionCount,
                evidenceQuality,
                timestamp(finalizedAt));
    }

    @Override
    public Optional<TrackHeartbeat> latestTrackHeartbeat(
            UUID tenantId, UUID dayId, UUID profileId, UUID sessionId) {
        return jdbc.query("""
                SELECT e.occurred_at,e.received_at,e.sampled_at,e.event_count
                  FROM sales_work_diagnostic_event e
                 WHERE e.tenant_id=? AND e.work_day_id=? AND e.action='TRACK_HEARTBEAT'
                   AND e.operation_id=? AND EXISTS (
                       SELECT 1 FROM sales_profile p
                        WHERE p.tenant_id=e.tenant_id AND p.id=? AND (
                            p.platform_user_id=e.actor_id OR (p.platform_user_id IS NULL AND EXISTS (
                                SELECT 1 FROM sales_identity_projection i
                                 WHERE i.tenant_id=p.tenant_id AND i.employee_id=p.employee_id AND i.platform_user_id=e.actor_id
                                   AND i.effective_from<=e.occurred_at AND (i.effective_to IS NULL OR i.effective_to>e.occurred_at)))))
                 ORDER BY e.occurred_at DESC,e.received_at DESC LIMIT 1
                """, (rs, n) -> new TrackHeartbeat(
                        instant(rs.getTimestamp("occurred_at")), instant(rs.getTimestamp("received_at")),
                        instant(rs.getTimestamp("sampled_at")), rs.getObject("event_count", Integer.class)),
                bin(tenantId), bin(dayId), sessionId.toString(), bin(profileId)).stream().findFirst();
    }

    @Override
    public List<LocationPointRow> findLocationPoints(UUID tenantId, UUID workDayId) {
        return jdbc.query(
                """
SELECT p.longitude, p.latitude, p.accuracy_meters, p.client_occurred_at, p.server_received_at,
       p.source, p.quality_status, p.location_session_id, p.device_event_id, p.route_path, s.confirmed_track,
       p.raw_longitude, p.raw_latitude, p.raw_coordinate_system
  FROM sales_location_point p
  JOIN sales_location_session s ON s.tenant_id=p.tenant_id AND s.work_day_id=p.work_day_id AND s.id=p.location_session_id
 WHERE p.tenant_id=? AND p.work_day_id=?
 ORDER BY COALESCE(p.client_occurred_at, p.server_received_at) ASC, p.created_at ASC
""",
                (rs, row) -> {
                    String path = rs.getString("route_path");
                    boolean wgs84 = "WGS84".equals(rs.getString("raw_coordinate_system"));
                    return new LocationPointRow(
                                rs.getBigDecimal("longitude"),
                                rs.getBigDecimal("latitude"),
                                rs.getBigDecimal("accuracy_meters"),
                                instant(rs.getTimestamp("client_occurred_at")),
                                instant(rs.getTimestamp("server_received_at")),
                                rs.getString("source"),
                                rs.getString("quality_status"), uuid(rs, "location_session_id"),
                                rs.getBoolean("confirmed_track"), rs.getString("device_event_id"),
                                path == null ? List.of() : List.of(path.split(",")),
                                wgs84 ? rs.getBigDecimal("raw_longitude") : null,
                                wgs84 ? rs.getBigDecimal("raw_latitude") : null);
                },
                bin(tenantId),
                bin(workDayId));
    }

    @Override
    public void setResumeReason(UUID tenantId, UUID workDayId, String deviceEventId, String reason) {
        jdbc.update("UPDATE sales_punch_event SET resume_reason=? WHERE tenant_id=? AND work_day_id=? AND device_event_id=?",
                reason, bin(tenantId), bin(workDayId), deviceEventId);
    }

    @Override
    public Optional<PunchPhotoObject> findPunchPhoto(UUID tenantId, UUID profileId, UUID punchId) {
        return jdbc.query("""
                SELECT p.photo_object_key, p.photo_media_type, p.photo_sha256
                  FROM sales_punch_event p JOIN sales_work_day d ON p.tenant_id=d.tenant_id AND p.work_day_id=d.id
                 WHERE p.tenant_id=? AND d.sales_profile_id=? AND p.id=? AND p.photo_object_key IS NOT NULL
                """, (r, i) -> new PunchPhotoObject(r.getString(1), r.getString(2), r.getString(3)),
                bin(tenantId), bin(profileId), bin(punchId)).stream().findFirst();
    }

    @Override
    public List<PunchEventRow> findPunchEvents(UUID tenantId, UUID workDayId) {
        return jdbc.query(
                """
                SELECT event_type, client_occurred_at, server_received_at, longitude, latitude,
                       accuracy_meters, evidence_status, resume_reason, id, photo_required, photo_object_key IS NOT NULL AS has_photo
                  FROM sales_punch_event
                 WHERE tenant_id=? AND work_day_id=?
                 ORDER BY server_received_at ASC, created_at ASC, id ASC
                """,
                (rs, row) ->
                        new PunchEventRow(
                                rs.getString("event_type"),
                                instant(rs.getTimestamp("client_occurred_at")),
                                instant(rs.getTimestamp("server_received_at")),
                                rs.getBigDecimal("longitude"),
                                rs.getBigDecimal("latitude"),
                                rs.getBigDecimal("accuracy_meters"),
                                rs.getString("evidence_status"), rs.getString("resume_reason"), uuid(rs, "id"),
                                rs.getObject("photo_required") == null ? null : rs.getBoolean("photo_required"), rs.getBoolean("has_photo")),
                bin(tenantId),
                bin(workDayId));
    }

    @Override
    public int incrementWorkDayVersion(UUID tenantId, UUID workDayId) {
        return jdbc.update(
                """
                UPDATE sales_work_day
                   SET version=version+1, updated_at=UTC_TIMESTAMP(6)
                 WHERE tenant_id=? AND id=?
                """,
                bin(tenantId),
                bin(workDayId));
    }

    private static String workDaySql(String predicate) {
        return workDaySelect()
                + """
                   WHERE d.tenant_id=? AND d.sales_profile_id=? AND
                  """
                + " "
                + predicate
                + "\n ORDER BY d.business_date DESC LIMIT 1";
    }

    /** 多次重新签到会产生多个定位会话；月历和当日卡片都展示累计采样事实。 */
    private static String workDaySelect() {
        return """
SELECT d.id, d.employee_id, d.hr_employee_id, d.sales_profile_id, d.business_date, d.timezone_id,
       d.field_policy_version_id, d.status, d.checked_in_at, d.checked_out_at,
       d.verified_work_minutes, d.evidence_quality,
       (SELECT session.id FROM sales_location_session session
         WHERE session.tenant_id=d.tenant_id AND session.work_day_id=d.id
         ORDER BY session.created_at DESC LIMIT 1) AS location_session_id,
       COALESCE((SELECT SUM(session.point_count) FROM sales_location_session session
         WHERE session.tenant_id=d.tenant_id AND session.work_day_id=d.id), 0)
         AS location_point_count,
       COALESCE((SELECT SUM(session.interruption_count) FROM sales_location_session session
         WHERE session.tenant_id=d.tenant_id AND session.work_day_id=d.id), 0)
         AS interruption_count
  FROM sales_work_day d
""";
    }

    private static WorkDaySnapshot snapshot(ResultSet rs) throws SQLException {
        return new WorkDaySnapshot(
                uuid(rs, "id"),
                uuid(rs, "employee_id"),
                uuid(rs, "sales_profile_id"),
                rs.getObject("business_date", LocalDate.class),
                rs.getString("timezone_id"),
                uuid(rs, "field_policy_version_id"),
                rs.getString("status"),
                instant(rs.getTimestamp("checked_in_at")),
                instant(rs.getTimestamp("checked_out_at")),
                uuid(rs, "location_session_id"),
                rs.getInt("location_point_count"),
                rs.getInt("interruption_count"),
                rs.getInt("verified_work_minutes"),
                rs.getString("evidence_quality"), rs.getObject("hr_employee_id", Long.class));
    }

    private static UUID uuid(ResultSet rs, String column) throws SQLException {
        return SalesUuidCodec.decode(rs.getBytes(column));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static byte[] bin(UUID value) {
        return SalesUuidCodec.encode(value);
    }
}
