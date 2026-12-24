package com.rigour.integration.infrastructure.persistence.repository;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import static com.rigour.integration.application.service.wecom.ScopeConfig.hash;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.ScopeStore;
import com.rigour.integration.api.v1.model.WecomScope.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional
public class JdbcWecomScopeStore implements ScopeStore {
    @org.springframework.beans.factory.annotation.Value("${rigour.wecom.downstream-enabled:false}")
    private boolean requireAcknowledgement;
    private final JdbcTemplate db;
    public JdbcWecomScopeStore(JdbcTemplate db){this.db=db;}

    private record Head(UUID last,UUID latest,long generation,boolean paused){}
    private record Run(String state,String error,Instant started,Instant ended,String digest,long generation){}
    private static UUID uuid(String value){return value==null ? null : UUID.fromString(value);}
    private static Instant instant(LocalDateTime value){return value==null ? null : value.toInstant(ZoneOffset.UTC);}
    private static StateConflictException conflict(){return new StateConflictException("核对结果或员工映射已变化，请刷新后重试");}

    private Head head(Domain d,boolean lock) {
        var list=db.query("""
                SELECT last_success_run,latest_attempt,generation,paused FROM wecom_scope_head
                WHERE tenant_id=? AND scope_key=?
                """+(lock?" FOR UPDATE":""),(r,i)->new Head(uuid(r.getString(1)),uuid(r.getString(2)),
                r.getLong(3),r.getBoolean(4)),d.tenant(),d.key());
        return list.isEmpty()?new Head(null,null,0,true):list.getFirst();
    }

    private Run run(Domain d,UUID id) {
        if (id==null) return new Run("NEVER",null,null,null,null,0);
        return db.queryForObject("""
                SELECT state,error_code,started_at,finished_at,roster_hash,generation FROM wecom_scope_run
                WHERE tenant_id=? AND scope_key=? AND run_id=?
                """,(r,i)->new Run(r.getString(1),r.getString(2),instant(r.getObject(3,LocalDateTime.class)),instant(r.getObject(4,LocalDateTime.class)),
                r.getString(5),r.getLong(6)),d.tenant(),d.key(),id.toString());
    }

    @Override public Lease begin(Domain d,UUID actor,Check c) {
        db.update("""
                INSERT INTO wecom_scope_head(tenant_id,scope_key,corp_id,agent_id,scope_id)
                VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE scope_key=scope_key
                """,d.tenant(),d.key(),d.corpId(),d.agentId(),d.scopeId());
        var h=head(d,true);
        var existing=db.queryForList("""
                SELECT run_id,state,actor_id,command_hash,scope_key FROM wecom_scope_run WHERE tenant_id=? AND request_id=?
                """,d.tenant(),c.requestId().toString());
        if (!existing.isEmpty()) {
            var old=existing.getFirst();
            if (!actor.toString().equals(old.get("actor_id")) || !hash(c).equals(old.get("command_hash"))
                    || !d.key().equals(old.get("scope_key"))) throw conflict();
            return new Lease(new Result(uuid((String)old.get("run_id")),(String)old.get("state")),false);
        }
        var previous=run(d,h.latest());
        if (c.acceptShrinkRun()!=null && (!c.acceptShrinkRun().equals(h.latest()) || !"SHRINK".equals(previous.state())))
            throw conflict();
        if ("RUNNING".equals(previous.state())) {
            if (previous.started().isAfter(Instant.now().minusSeconds(300))) throw conflict();
            finish(d,h.latest(),"FAILED","LEASE_EXPIRED");
        }
        UUID id=UUID.randomUUID();
        db.update("""
                INSERT INTO wecom_scope_run(tenant_id,run_id,scope_key,request_id,actor_id,command_hash,
                  generation,started_at,state,approval_reason) VALUES(?,?,?,?,?,?,?,UTC_TIMESTAMP(6),'RUNNING',?)
                """,d.tenant(),id.toString(),d.key(),c.requestId().toString(),actor.toString(),hash(c),h.generation(),c.reason());
        db.update("UPDATE wecom_scope_head SET latest_attempt=? WHERE tenant_id=? AND scope_key=?",id.toString(),d.tenant(),d.key());
        return new Lease(new Result(id,"RUNNING"),true);
    }

