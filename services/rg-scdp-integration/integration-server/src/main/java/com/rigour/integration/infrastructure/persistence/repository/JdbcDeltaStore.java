package com.rigour.integration.infrastructure.persistence.repository;

import com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.integration.application.service.wecom.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import static com.rigour.integration.application.service.wecom.ScopeConfig.hash;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcDeltaStore implements DeltaStore {
    private final JdbcTemplate db;
    private final EventEnvelope crypto;
    public JdbcDeltaStore(JdbcTemplate db,EventEnvelope crypto){this.db=db;this.crypto=crypto;}
    private static String identity(Domain d){return hash(List.of(d.corpId(),d.agentId(),d.identityScope()));}
    private static String aad(Domain d,Ticket ticket,String digest){
        return "delta/"+d.tenant()+"/"+d.key()+"/"+ticket.message().eventId()+"/"+digest;
    }
    @Override public Stamp before(Domain d,String external){
        String key=identity(d),customer=hash(List.of(key,external));
        var seen=db.query("""
                SELECT version,arrivals FROM wecom_observation WHERE tenant_id=? AND identity_key=? AND external_key=?
                """,(r,i)->new Stamp(key,customer,r.getLong(1),r.getLong(2)),d.tenant(),key,customer);
        return seen.isEmpty()?new Stamp(key,customer,0,0):seen.getFirst();
    }
    @Override public Command pending(Domain d,Ticket t){
        var prior=db.query("""
                SELECT content_hash,key_version,ciphertext FROM wecom_delta_outbox
                WHERE tenant_id=? AND scope_key=? AND delivery_id=? AND event_id=?
                """,(r,i)->crypto.open(r.getString(2),aad(d,t,r.getString(1)),r.getBytes(3),Command.class),
                d.tenant(),d.key(),t.message().eventId().toString(),t.origin().toString());
        return prior.isEmpty()?null:prior.getFirst();
    }
    private boolean holds(Domain d,Ticket t,boolean lock){
        var m=t.message();
        String sql=t.refresh()?"""
                SELECT j.job_id FROM wecom_refresh_request j JOIN wecom_event_inbox e
                ON e.tenant_id=j.tenant_id AND e.event_id=j.event_id
                WHERE j.tenant_id=? AND j.scope_key=? AND j.job_id=? AND j.event_id=? AND j.lease_id=?
                AND j.state='PROCESSING' AND j.lease_until>UTC_TIMESTAMP(6) AND j.generation=? AND j.binding_revision=?
                AND e.state='BLOCKED' AND e.error_code IN ('UNRESOLVED','REFRESH_REQUIRED')
                """:"""
                SELECT event_id FROM wecom_event_inbox WHERE tenant_id=? AND scope_key=? AND event_id=?
                AND event_id=? AND lease_id=? AND state='PROCESSING' AND lease_until>UTC_TIMESTAMP(6)
                AND generation=? AND binding_revision=?
                """;
        return db.queryForList(sql+(lock?" FOR UPDATE":""),d.tenant(),d.key(),m.eventId().toString(),
                t.origin().toString(),t.lease().toString(),m.subject().generation(),m.subject().bindingRevision()).size()==1;
    }
    @Override public boolean owns(Domain d,Ticket t){return holds(d,t,false);}
    @Override public Command freeze(Domain d,Ticket t,Stamp prior,CustomerFactV2 fact,String version){
        if(!holds(d,t,true) || !identity(d).equals(prior.identity())
                || !hash(List.of(prior.identity(),fact.externalUserId())).equals(prior.customer()))return null;
        var m=t.message();
        var q=m.subject();
        var names=db.queryForList("""
                SELECT s.employee_name FROM wecom_scope_head h JOIN wecom_scope_member s
                ON s.tenant_id=h.tenant_id AND s.run_id=h.last_success_run
                WHERE h.tenant_id=? AND h.scope_key=? AND h.generation=? AND h.paused=0
                AND h.latest_attempt=h.last_success_run AND s.employee_id=? AND s.user_key=CAST(? AS BINARY)
                AND s.binding_revision=? AND s.reason='ALIGNED' FOR SHARE
                """,String.class,d.tenant(),d.key(),q.generation(),q.employeeId(),q.userid(),q.bindingRevision());
        if(names.size()!=1 || !ScopeConfig.identifier(names.getFirst()) || names.getFirst().length()>100)return null;
        db.update("""
                INSERT INTO wecom_observation(tenant_id,identity_key,external_key) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE version=version
                """,d.tenant(),prior.identity(),prior.customer());
        if(db.update("""
                UPDATE wecom_observation SET version=version+1 WHERE tenant_id=? AND identity_key=? AND external_key=?
                AND version=? AND arrivals=?
                """,d.tenant(),prior.identity(),prior.customer(),prior.version(),prior.arrivals())!=1)return null;
        var command=new Command(m,t.origin(),t.refresh()?m.eventId():UUID.randomUUID(),names.getFirst(),m.streamSeq(),
                prior.version()+1,Instant.ofEpochMilli(System.currentTimeMillis()),fact.presence(),"FOLLOW_USER",fact);
        var digest=hash(command);
        var sealed=crypto.seal(version,aad(d,t,digest),command);
        db.update("""
                INSERT INTO wecom_delta_outbox(tenant_id,delivery_id,event_id,scope_key,identity_key,external_key,
                version,content_hash,key_version,ciphertext,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))
                """,d.tenant(),m.eventId().toString(),t.origin().toString(),d.key(),prior.identity(),prior.customer(),
                command.observationVersion(),digest,version,sealed);
        return command;
    }
    @Override public void acknowledge(Domain d,Ticket t){
        db.update("""
                UPDATE wecom_delta_outbox SET acknowledged_at=COALESCE(acknowledged_at,UTC_TIMESTAMP(6))
                WHERE tenant_id=? AND scope_key=? AND delivery_id=? AND event_id=?
                """,d.tenant(),d.key(),t.message().eventId().toString(),t.origin().toString());
    }
    @Override public Job claim(Domain d){
        UUID lease=UUID.randomUUID();
        var jobs=db.query("""
                SELECT j.job_id,j.event_id,j.generation,j.binding_revision,e.stream_seq,e.event_time,e.payload_digest,
                e.key_version,e.ciphertext,j.attempt,e.change_type FROM wecom_refresh_request j JOIN wecom_event_inbox e
                ON e.tenant_id=j.tenant_id AND e.event_id=j.event_id
                WHERE j.tenant_id=? AND j.scope_key=? AND e.identity_key=? AND e.state='BLOCKED'
                AND e.error_code IN ('UNRESOLVED','REFRESH_REQUIRED')
                AND ((j.state IN ('WAITING_CONSUMER','RETRY') AND j.next_attempt_at<=UTC_TIMESTAMP(6))
                OR (j.state='PROCESSING' AND j.lease_until<=UTC_TIMESTAMP(6)))
                ORDER BY j.next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED
                """,(r,i)->new Job(UUID.fromString(r.getString(1)),UUID.fromString(r.getString(2)),lease,r.getLong(3),
                r.getLong(4),r.getLong(5),r.getLong(6),r.getString(11),r.getString(7),r.getString(8),r.getBytes(9),r.getInt(10)+1),
                d.tenant(),d.key(),identity(d));
        if(jobs.isEmpty())return null;
        var j=jobs.getFirst();
        if(j.attempts()>6){
            db.update("UPDATE wecom_refresh_request SET state='DEAD',error_code='EXPIRED',lease_id=NULL,lease_until=NULL WHERE tenant_id=? AND job_id=?",
                    d.tenant(),j.id().toString());
            return null;
        }
        db.update("""
                UPDATE wecom_refresh_request SET attempt=attempt+1,state='PROCESSING',lease_id=?,
                lease_until=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND WHERE tenant_id=? AND job_id=?
                """,lease.toString(),d.tenant(),j.id().toString());
        return j;
    }
    @Override public void finish(Domain d,Job j,String result,int delay){
        var status=switch(result){
            case "APPLIED" -> "APPLIED";
            case "TEMPORARY","REFRESH_REQUIRED" -> j.attempts()>=6?"DEAD":"RETRY";
            default -> "BLOCKED";
        };
        if("APPLIED".equals(status)){
            var current=db.queryForList("""
                    SELECT h.generation FROM wecom_scope_head h JOIN wecom_scope_notice n
                    USING(tenant_id,scope_key,generation)
                    WHERE h.tenant_id=? AND h.scope_key=? AND h.generation=? AND h.paused=0
                    AND h.last_success_run=h.latest_attempt AND n.acknowledged_at IS NOT NULL AND n.paused=0 FOR SHARE
                    """,d.tenant(),d.key(),j.generation());
            if(current.isEmpty()){status="BLOCKED";result="REVOKED";}
        }
        db.update("""
                UPDATE wecom_refresh_request SET state=?,error_code=?,lease_id=NULL,lease_until=NULL,
                next_attempt_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6))
                WHERE tenant_id=? AND scope_key=? AND job_id=? AND lease_id=? AND state='PROCESSING'
                AND lease_until>UTC_TIMESTAMP(6)
                """,status,status.equals(result)?null:result,delay,d.tenant(),d.key(),j.id().toString(),j.lease().toString());
    }
}
