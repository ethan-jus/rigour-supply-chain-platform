package com.rigour.sales.infrastructure.persistence;

import com.rigour.sales.application.port.out.SalesFieldworkReviewRepository;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.*;

@Repository
public class JdbcPunchDeviceReview implements com.rigour.sales.application.port.out.PunchDeviceRegistry {
    private final JdbcTemplate jdbc;
    private final SalesFieldworkReviewRepository cases;
    private final Clock clock;
    private final tools.jackson.databind.ObjectMapper json;

    public JdbcPunchDeviceReview(JdbcTemplate jdbc, SalesFieldworkReviewRepository cases, Clock clock, tools.jackson.databind.ObjectMapper json) {
        this.jdbc = jdbc;
        this.cases = cases;
        this.clock = clock;
        this.json = json;
    }

    private record Punch(UUID id, UUID tenant, UUID profile, UUID day, LocalDate date, String action, String hash, Instant received) {}
    private record Binding(UUID profile, String hash, UUID anchor) {}
    private static final String EVENTS = """
            FROM sales_punch_event e JOIN sales_work_day d ON d.tenant_id=e.tenant_id AND d.id=e.work_day_id
            """;
    private static final String PUNCH = """
            SELECT e.id,e.tenant_id,d.sales_profile_id,d.id,d.business_date,e.event_type,e.device_id_hash,e.server_received_at
            """ + EVENTS;

    private Punch punch(String where, Object... args) {
        return jdbc.query(PUNCH + where, (r,n) -> new Punch(decode(r.getBytes(1)), decode(r.getBytes(2)), decode(r.getBytes(3)),
                decode(r.getBytes(4)), r.getObject(5,LocalDate.class), r.getString(6), r.getString(7), r.getTimestamp(8).toInstant()), args)
                .stream().findFirst().orElse(null);
    }

    private Binding binding(UUID tenant, String field, Object value, Instant at) {
        String sql = """
                SELECT sales_profile_id,device_hash,anchor_punch_id FROM sales_punch_device_binding
                WHERE tenant_id=? AND %s=? AND effective_from<=? AND (effective_to IS NULL OR effective_to>?)
                """.formatted(field);
        return jdbc.query(sql,
                (r,n)->new Binding(decode(r.getBytes(1)),r.getString(2),decode(r.getBytes(3))),
                encode(tenant),value,Timestamp.from(at),Timestamp.from(at)).stream().findFirst().orElse(null);
    }

