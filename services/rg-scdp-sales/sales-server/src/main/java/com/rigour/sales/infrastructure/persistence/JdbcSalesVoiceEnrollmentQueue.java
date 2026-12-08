package com.rigour.sales.infrastructure.persistence;

import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.decode;
import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.encode;

import com.rigour.sales.api.v1.SalesVoiceProfileApi.EnrollmentStatus;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentClient.Enrollment;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentQueue;
import com.rigour.sales.application.port.out.SalesVoiceProfileRepository;
import com.rigour.shared.audit.AuditEvent;
import com.rigour.shared.audit.AuditSink;
import com.rigour.shared.core.exception.StateConflictException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcSalesVoiceEnrollmentQueue implements SalesVoiceEnrollmentQueue {
    private static final String STATES = """
            SELECT j.request_id,j.status,j.message,j.due_at,j.expected_revision,j.audio_hash,p.revision
              FROM sales_voice_profile p LEFT JOIN sales_voice_enrollment_job j
                ON j.tenant_id=p.tenant_id AND j.sales_profile_id=p.sales_profile_id
             WHERE p.tenant_id=? AND p.sales_profile_id=?
            """;
    private static final String OWN_LEASE = " WHERE id=? AND lease_id=? AND status='PROCESSING'";
    private final JdbcTemplate jdbc;
    private final SalesVoiceProfileRepository profiles;
    private final AuditSink audit;

    public JdbcSalesVoiceEnrollmentQueue(JdbcTemplate jdbc, SalesVoiceProfileRepository profiles, AuditSink audit) {
        this.jdbc = jdbc;
        this.profiles = profiles;
        this.audit = audit;
    }

    private static EnrollmentStatus status(ResultSet row) throws SQLException {
        long current = row.getLong("revision");
        String state = row.getString("status");
        if (state == null) return new EnrollmentStatus(null, "NONE", null, null, current);
        long revision = row.getLong("expected_revision");
        long validAt = "SUCCEEDED".equals(state) ? revision + 1 : revision;
        if (current != validAt) state = "CANCELLED";
        String message = "REJECTED".equals(state) ? row.getString("message") : null;
        Instant next = "RETRYING".equals(state) ? row.getTimestamp("due_at").toInstant() : null;
        return new EnrollmentStatus(row.getString("request_id"), state, message, next, revision);
    }

    @Override
    public EnrollmentStatus latest(UUID tenant, UUID profile) {
        return jdbc.query(STATES + " ORDER BY j.id DESC LIMIT 1", (r,n) -> status(r),
                encode(tenant), encode(profile)).stream().findFirst().orElse(new EnrollmentStatus(null,"NONE",null,null,0));
    }

    @Override
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public EnrollmentStatus submit(UUID tenant, UUID profile, UUID actor, String name, long revision,
                                   String requestId, byte[] audio, Instant now) {
        // Serialize requests with legacy register/delete, including the first registration (revision 0).
        jdbc.update("""
                INSERT INTO sales_voice_profile(tenant_id,sales_profile_id,employee_name,updated_at) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE sales_profile_id=sales_profile_id
                """, encode(tenant), encode(profile), name, Timestamp.from(now));
        long current = lockRevision(tenant, profile);
        byte[] hash = sha256(audio);
        var previous = jdbc.query(STATES + " AND j.request_id=?", (r,n) -> {
            if (revision != r.getLong("expected_revision") || !Arrays.equals(hash, r.getBytes("audio_hash")))
                throw new StateConflictException("此登记编号已用于另一份录音，请刷新登记状态");
            return status(r);
        }, encode(tenant), encode(profile), requestId);
        if (!previous.isEmpty()) return previous.getFirst();
        if (current != revision) throw new StateConflictException("声音登记已变化，请刷新后重试");
        if (jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sales_voice_enrollment_job WHERE tenant_id=? AND sales_profile_id=?
                   AND status IN ('QUEUED','RETRYING','PROCESSING'))
                """, Boolean.class, encode(tenant), encode(profile)))
            throw new StateConflictException("已有一份声音登记正在处理，请刷新登记状态");
        jdbc.update("""
                INSERT INTO sales_voice_enrollment_job(tenant_id,sales_profile_id,actor_id,employee_name,request_id,
                       expected_revision,audio_hash,audio,status,due_at,submitted_at)
                VALUES(?,?,?,?,?,?,?,?,'QUEUED',?,?)
                """, encode(tenant), encode(profile), encode(actor), name, requestId, revision,
                hash, audio, Timestamp.from(now), Timestamp.from(now));
        return new EnrollmentStatus(requestId, "QUEUED", null, null, revision);
    }

    private long lockRevision(UUID tenant, UUID profile) {
        return jdbc.queryForObject("SELECT revision FROM sales_voice_profile WHERE tenant_id=? AND sales_profile_id=? FOR UPDATE",
                Long.class, encode(tenant), encode(profile));
    }

    @Override
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Optional<Job> claim(Instant now) {
        UUID lease = UUID.randomUUID();
        var jobs = jdbc.query("""
                SELECT id,tenant_id,sales_profile_id,actor_id,employee_name,request_id,expected_revision,attempts,audio,submitted_at
                  FROM sales_voice_enrollment_job WHERE status IN ('QUEUED','PROCESSING','RETRYING') AND due_at<=?
                 ORDER BY due_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (r,n) -> new Job(r.getLong(1), decode(r.getBytes(2)), decode(r.getBytes(3)), decode(r.getBytes(4)),
                r.getString(5), r.getString(6), r.getLong(7), r.getInt(8), lease, r.getBytes(9), r.getTimestamp(10).toInstant()), Timestamp.from(now));
        if (jobs.isEmpty()) return Optional.empty();
        Job job = jobs.getFirst();
        jdbc.update("""
                UPDATE sales_voice_enrollment_job SET status='PROCESSING',attempts=LEAST(attempts+1,100),
                       due_at=?,lease_id=? WHERE id=?
                """, Timestamp.from(now.plus(Duration.ofMinutes(8))), encode(lease), job.id());
        return Optional.of(job);
    }

    @Override
    @Transactional
    public void complete(Job job, Enrollment voice, Instant now) {
        // Same lock order as submit, synchronous registration and deletion. Discard expired/superseded results.
        if (lockRevision(job.tenant(), job.profile()) != job.revision()) return;
        int changed = jdbc.update("UPDATE sales_voice_enrollment_job SET status='SUCCEEDED',audio=NULL,lease_id=NULL" + OWN_LEASE,
                job.id(), encode(job.lease()));
        if (changed == 0) return;
        var result = profiles.save(job.tenant(), job.profile(), job.name(), job.revision(), voice, job.submittedAt(), now);
        audit.append(new AuditEvent(job.tenant().toString(), job.requestId(), job.actor().toString(),
                "SALES_VOICE_REGISTERED", "SALES_PROFILE", job.profile().toString(),
                Map.of("revision", Long.toString(result.revision())), now.atOffset(ZoneOffset.UTC)));
    }

    @Override
    public void retry(Job job, Instant nextAttempt) {
        jdbc.update("UPDATE sales_voice_enrollment_job SET status='RETRYING',due_at=?,lease_id=NULL" + OWN_LEASE,
                Timestamp.from(nextAttempt), job.id(), encode(job.lease()));
    }

    @Override
    public void reject(Job job, String reason) {
        jdbc.update("UPDATE sales_voice_enrollment_job SET status='REJECTED',message=?,audio=NULL,lease_id=NULL" + OWN_LEASE,
                reason, job.id(), encode(job.lease()));
    }

    private static byte[] sha256(byte[] data) {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
