package com.rigour.integration.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomRead.*;
import static com.rigour.integration.application.service.wecom.ScopeConfig.hash;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.application.service.wecom.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
public class JdbcReadGrantJournal implements ReadGrantPublisher.Journal {
    private final JdbcTemplate db;
    private final Environment env;
    private final EventEnvelope events;
    public JdbcReadGrantJournal(JdbcTemplate db,Environment env,EventEnvelope events){
        this.db=db;this.env=env;this.events=events;
    }
    private record Head(UUID verification,long observed,long generation,long sequence,int staff){}
    private record Member(String id,String code,String user,long revision){}
    private static final class Evidence {
        long high,watermark,full;
        boolean pending,deleted,unknown;
        final Set<String> gaps=new TreeSet<>();
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Batch issue(Domain d){
        String t=d.tenant(),key=d.key(),identity=hash(List.of(d.corpId(),d.agentId(),d.identityScope()));
        var rows=db.query("""
                SELECT h.last_success_run,s.started_at,h.generation,h.read_sequence,s.staff_count
                FROM wecom_scope_head h JOIN wecom_scope_run s ON s.tenant_id=h.tenant_id AND s.run_id=h.last_success_run
                JOIN wecom_scope_notice n ON n.tenant_id=h.tenant_id AND n.scope_key=h.scope_key AND n.generation=h.generation
                WHERE h.tenant_id=? AND h.scope_key=? AND h.paused=0 AND h.last_success_run=h.latest_attempt
                AND n.paused=0 AND n.acknowledged_at IS NOT NULL AND s.complete=1
                AND s.started_at>UTC_TIMESTAMP(6)-INTERVAL 900 SECOND
                AND (h.read_due IS NULL OR h.read_due<=UTC_TIMESTAMP(6)) FOR UPDATE SKIP LOCKED
                """,(rs,i)->new Head(UUID.fromString(rs.getString(1)),rs.getObject(2,LocalDateTime.class)
                .toInstant(ZoneOffset.UTC).toEpochMilli(),rs.getLong(3),rs.getLong(4)+1,rs.getInt(5)),t,key);
        if(rows.isEmpty())return null;
        var h=rows.getFirst();long now=System.currentTimeMillis(),expiry=Math.min(now+30000,h.observed()+900000);
        if(expiry<=now || h.observed()>now+1000)return null;
        db.update("""
                UPDATE wecom_scope_head SET read_sequence=?,read_due=TIMESTAMPADD(SECOND,13+FLOOR(RAND()*3),UTC_TIMESTAMP(6))
                WHERE tenant_id=? AND scope_key=?
                """,h.sequence(),t,key);
        var members=db.query("""
                SELECT m.employee_id,m.employee_code,m.userid,m.binding_revision FROM wecom_scope_member m
                JOIN wecom_employee_binding b ON b.tenant_id=m.tenant_id AND b.employee_id=m.employee_id AND b.live=1
                AND b.revision=m.binding_revision AND b.user_key=m.user_key AND b.corp_key=CAST(? AS BINARY)
                WHERE m.tenant_id=? AND m.run_id=? AND m.reason='ALIGNED' AND m.visible=1 AND m.activated=1
                AND m.follow_enabled=1 ORDER BY m.employee_id
                """,(rs,i)->new Member(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4)),
                d.corpId(),t,h.verification().toString());
        var evidence=new HashMap<String,Evidence>();
        var staff=new HashMap<String,Member>();
        for(var m:members){
            var user=hash(List.of(identity,m.user()));
            staff.put(user,m);evidence.put(user,new Evidence());
        }
        db.query("SELECT employee_key,high_seq,watermark FROM wecom_event_stream WHERE tenant_id=? AND identity_key=?",rs->{
            var e=evidence.get(rs.getString(1));
            if(e!=null){e.high=rs.getLong(2);e.watermark=rs.getLong(3);}
        },t,identity);
        db.query("""
                SELECT employee_key,binding_revision,MAX(finished_at) FROM wecom_snapshot_run
                WHERE tenant_id=? AND scope_key=? AND state='COMPLETE' GROUP BY employee_key,binding_revision
                """,rs->{
                    String user=rs.getString(1);
                    if(staff.containsKey(user) && rs.getLong(2)==staff.get(user).revision())
                        evidence.get(user).full=rs.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC).toEpochMilli();
                },t,key);
        boolean[] complete={members.size()==h.staff() && !members.isEmpty()};
        db.query("""
                SELECT e.employee_key,e.event_id,e.payload_digest,e.key_version,e.ciphertext,e.change_type,
                e.scope_key,e.binding_revision,e.external_key FROM wecom_event_inbox e
                WHERE e.tenant_id=? AND e.identity_key=? AND (e.state NOT IN ('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT')
                OR EXISTS(SELECT 1 FROM wecom_event_conflict c WHERE c.tenant_id=e.tenant_id AND c.event_id=e.event_id))
                """,rs->{
                    String user=rs.getString(1);var e=evidence.get(user);var m=staff.get(user);
                    if(e==null){if(rs.getString(7)==null || key.equals(rs.getString(7)))complete[0]=false;return;}
                    e.pending=true;e.deleted|=rs.getString(6).startsWith("del_");
                    var c=events.open(rs.getString(4),t+rs.getString(2)+rs.getString(3),rs.getBytes(5));
                    if(!key.equals(rs.getString(7)) || rs.getLong(8)!=m.revision() || !m.id().equals(c.employeeId())
                            || !m.user().equals(c.userid()) || c.externalId()==null
                            || !hash(List.of(identity,c.externalId())).equals(rs.getString(9)))e.unknown=true;
                    else e.gaps.add(hash(List.of(d.identityScope(),c.externalId())));
                },t,identity);
        var batch=UUID.randomUUID();var all=new ArrayList<Employee>();
        String scope=WecomDelivery.fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope());
        for(var m:members){
            var e=evidence.get(hash(List.of(identity,m.user())));
            var encrypted=RecordEnvelope.seal(env.getRequiredProperty("WECOM_READ_ACCOUNT_KEY"),aad(t,scope,batch,m.id()),
                    m.user().getBytes(StandardCharsets.UTF_8));
            all.add(new Employee(m.id(),m.code(),hash(m.user()),Base64.getEncoder().encodeToString(encrypted),m.revision(),
                    true,true,e.full>0,e.full,e.watermark,e.high,e.pending,e.deleted,e.unknown,List.copyOf(e.gaps)));
        }
        var parts=new ArrayList<Part>();
        for(int start=0;start<all.size();start+=100)
            parts.add(new Part(parts.size()+1,List.copyOf(all.subList(start,Math.min(start+100,all.size())))));
        return new Batch(t,d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),h.generation(),h.verification(),h.observed(),
                batch,h.sequence(),now,expiry,complete[0],parts.size(),all.size(),parts);
    }
}
