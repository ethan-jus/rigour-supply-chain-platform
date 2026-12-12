package com.rigour.sales.infrastructure.persistence;

import com.rigour.sales.api.v1.model.SalesFieldworkEvidenceModels.*;
import com.rigour.sales.application.port.out.SalesFieldworkEvidenceRepository;
import com.rigour.sales.application.port.out.SalesManagementDirectory.Access;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

@Repository
public class JdbcSalesFieldworkEvidenceRepository implements SalesFieldworkEvidenceRepository {
    private final JdbcTemplate jdbc;
    public JdbcSalesFieldworkEvidenceRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    @Override public List<DeviceEvent> devices(UUID tenant, UUID profile, UUID day) {
        return jdbc.query("""
            SELECT e.id,IF(e.resume_reason IS NULL,e.event_type,'RESUME'),e.client_occurred_at,e.server_received_at,e.device_id_hash,
                (SELECT MIN(old.server_received_at) FROM sales_punch_event old
                 JOIN sales_work_day previous ON previous.tenant_id=old.tenant_id AND previous.id=old.work_day_id
                 WHERE old.tenant_id=e.tenant_id AND previous.sales_profile_id=d.sales_profile_id AND old.device_id_hash=e.device_id_hash
                   AND old.server_received_at<=e.server_received_at) first_seen,
                e.evidence_status,e.device_review_state,e.expected_device_hash,e.device_shared_today,
                LEFT(SHA2(NULLIF(TRIM(e.device_id_hash),''),256),16) legacy_reference
            FROM sales_punch_event e JOIN sales_work_day d ON d.tenant_id=e.tenant_id AND d.id=e.work_day_id
            WHERE e.tenant_id=? AND d.sales_profile_id=? AND e.work_day_id=?
            ORDER BY e.server_received_at,e.id
            """,(r,n)->new DeviceEvent(uuid(r.getBytes(1)),r.getString(2),at(r.getTimestamp(3)),at(r.getTimestamp(4)),
                    WorkbenchInstallation.collected(r.getString(5)) ? WorkbenchInstallation.number(tenant,r.getString(5)) : r.getString(11),
                    at(r.getTimestamp(6)),r.getString(7),r.getString(8)==null && r.getString(11)!=null ? "LEGACY" : r.getString(8),
                    WorkbenchInstallation.number(tenant,r.getString(9)),r.getBoolean(10)),bin(tenant),bin(profile),bin(day));
    }

    @Override public Optional<String> currentUsual(UUID tenant, UUID profile) {
        return jdbc.query("SELECT device_hash FROM sales_punch_device_binding WHERE tenant_id=? AND sales_profile_id=? AND active_slot=1",
                (r,n)->WorkbenchInstallation.number(tenant,r.getString(1)),bin(tenant),bin(profile)).stream().findFirst();
    }
    @Override public Optional<PunchRecord> punch(UUID tenant, UUID id) {
        return jdbc.query("""
                SELECT d.sales_profile_id,e.id,p.hr_employee_code,IF(e.resume_reason IS NULL,e.event_type,'RESUME'),e.device_id_hash,
                    e.client_occurred_at,e.server_received_at,e.photo_object_key IS NOT NULL,e.longitude,e.latitude,e.device_peer_punch_id
                FROM sales_punch_event e JOIN sales_work_day d ON d.tenant_id=e.tenant_id AND d.id=e.work_day_id
                JOIN sales_profile p ON p.tenant_id=d.tenant_id AND p.id=d.sales_profile_id
                WHERE e.tenant_id=? AND e.id=?
                """,(r,n)->new PunchRecord(uuid(r.getBytes(1)),uuid(r.getBytes(2)),r.getString(3),r.getString(4),
                    WorkbenchInstallation.number(tenant,r.getString(5)),at(r.getTimestamp(6)),at(r.getTimestamp(7)),
                    r.getBoolean(8),r.getBigDecimal(9),r.getBigDecimal(10),uuid(r.getBytes(11))),bin(tenant),bin(id)).stream().findFirst();
    }

