package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.application.port.out.WecomFence;
import com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
@Transactional
public class JdbcWecomFence implements WecomFence {
    private final JdbcTemplate db;
    public JdbcWecomFence(JdbcTemplate db){this.db=db;}
    private static StateConflictException rejected(){return new StateConflictException("企微授权已变化，请重新核对");}

    private void invalidate(Notice n){
        db.update("""
                DELETE e FROM crm_wecom_read_employee e JOIN crm_wecom_fence f USING(tenant_id,scope_key)
                JOIN crm_wecom_read_head h USING(tenant_id,scope_key)
                WHERE e.tenant_id=? AND e.scope_key=? AND (f.paused=1 OR h.generation<>f.generation)
                """,n.tenantId(),n.scopeKey());
        db.update("""
                UPDATE crm_wecom_read_head h JOIN crm_wecom_fence f USING(tenant_id,scope_key)
                SET h.expires_ms=0 WHERE h.tenant_id=? AND h.scope_key=? AND (f.paused=1 OR h.generation<>f.generation)
                """,n.tenantId(),n.scopeKey());
    }
    @Override public void receive(Notice n){
        db.update("INSERT INTO crm_wecom_cutover VALUES(?,1) ON DUPLICATE KEY UPDATE fenced=1",n.tenantId());
        db.update("""
                INSERT INTO crm_wecom_fence VALUES(?,?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE
                paused=IF(generation<?,?,IF(generation=? AND ?,1,paused)),
                generation=GREATEST(generation,?),updated_at=UTC_TIMESTAMP(6)
                """,n.tenantId(),n.scopeKey(),n.generation(),n.paused(),
                n.generation(),n.paused(),n.generation(),n.paused(),n.generation());
        invalidate(n);
        db.update("""
                DELETE g FROM crm_wecom_grant g JOIN crm_wecom_fence f USING(tenant_id,scope_key)
                WHERE g.tenant_id=? AND g.scope_key=? AND (f.paused=1 OR g.generation<>f.generation)
                """,n.tenantId(),n.scopeKey());
    }
    @Override @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void pause(Notice rejected){
        db.update("""
                UPDATE crm_wecom_fence SET paused=1,updated_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND scope_key=?
                AND generation<=?
                """,rejected.tenantId(),rejected.scopeKey(),rejected.generation());
        invalidate(rejected);
        db.update("DELETE FROM crm_wecom_grant WHERE tenant_id=? AND scope_key=? AND generation<=?",
                rejected.tenantId(),rejected.scopeKey(),rejected.generation());
    }
    @Override public void legacy(String tenant,Runnable operation){
        db.update("INSERT INTO crm_wecom_cutover VALUES(?,0) ON DUPLICATE KEY UPDATE fenced=fenced",tenant);
        if(db.queryForObject("SELECT fenced FROM crm_wecom_cutover WHERE tenant_id=? FOR UPDATE",Boolean.class,tenant))
            throw rejected();
        operation.run();
    }
    @Override public boolean locked(String tenant){
        return !db.queryForList("SELECT 1 FROM crm_wecom_fence WHERE tenant_id=? LIMIT 1",tenant).isEmpty();
    }
    @Override public void apply(Message m,Instant expires,String digest,Runnable operation){
        var q=m.subject();
        guard(q,m.scopeKey(),expires);
        if("SNAPSHOT".equals(m.changeType()) && !db.queryForList(
                "SELECT 1 FROM crm_wecom_snapshot_run WHERE tenant_id=? LIMIT 1",q.tenantId()).isEmpty())throw rejected();
        var prior=db.queryForList("""
                SELECT command_hash FROM crm_wecom_delivery WHERE tenant_id=? AND scope_key=? AND event_id=? FOR UPDATE
                """,String.class,q.tenantId(),m.scopeKey(),m.eventId().toString());
        if(!prior.isEmpty()){
            if(!prior.getFirst().equals(digest))throw rejected();
            return;
        }
        operation.run();
        if(!expires.isAfter(Instant.now()))throw rejected();
        db.update("INSERT INTO crm_wecom_delivery VALUES(?,?,?,?,UTC_TIMESTAMP(6))",
                q.tenantId(),m.scopeKey(),m.eventId().toString(),digest);
    }

    void guard(com.rigour.integration.api.v1.model.WecomScope.Request q,String scope,Instant expires){
        if(!expires.isAfter(Instant.now()) || db.queryForList("""
                SELECT generation FROM crm_wecom_fence WHERE tenant_id=? AND scope_key=? AND generation=? AND paused=0 FOR UPDATE
                """,q.tenantId(),scope,q.generation()).size()!=1)throw rejected();
        String key;
        try {
            key=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(q.employeeId().getBytes(StandardCharsets.UTF_8)));
        }catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        var versions=db.queryForList("""
                SELECT binding_revision FROM crm_wecom_grant WHERE tenant_id=? AND scope_key=? AND employee_key=?
                AND generation=? FOR UPDATE
                """,Long.class,q.tenantId(),scope,key,q.generation());
        if(!versions.isEmpty() && versions.getFirst()!=q.bindingRevision())throw rejected();
        db.update("""
                INSERT INTO crm_wecom_grant VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE expires_at=VALUES(expires_at)
                """,q.tenantId(),scope,key,q.generation(),q.bindingRevision(),LocalDateTime.ofInstant(expires,ZoneOffset.UTC));
        if(!expires.isAfter(Instant.now()))throw rejected();
    }
}