    @Override @Transactional(readOnly=true)
    public Map<String,Binding> bindings(Domain d){
        Map<String,Binding> result=new HashMap<>();
        db.query("""
                SELECT employee_id,userid,revision FROM wecom_employee_binding
                WHERE tenant_id=? AND corp_key=CAST(? AS BINARY) AND live=1
                """,r->{result.put(r.getString(1),new Binding(r.getString(2),r.getLong(3)));},d.tenant(),d.corpId());
        return result;
    }

    private List<Member> members(Domain d,UUID id) {
        if (id==null) return List.of();
        return db.query("""
                SELECT employee_id,employee_code,employee_name,department_id,department_name,employee_revision,
                       userid,binding_revision,visible,activated,follow_enabled,reason
                FROM wecom_scope_member WHERE tenant_id=? AND run_id=? ORDER BY member_no
                """,(r,i)->new Member(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                r.getLong(6),r.getString(7),r.getLong(8),r.getBoolean(9),r.getBoolean(10),r.getBoolean(11),r.getString(12)),
                d.tenant(),id.toString());
    }

    private static Set<String> rights(List<Member> rows) {
        Set<String> keys=new HashSet<>();
        for (var m:rows) {
            if (m.employeeId()!=null) keys.add("employee:"+m.employeeId());
            if (m.visible()) keys.add("visible:"+m.userid());
            if (m.followEnabled()) keys.add("follow:"+m.userid());
            if ("ALIGNED".equals(m.reason())) keys.add("active:"+m.employeeId()+":"+m.userid());
        }
        return keys;
    }

    private void finish(Domain d,UUID id,String state,String reason) {
        if (db.update("""
                UPDATE wecom_scope_run SET state=?,error_code=?,finished_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND scope_key=? AND run_id=? AND state='RUNNING'
                """,state,reason,d.tenant(),d.key(),id.toString())!=1) throw conflict();
    }