    private static final String CAPTURE="""
        SELECT v.id,v.sales_profile_id,v.work_day_id,COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR)),v.crm_store_id,v.crm_visit_id,
            s.store_name,v.checked_in_at,v.checked_out_at,v.status,v.result_note,v.contact_outcome,v.intention_level
        """;
    private static final String FROM="""
        FROM sales_visit v LEFT JOIN sales_work_day d ON d.tenant_id=v.tenant_id AND d.id=v.work_day_id
        JOIN sales_profile p ON p.tenant_id=v.tenant_id AND p.id=v.sales_profile_id
        LEFT JOIN sales_visit_target_snapshot s ON s.tenant_id=v.tenant_id AND s.visit_id=v.id
        """;
    @Override public Optional<Capture> capture(UUID tenant, UUID visit) {
        return jdbc.query(CAPTURE+FROM+" WHERE v.tenant_id=? AND v.id=?",(r,n)->capture(r),bin(tenant),bin(visit)).stream().findFirst();
    }
    @Override public VisitHistory history(UUID tenant,Capture current,Access scope,int page,int size,boolean throughVisit) {
        // Only the formal CRM store identity is comparable; legacy names/UUIDs are never guessed.
        if(current.crmStoreId()==null || current.checkedInAt()==null)
            return new VisitHistory(false,current,0,0,0,0,0,0,List.of(),0,page,size,null,null);
        var since = current.businessDate().minusDays(29);
        var currentTime = Timestamp.from(current.checkedInAt());
        var args = new ArrayList<Object>(List.of(bin(tenant), current.crmStoreId(), current.businessDate()));
        var where = new StringBuilder(
                " WHERE v.tenant_id=? AND v.crm_store_id=? AND COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))<=? AND v.status<>'CANCELLED'");
        if (!throughVisit) {
            where.append(" AND COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=? AND v.checked_in_at<?");
            args.add(since);
            args.add(currentTime);
        } else {
            where.append(" AND (v.checked_in_at<? OR (v.checked_in_at=? AND v.id<?))");
            args.addAll(List.of(currentTime, currentTime, bin(current.visitId())));
        }
        if(!scope.all()) {
            if(scope.employeeCodes().isEmpty()) where.append(" AND 1=0");
            else {where.append(" AND p.hr_employee_code IN (").append(String.join(",",Collections.nCopies(scope.employeeCodes().size(),"?"))).append(")");args.addAll(scope.employeeCodes());}
        }
        var profile = bin(current.salesProfileId());
        var week = current.businessDate().minusDays(6);
        var countArgs = new ArrayList<Object>(List.of(profile, week, profile, week, profile, since,
                profile, since, since, since, profile));
        countArgs.addAll(args);
        long[] counts = jdbc.queryForObject("""
            SELECT COALESCE(SUM(v.sales_profile_id=? AND COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=?),0),
                COUNT(DISTINCT IF(v.sales_profile_id=? AND COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=?,COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR)),NULL)),
                COALESCE(SUM(v.sales_profile_id=? AND COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=?),0),
                COUNT(DISTINCT IF(v.sales_profile_id=? AND COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=?,COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR)),NULL)),
                COALESCE(SUM(COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=?),0),
                COUNT(DISTINCT IF(COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR))>=?,COALESCE(d.business_date,DATE(v.checked_in_at+INTERVAL 8 HOUR)),NULL)),
                COALESCE(SUM(v.sales_profile_id=?),0), COUNT(*)
            """ + FROM + where,
                (r,n) -> new long[]{r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                        r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8)},
                countArgs.toArray());
        args.add(size);
        args.add((page-1)*size);
        String tieOrder = throughVisit ? " DESC" : "";
        var rows = jdbc.query(CAPTURE + FROM + where + " ORDER BY v.checked_in_at DESC,v.id" + tieOrder + " LIMIT ? OFFSET ?",
                (r,n) -> capture(r),args.toArray());
        return new VisitHistory(true,current,counts[0],counts[1],counts[2],counts[3],counts[4],counts[5],
                rows,counts[7],page,size,throughVisit ? counts[6] : null,throughVisit ? counts[7] : null);
    }
    private static Capture capture(ResultSet r) throws SQLException {
        return new Capture(uuid(r.getBytes(1)),uuid(r.getBytes(2)),uuid(r.getBytes(3)),r.getObject(4,LocalDate.class),
                (Long)r.getObject(5),(Long)r.getObject(6),r.getString(7),at(r.getTimestamp(8)),at(r.getTimestamp(9)),r.getString(10),r.getString(11),r.getString(12),r.getString(13));
    }
    private static byte[] bin(UUID id) {return SalesUuidCodec.encode(id);}
    private static UUID uuid(byte[] id) {return SalesUuidCodec.decode(id);}
    private static Instant at(Timestamp value) {return value==null?null:value.toInstant();}
}