    private static final String SEEN = " WHERE e.tenant_id=? AND e.device_id_hash=? AND e.id<>? "
            + " AND (e.server_received_at<? OR (e.server_received_at=? AND e.id<?) OR e.device_review_state<>'PENDING') ";
    private Object[] seenArgs(Punch p, Object... additional) {
        var args = new java.util.ArrayList<Object>(java.util.List.of(encode(p.tenant),p.hash,encode(p.id),
                Timestamp.from(p.received),Timestamp.from(p.received),encode(p.id)));
        args.addAll(java.util.List.of(additional));
        return args.toArray();
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public boolean next() {
        if (jdbc.queryForList("SELECT id FROM sales_punch_device_review_lock WHERE id=1 FOR UPDATE SKIP LOCKED",Integer.class).isEmpty()) return false;
        Punch p = punch(" WHERE e.device_review_state='PENDING' ORDER BY e.server_received_at,e.id LIMIT 1");
        if (p == null) return false;
        var own = binding(p.tenant,"sales_profile_id",encode(p.profile),p.received);
        var owner = binding(p.tenant,"device_hash",p.hash,p.received);
        Punch peer = punch(SEEN + " AND d.business_date=? AND d.sales_profile_id<>? ORDER BY e.server_received_at DESC,e.id DESC LIMIT 1",
                seenArgs(p,p.date,encode(p.profile)));
        UUID related = peer == null ? null : peer.id;
        String state, title = null;
        if (owner != null && !owner.profile.equals(p.profile)) {
            state = "DEVICE_OTHER_OWNER";
            title = "使用他人常用设备打卡";
            if (peer == null || !peer.profile.equals(owner.profile)) related = owner.anchor;
        } else if (peer != null) {
            state = "DEVICE_SHARED";
            title = "同一设备当日多账号打卡";
        } else if (own != null && !own.hash.equals(p.hash)) {
            state = "DEVICE_UNUSUAL";
            title = "非常用设备打卡";
        } else if (own != null) {
            state = "USUAL";
        } else if ("CHECK_IN".equals(p.action) && eligible(p)) {
            bind(p,p.received,null,null);
            state = "USUAL";
        } else {
            state = "OBSERVING";
        }
        String expected = own == null ? null : own.hash;
        jdbc.update("""
                UPDATE sales_punch_event SET device_review_state=?,expected_device_hash=?,device_peer_punch_id=?,device_shared_today=?
                WHERE tenant_id=? AND id=? AND device_review_state='PENDING'
                """,state,expected,encode(related),peer!=null,encode(p.tenant),encode(p.id));
        if (title != null) {
            var actual = WorkbenchInstallation.number(p.tenant,p.hash);
            var usual = WorkbenchInstallation.number(p.tenant,expected);
            // Only the subject's own references go in case JSON. Peer identity is resolved under management scope on read.
            var snapshot = json.createObjectNode().put("punchId",p.id.toString()).put("deviceNumber",actual)
                    .put("usualNumber",usual).put("sharedToday",peer!=null);
            cases.detect(p.tenant,p.profile,p.day,null,"punch-device:"+p.id,state,title,snapshot.toString(),clock.instant());
        }
        return true;
    }

    private boolean eligible(Punch p) {
        boolean anotherDay = jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + EVENTS + SEEN +
                " AND d.sales_profile_id=? AND d.business_date<>? AND e.event_type='CHECK_IN')",Boolean.class,seenArgs(p,encode(p.profile),p.date));
        if (!anotherDay) return false;
        boolean previouslyShared = jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + EVENTS + SEEN +
                " AND d.sales_profile_id<>?)",Boolean.class,seenArgs(p,encode(p.profile)));
        if (previouslyShared) return false;
        return !jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sales_punch_device_binding WHERE tenant_id=? AND
                    (sales_profile_id=? OR device_hash=?) AND (effective_to IS NULL OR effective_to>?))
                """,Boolean.class,encode(p.tenant),encode(p.profile),p.hash,Timestamp.from(p.received));
    }

    private void bind(Punch p, Instant at, UUID actor, String reason) {
        jdbc.update("""
                INSERT INTO sales_punch_device_binding
                (id,tenant_id,sales_profile_id,device_hash,anchor_punch_id,effective_from,source,actor_id,reason)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,encode(UUID.randomUUID()),encode(p.tenant),encode(p.profile),p.hash,encode(p.id),
                Timestamp.from(at),actor==null?"OBSERVED":"CONFIRMED",encode(actor),reason);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void confirm(UUID tenant, UUID profile, UUID punchId, UUID actor, String reason, String previousNumber) {
        if (reason == null || reason.isBlank() || reason.length()>500) throw new RequestValidationException("请填写换机核实依据（最多500字）");
        jdbc.queryForObject("SELECT id FROM sales_punch_device_review_lock WHERE id=1 FOR UPDATE",Integer.class);
        var p = punch(" WHERE e.tenant_id=? AND d.sales_profile_id=? AND e.id=?",encode(tenant),encode(profile),encode(punchId));
        if (p==null || !WorkbenchInstallation.collected(p.hash)) throw new RequestValidationException("该打卡缺少设备编号");
        Instant now = clock.instant();
        var owner = binding(tenant,"device_hash",p.hash,now);
        if (owner!=null && !owner.profile.equals(profile)) throw new RequestValidationException("该设备已有其他常用人，请先核实原归属");
        if (owner!=null) return;
        var current = binding(tenant,"sales_profile_id",encode(profile),now);
        if (!java.util.Objects.equals(previousNumber,current == null ? null : WorkbenchInstallation.number(tenant,current.hash)))
            throw new RequestValidationException("常用设备已变更，请刷新后核实");
        jdbc.update("UPDATE sales_punch_device_binding SET effective_to=? WHERE tenant_id=? AND sales_profile_id=? AND active_slot=1",
                Timestamp.from(now),encode(tenant),encode(profile));
        bind(p,now,actor,reason.strip());
    }
}