    @Override public void complete(Domain d,UUID id,Evidence ev,Check c) {
        var h=head(d,true);
        var attempt=run(d,id);
        if (!id.equals(h.latest()) || h.generation()!=attempt.generation() || !"RUNNING".equals(attempt.state())
                || attempt.started().isBefore(Instant.now().minusSeconds(300))) throw conflict();
        boolean shrink=!rights(ev.rows()).containsAll(rights(members(d,h.last())));
        boolean approved=c.acceptShrinkRun()!=null && ev.rosterHash().equals(run(d,c.acceptShrinkRun()).digest());
        boolean pause=shrink && !approved;
        int n=0,staff=0;
        for (var m:ev.rows()) {
            if (m.employeeId()!=null) staff++;
            db.update("""
                    INSERT INTO wecom_scope_member(tenant_id,run_id,member_no,employee_id,employee_code,employee_name,
                      department_id,department_name,employee_revision,userid,binding_revision,visible,activated,follow_enabled,reason)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,d.tenant(),id.toString(),++n,m.employeeId(),m.code(),m.name(),m.departmentId(),m.department(),
                    m.employeeRevision(),m.userid(),m.bindingRevision(),m.visible(),m.activated(),m.followEnabled(),m.reason());
        }
        if (staff==0) throw conflict();
        db.update("""
                UPDATE wecom_scope_run SET hr_version=?,complete=1,staff_count=?,roster_hash=? WHERE tenant_id=? AND run_id=?
                """,ev.version(),staff,ev.rosterHash(),d.tenant(),id.toString());
        finish(d,id,pause?"SHRINK":"SUCCESS",pause?"SCOPE_SHRINK":null);
        db.update("""
                UPDATE wecom_scope_head SET generation=generation+1,paused=?,last_success_run=IF(?,last_success_run,?)
                WHERE tenant_id=? AND scope_key=?
                """,pause,pause,id.toString(),d.tenant(),d.key());
        JdbcEventStore.enqueue(db,d.tenant(),d.key());
    }

    @Override public void fail(Domain d,UUID id,String reason){
        var h=head(d,true);
        if (!id.equals(h.latest()) || !"RUNNING".equals(run(d,id).state())) return;
        finish(d,id,"FAILED",reason);
        db.update("UPDATE wecom_scope_head SET generation=generation+1,paused=1 WHERE tenant_id=? AND scope_key=?",
                d.tenant(),d.key());
        JdbcEventStore.enqueue(db,d.tenant(),d.key());
    }

    @Override public boolean replay(Domain d,UUID actor,Confirm c){
        var previous=db.queryForList("""
                SELECT actor_id,command_hash,corp_id FROM wecom_employee_binding WHERE tenant_id=? AND request_id=?
                """,d.tenant(),c.requestId().toString());
        if (previous.isEmpty()) return false;
        var old=previous.getFirst();
        if (!actor.toString().equals(old.get("actor_id")) || !hash(c).equals(old.get("command_hash"))
                || !d.corpId().equals(old.get("corp_id"))) throw conflict();
        return true;
    }

    @Override @Transactional(readOnly=true)
    public void verifyStaff(Domain d,UUID run,String employee,long revision,long version){
        int count=db.queryForObject("""
                SELECT COUNT(*) FROM wecom_scope_run r JOIN wecom_scope_member m
                ON r.tenant_id=m.tenant_id AND r.run_id=m.run_id
                WHERE r.tenant_id=? AND r.scope_key=? AND r.run_id=? AND r.hr_version=?
                  AND m.employee_id=? AND m.employee_revision=?
                """,Integer.class,d.tenant(),d.key(),run.toString(),version,employee,revision);
        if (count!=1) throw new Failure("HR_DRIFT");
    }

    @Override public void pause(Domain d,UUID run){
        db.update("""
                UPDATE wecom_scope_head SET paused=1,generation=generation+1
                WHERE tenant_id=? AND scope_key=? AND last_success_run=? AND paused=0
                """,d.tenant(),d.key(),run.toString());
        JdbcEventStore.enqueue(db,d.tenant(),d.key());
    }

    @Override @Transactional(readOnly=true)
    public void validateCandidate(Domain d,Confirm c){
        var h=head(d,false);
        if (h.paused() || !c.runId().equals(h.last()) || !h.last().equals(h.latest())
                || run(d,h.last()).started().isBefore(Instant.now().minusSeconds(900))) throw conflict();
        var row=members(d,h.last()).stream().filter(m->c.employeeId().equals(m.employeeId())).findFirst()
                .orElseThrow(JdbcWecomScopeStore::conflict);
        if (row.employeeRevision()!=c.employeeRevision() || row.bindingRevision()!=c.bindingRevision()) throw conflict();
        var current=bindings(d);
        var old=current.get(c.employeeId());
        if (old==null) {
            if (c.bindingRevision()!=0 || !"CANDIDATE".equals(row.reason()) || !c.userid().equals(row.userid())) throw conflict();
        } else {
            if (old.revision()!=c.bindingRevision() || old.userid().equals(c.userid())) throw conflict();
        }
    }

    @Override public void bind(Domain d,UUID actor,Confirm c){
        // All applications of the same enterprise share the two unique binding keys.
        var affected=db.queryForList("SELECT scope_key FROM wecom_scope_head WHERE tenant_id=? AND corp_key=CAST(? AS BINARY) ORDER BY scope_key FOR UPDATE",
                d.tenant(),d.corpId());
        if (replay(d,actor,c)) return;
        validateCandidate(d,c);
        var old=bindings(d).get(c.employeeId());
        if (old!=null) {
            if (db.update("""
                    UPDATE wecom_employee_binding SET effective_to=UTC_TIMESTAMP(6)
                    WHERE tenant_id=? AND corp_key=CAST(? AS BINARY) AND employee_id=? AND revision=? AND live=1
                    """,d.tenant(),d.corpId(),c.employeeId(),c.bindingRevision())!=1) throw conflict();
        }
        db.update("""
                INSERT INTO wecom_employee_binding(tenant_id,binding_id,corp_id,userid,employee_id,revision,
                 effective_from,actor_id,request_id,command_hash,run_id,evidence_type,evidence)
                VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(6),?,?,?,?,?,?)
                """,d.tenant(),UUID.randomUUID().toString(),d.corpId(),c.userid(),c.employeeId(),c.bindingRevision()+1,
                actor.toString(),c.requestId().toString(),hash(c),c.runId().toString(),old==null?"CONFIRM":"CORRECT",c.evidence());
        db.update("UPDATE wecom_scope_head SET generation=generation+1,paused=1 WHERE tenant_id=? AND corp_key=CAST(? AS BINARY)",
                d.tenant(),d.corpId());
        for(var row:affected)JdbcEventStore.enqueue(db,d.tenant(),(String)row.get("scope_key"));
    }

    @Override @Transactional(readOnly=true)
    public Report report(Domain d,String filter,int page,int size,boolean identify){
        var h=head(d,false);
        var latest=run(d,h.latest());
        var last=run(d,h.last());
        boolean expired="RUNNING".equals(latest.state()) && latest.started().isBefore(Instant.now().minusSeconds(300));
        UUID display="SHRINK".equals(latest.state())?h.latest():h.last();
        var rows=members(d,display);
        boolean stale=last.started()==null || last.started().isBefore(Instant.now().minusSeconds(900));
        boolean showAccount=identify && !h.paused() && !stale && "SUCCESS".equals(latest.state());
        int removed=0;
        if ("SHRINK".equals(latest.state())) {
            var active=new HashSet<String>();
            for (var row:rows) active.add(row.employeeId());
            for (var old:members(d,h.last()))
                if (old.employeeId()!=null && !active.contains(old.employeeId())) removed++;
        }
        int aligned=0,candidates=0,gaps=0,unknown=0,extra=0;
        var selected=new ArrayList<Member>();
        for (var row:rows) {
            String group=switch(row.reason()){
                case "EXTRA" -> { extra++;yield "EXTRA"; }
                case "ALIGNED" -> { aligned++;yield "ALIGNED"; }
                case "CANDIDATE" -> { candidates++;yield "CANDIDATE"; }
                case "ASSIGNMENT_UNKNOWN" -> { unknown++;yield "UNKNOWN"; }
                default -> { gaps++;yield "GAP"; }
            };
            if ("ALL".equals(filter) || group.equals(filter)) selected.add(showAccount ? row : row.redact());
        }
        return new Report(display,expired?"FAILED":latest.state(),expired?"LEASE_EXPIRED":latest.error(),
                h.paused() || expired || stale,h.generation(),last.ended(),run(d,display).started(),rows.size()-extra,
                aligned,candidates,gaps,unknown,extra,removed,selected.size(),selected.stream().skip((long)(page-1)*size).limit(size).toList());
    }

    @Override @Transactional(readOnly=true)
    public Decision resolve(Domain d,Request q) {
        var h=head(d,false);
        var evidence=run(d,h.last());
        var now=Instant.now();
        boolean fresh=evidence.started()!=null && evidence.started().isAfter(now.minusSeconds(900));
        boolean acknowledged=!requireAcknowledgement || db.queryForObject("""
                SELECT COUNT(*) FROM wecom_scope_notice WHERE tenant_id=? AND scope_key=? AND generation=?
                AND paused=0 AND acknowledged_at IS NOT NULL
                """,Integer.class,d.tenant(),d.key(),h.generation())==1;
        boolean match=acknowledged && !h.paused() && fresh && h.generation()==q.generation()
                && Objects.equals(h.last(),h.latest()) && d.identityScope().equals(q.identityScope())
                && d.tenant().equals(q.tenantId()) && d.corpId().equals(q.corpId()) && d.agentId().equals(q.agentId())
                && d.scopeId().equals(q.scopeId()) && db.queryForObject("""
                    SELECT COUNT(*) FROM wecom_scope_member m JOIN wecom_employee_binding b
                    ON b.tenant_id=m.tenant_id AND b.employee_id=m.employee_id AND b.user_key=m.user_key AND b.revision=m.binding_revision
                    WHERE m.tenant_id=? AND m.run_id=? AND m.reason='ALIGNED' AND m.employee_id=? AND m.user_key=CAST(? AS BINARY)
                      AND m.binding_revision=? AND b.corp_key=CAST(? AS BINARY) AND b.live=1
                    """,Integer.class,d.tenant(),h.last().toString(),q.employeeId(),q.userid(),q.bindingRevision(),d.corpId())==1;
        return new Decision(q,match,match?"ALLOWED":"NOT_AUTHORIZED",!match,h.last(),h.generation(),
                match?q.bindingRevision():0,evidence.started(),match?now.plusSeconds(30):now);
    }
}
