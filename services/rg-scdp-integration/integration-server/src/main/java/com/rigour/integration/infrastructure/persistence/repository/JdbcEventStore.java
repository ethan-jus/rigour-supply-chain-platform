package com.rigour.integration.infrastructure.persistence.repository;

import com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.application.service.wecom.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import static com.rigour.integration.application.service.wecom.ScopeConfig.hash;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcEventStore implements EventStore {
    private final JdbcTemplate db;
    private final EventEnvelope envelope;
    public JdbcEventStore(JdbcTemplate db,EventEnvelope envelope){this.db=db;this.envelope=envelope;}
    private static StateConflictException conflict(){return new StateConflictException("事件状态或授权范围已变化，请刷新");}
    private static String identity(Domain d){return hash(List.of(d.corpId(),d.agentId(),d.identityScope()));}
    private static String employee(String key,String user){return hash(Arrays.asList(key,user));}
    private static long value(Map<String,Object> r,String k){return ((Number)r.get(k)).longValue();}
    private static final String TERMINAL="('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT')";

    private Binding binding(Domain d,String user,boolean lock){
        var result=db.query("""
                SELECT b.employee_id,h.generation,b.revision,
                    (h.paused OR h.latest_attempt<>h.last_success_run OR r.started_at<UTC_TIMESTAMP(6)-INTERVAL 900 SECOND)
                FROM wecom_scope_head h JOIN wecom_scope_run r ON r.tenant_id=h.tenant_id AND r.run_id=h.last_success_run
                JOIN wecom_scope_member m ON m.tenant_id=h.tenant_id AND m.run_id=h.last_success_run
                JOIN wecom_employee_binding b ON b.tenant_id=h.tenant_id AND b.corp_key=h.corp_key AND b.live=1
                  AND b.employee_id=m.employee_id AND b.user_key=m.user_key AND b.revision=m.binding_revision
                WHERE h.tenant_id=? AND h.scope_key=? AND m.user_key=CAST(? AS BINARY) AND m.reason='ALIGNED'
                """+(lock?" FOR SHARE NOWAIT":""),(r,i)->new Binding(r.getString(1),r.getLong(2),r.getLong(3),r.getBoolean(4)),
                d.tenant(),d.key(),user);
        return result.size()==1?result.getFirst():null;
    }
    @Override public Binding current(Domain d,String user){return binding(d,user,false);}

    private void suspend(List<Domain> domains){
        for(var d:domains){
            db.update("UPDATE wecom_scope_head SET generation=generation+1,paused=1 WHERE tenant_id=? AND scope_key=?",
                    d.tenant(),d.key());
            enqueue(db,d.tenant(),d.key());
        }
    }
    static void enqueue(JdbcTemplate db,String tenant,String key){
        db.update("""
                INSERT INTO wecom_scope_notice(tenant_id,scope_key,generation,paused,created_at,next_attempt_at)
                SELECT tenant_id,scope_key,generation,paused,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6) FROM wecom_scope_head
                WHERE tenant_id=? AND scope_key=? AND generation>0 ON DUPLICATE KEY UPDATE paused=wecom_scope_notice.paused
                """,tenant,key);
    }

    @Override @Transactional(timeout=2,isolation=Isolation.READ_COMMITTED)
    public void receive(EventConfig.Route route,List<Domain> domains,WecomCallback.Event e,long deadline){
        var first=domains.getFirst();
        if(domains.stream().anyMatch(d->!route.owns(d) || !d.identityScope().equals(first.identityScope())))throw conflict();
        String tenant=first.tenant(),key=identity(first),emp=employee(key,e.user());
        String external=hash(Arrays.asList(key,e.external()));
        if(deadline<=System.currentTimeMillis())throw conflict();
        db.update("""
                INSERT INTO wecom_event_stream(tenant_id,identity_key,employee_key) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE high_seq=high_seq
                """,tenant,key,emp);
        long seq=db.queryForObject("""
                SELECT high_seq FROM wecom_event_stream WHERE tenant_id=? AND identity_key=? AND employee_key=? FOR UPDATE NOWAIT
                """,Long.class,tenant,key,emp)+1;
        var previous=db.queryForList("""
                SELECT event_id,payload_digest,state FROM wecom_event_inbox
                WHERE tenant_id=? AND identity_key=? AND source_key=? FOR UPDATE NOWAIT
                """,tenant,key,e.source());
        if(!previous.isEmpty()){
            var old=previous.getFirst();
            String id=(String)old.get("event_id");
            if(e.digest().equals(old.get("payload_digest"))){
                db.update("UPDATE wecom_event_inbox SET duplicates=duplicates+1 WHERE tenant_id=? AND event_id=?",tenant,id);
            }else{
                var sealed=envelope.seal(route.wrappingVersion(),tenant+id+e.digest(),
                        new EventEnvelope.Content(null,e.user(),e.external()));
                if(!db.queryForList("SELECT 1 FROM wecom_event_conflict WHERE tenant_id=? AND event_id=? AND payload_digest=?",
                        tenant,id,e.digest()).isEmpty())return;
                db.update("""
                        INSERT INTO wecom_event_conflict VALUES(?,?,?,?,?,UTC_TIMESTAMP(6))
                        ON DUPLICATE KEY UPDATE event_id=event_id
                        """,tenant,id,e.digest(),sealed,route.wrappingVersion());
                db.update("UPDATE wecom_event_inbox SET state='BLOCKED',error_code='CONFLICT',lease_id=NULL,lease_until=NULL,revision=revision+1 "
                        +"WHERE tenant_id=? AND event_id=? AND state NOT IN "+TERMINAL,tenant,id);
                if(e.revocation())suspend(domains);
            }
            return;
        }
        Domain target=null;
        Binding subject=null;
        if(e.revocation())suspend(domains);
        else if(e.user()!=null){
            for(var d:domains){
                var candidate=binding(d,e.user(),true);
                if(candidate==null)continue;
                if(target!=null){target=null;subject=null;break;}
                target=d;subject=candidate;
            }
        }
        String error=e.revocation()?"RECHECK_SCOPE":!e.supported()?"UNSUPPORTED":subject==null?"UNRESOLVED":
                subject.paused()?"PAUSED":null;
        String id=UUID.randomUUID().toString();
        byte[] sealed=envelope.seal(route.wrappingVersion(),tenant+id+e.digest(),
                new EventEnvelope.Content(subject==null?null:subject.employee(),e.user(),e.external()));
        db.update("""
                INSERT INTO wecom_event_inbox(tenant_id,identity_key,event_id,route_id,scope_key,source_key,payload_digest,
                   kind,change_type,event_time,received_at,employee_key,external_key,generation,binding_revision,
                   stream_seq,ciphertext,key_version,uncertain,state,next_attempt_at,error_code)
                VALUES(?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),?)
                """,tenant,key,id,hash(route.ref()),target==null?null:target.key(),e.source(),e.digest(),e.kind(),e.change(),e.time(),
                emp,external,subject==null?0:subject.generation(),subject==null?0:subject.revision(),seq,sealed,route.wrappingVersion(),
                e.uncertain(),error==null?"WAITING_CONSUMER":"BLOCKED",error);
        if(error==null && "add_external_contact".equals(e.change()) && e.stateHash()!=null){
            try{
                db.update("INSERT INTO wecom_scene_candidate VALUES(?,?,?,?)",
                        tenant,id,e.stateHash(),hash(List.of(first.identityScope(),e.external())));
            }catch(org.springframework.dao.DataAccessException failure){
                org.slf4j.LoggerFactory.getLogger(JdbcEventStore.class).warn("场景候选未登记，继续保存客户事件");
            }
        }
        if(e.external()!=null)db.update("""
                INSERT INTO wecom_observation(tenant_id,identity_key,external_key,arrivals) VALUES(?,?,?,1)
                ON DUPLICATE KEY UPDATE arrivals=arrivals+1
                """,tenant,key,external);
        db.update("UPDATE wecom_event_stream SET high_seq=? WHERE tenant_id=? AND identity_key=? AND employee_key=?",seq,tenant,key,emp);
        if(System.currentTimeMillis()>=deadline)throw conflict();
    }

    // Only a fresh lookup may use this association. The original receipt stays quarantined.
    @Override public Review review(Domain d){
        var rows=db.query("""
                SELECT e.event_id,e.payload_digest,e.key_version,e.ciphertext FROM wecom_event_inbox e
                WHERE e.tenant_id=? AND e.identity_key=? AND e.scope_key IS NULL AND e.state='BLOCKED'
                AND e.error_code='UNRESOLVED' AND e.next_attempt_at<=UTC_TIMESTAMP(6)
                AND NOT EXISTS(SELECT 1 FROM wecom_refresh_request j WHERE j.tenant_id=e.tenant_id AND j.event_id=e.event_id)
                ORDER BY e.next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED
                """,(r,i)->new Review(UUID.fromString(r.getString(1)),r.getString(2),r.getString(3),r.getBytes(4)),
                d.tenant(),identity(d));
        if(rows.isEmpty())return null;
        var item=rows.getFirst();
        db.update("UPDATE wecom_event_inbox SET next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 5 MINUTE WHERE tenant_id=? AND event_id=?",
                d.tenant(),item.id().toString());
        return item;
    }
    @Override public void associate(List<Domain> domains,Domain target,Review item,Binding expected){
        var ids=db.queryForList("""
                SELECT event_id FROM wecom_event_inbox WHERE tenant_id=? AND identity_key=? AND event_id=?
                AND payload_digest=? AND scope_key IS NULL AND state='BLOCKED' AND error_code='UNRESOLVED' FOR UPDATE
                """,target.tenant(),identity(target),item.id().toString(),item.digest());
        if(ids.size()!=1 || !domains.contains(target) || expected.paused())throw conflict();
        var content=envelope.open(item.keyVersion(),target.tenant()+item.id()+item.digest(),item.ciphertext());
        for(var d:domains){
            if(!target.tenant().equals(d.tenant()) || !identity(d).equals(identity(target)))throw conflict();
            var actual=binding(d,content.userid(),true);
            if(d.equals(target)?!expected.equals(actual):actual!=null)throw conflict();
        }
        if(!confirmed(target,expected.generation()))throw conflict();
        refresh(target,item.id(),expected.generation(),expected.revision());
    }
    private void refresh(Domain d,UUID id,long generation,long revision){
        db.update("""
                INSERT INTO wecom_refresh_request(tenant_id,event_id,generation,scope_key,binding_revision,job_id,state,created_at,next_attempt_at)
                VALUES(?,?,?,?,?,?,'WAITING_CONSUMER',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE job_id=job_id
                """,d.tenant(),id.toString(),generation,d.key(),revision,UUID.randomUUID().toString());
    }
    @Override public Lease claim(Domain d,boolean ready){
        if(!ready)return null;
        var rows=db.queryForList("""
                SELECT e.* FROM wecom_event_inbox e WHERE e.tenant_id=? AND e.identity_key=? AND e.scope_key=?
                  AND ((e.state IN ('PENDING','RETRY','WAITING_CONSUMER') AND e.next_attempt_at<=UTC_TIMESTAMP(6))
                   OR (e.state='PROCESSING' AND e.lease_until<=UTC_TIMESTAMP(6)))
                  AND NOT EXISTS (SELECT 1 FROM wecom_event_inbox p WHERE p.tenant_id=e.tenant_id
                    AND p.identity_key=e.identity_key AND p.employee_key=e.employee_key AND p.external_key=e.external_key
                    AND p.stream_seq<e.stream_seq AND p.state NOT IN ('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT'))
                ORDER BY e.next_attempt_at,e.stream_seq LIMIT 1 FOR UPDATE SKIP LOCKED
                """,d.tenant(),identity(d),d.key());
        if(rows.isEmpty())return null;
        var row=rows.getFirst();
        UUID id=UUID.fromString((String)row.get("event_id")),token=UUID.randomUUID();
        int count=(int)value(row,"attempt")+1;
        if("PROCESSING".equals(row.get("state"))){
            audit(d,id,"EXPIRED",null,null,null,null);
            if(count>6){
                db.update("""
                        UPDATE wecom_event_inbox SET state='DEAD',error_code='EXPIRED',lease_id=NULL,
                        lease_until=NULL,revision=revision+1 WHERE tenant_id=? AND event_id=?
                        """,d.tenant(),id.toString());
                return null;
            }
        }
        db.update("""
                UPDATE wecom_event_inbox SET state='PROCESSING',attempt=?,lease_id=?,lease_until=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND,
                    revision=revision+1 WHERE tenant_id=? AND event_id=?
                """,count,token.toString(),d.tenant(),id.toString());
        audit(d,id,"CLAIMED",null,null,null,null);
        return new Lease(id,token,d.key(),value(row,"generation"),value(row,"binding_revision"),value(row,"stream_seq"),
                value(row,"event_time"),(String)row.get("change_type"),(String)row.get("payload_digest"),
                (String)row.get("key_version"),(byte[])row.get("ciphertext"),count,Boolean.TRUE.equals(row.get("uncertain")) ||
                "1".equals(String.valueOf(row.get("uncertain"))));
    }
    private void audit(Domain d,UUID id,String outcome,UUID actor,Action cmd,String digest,String evidence){
        db.update("""
                INSERT INTO wecom_event_attempt(tenant_id,id,event_id,attempt,actor_id,request_id,command_hash,lease_id,outcome,evidence,created_at)
                SELECT tenant_id,?,event_id,attempt,?,?,?,lease_id,?,?,UTC_TIMESTAMP(6)
                FROM wecom_event_inbox WHERE tenant_id=? AND event_id=?
                """,UUID.randomUUID().toString(),actor==null?null:actor.toString(),cmd==null?null:cmd.requestId().toString(),
                digest,outcome,evidence,d.tenant(),id.toString());
    }
    private void advance(Domain d,String employee){
        var args=new Object[]{d.tenant(),identity(d),employee};
        db.queryForList("SELECT watermark FROM wecom_event_stream WHERE tenant_id=? AND identity_key=? AND employee_key=? FOR UPDATE",args);
        Long first=db.queryForObject("SELECT MIN(stream_seq) FROM wecom_event_inbox WHERE tenant_id=? AND identity_key=? AND employee_key=? AND state NOT IN "+TERMINAL,Long.class,args);
        db.update("UPDATE wecom_event_stream SET watermark=COALESCE(?,high_seq) WHERE tenant_id=? AND identity_key=? AND employee_key=?",
                first==null?null:first-1,d.tenant(),identity(d),employee);
    }
    @Override public boolean owns(Domain d,Lease l){
        return db.queryForObject("""
                SELECT COUNT(*) FROM wecom_event_inbox WHERE tenant_id=? AND scope_key=? AND event_id=?
                AND state='PROCESSING' AND lease_id=? AND lease_until>UTC_TIMESTAMP(6)
                """,Integer.class,d.tenant(),d.key(),l.id().toString(),l.token().toString())==1;
    }
    @Override public void finish(Domain d,Lease l,String result,int delay,long version){
        var owners=db.queryForList("""
                SELECT employee_key FROM wecom_event_inbox WHERE tenant_id=? AND scope_key=? AND event_id=? AND state='PROCESSING'
                AND lease_id=? AND lease_until>UTC_TIMESTAMP(6) FOR UPDATE
                """,String.class,d.tenant(),d.key(),l.id().toString(),l.token().toString());
        if(owners.isEmpty())throw conflict();
        if(("APPLIED".equals(result) || "REFRESH_REQUIRED".equals(result))
                && (!active(d,version) || !confirmed(d,version)))result="REVOKED";
        String status=switch(result){
            case "APPLIED","WAITING_CONSUMER" -> result;
            case "TEMPORARY","THROTTLED" -> l.attempt()>=6?"DEAD":"RETRY";
            default -> "BLOCKED";
        };
        if("REFRESH_REQUIRED".equals(result)){
            refresh(d,l.id(),version,l.binding());
        }
        audit(d,l.id(),result,null,null,null,null);
        if(db.update("""
                UPDATE wecom_event_inbox SET state=?,error_code=?,lease_id=NULL,lease_until=NULL,revision=revision+1,
                 next_attempt_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6)),finished_at=IF(?='APPLIED',UTC_TIMESTAMP(6),NULL)
                WHERE tenant_id=? AND event_id=? AND lease_id=? AND lease_until>UTC_TIMESTAMP(6)
                """,status,status.equals(result)?null:result,delay,status,d.tenant(),l.id().toString(),l.token().toString())!=1)
            throw conflict();
        if("APPLIED".equals(status))advance(d,owners.getFirst());
    }

    private boolean active(Domain d,long version){
        return db.queryForList("""
                SELECT h.generation FROM wecom_scope_head h JOIN wecom_scope_run r
                ON r.tenant_id=h.tenant_id AND r.run_id=h.last_success_run
                WHERE h.tenant_id=? AND h.scope_key=? AND h.paused=0
                AND r.started_at>=UTC_TIMESTAMP(6)-INTERVAL 900 SECOND
                AND h.latest_attempt=h.last_success_run AND (?=0 OR h.generation=?) FOR SHARE
                """,d.tenant(),d.key(),version,version).size()==1;
    }
    @Override public void command(Domain d,UUID actor,UUID id,Action action,boolean dismiss){
        String digest=hash(List.of(actor,d.key(),id,action,dismiss));
        var rows=db.queryForList("""
                SELECT employee_key,state,revision,generation,error_code FROM wecom_event_inbox
                WHERE tenant_id=? AND scope_key=? AND event_id=? FOR UPDATE
                """,d.tenant(),d.key(),id.toString());
        if(rows.isEmpty())throw conflict();
        var item=rows.getFirst();
        var old=db.queryForList("SELECT command_hash FROM wecom_event_attempt WHERE tenant_id=? AND request_id=?",
                String.class,d.tenant(),action.requestId().toString());
        if(!old.isEmpty()){
            if(!digest.equals(old.getFirst()))throw conflict();
            return;
        }
        String state=(String)item.get("state");
        if(value(item,"revision")!=action.revision() || !active(d,dismiss?0:value(item,"generation")))throw conflict();
        if(dismiss){
            if(!Set.of("BLOCKED","DEAD").contains(state) || !action.impactVerified())throw conflict();
        }else if(!Set.of("RETRY","DEAD").contains(state))throw conflict();
        String next=dismiss?"DISMISSED":"PENDING";
        audit(d,id,state+"_"+next,actor,action,digest,action.reason()+" "+Objects.toString(action.evidence(),""));
        db.update("""
                UPDATE wecom_event_inbox SET state=?,revision=revision+1,next_attempt_at=UTC_TIMESTAMP(6),
                  finished_at=IF(?,UTC_TIMESTAMP(6),NULL) WHERE tenant_id=? AND event_id=?
                """,next,dismiss,d.tenant(),id.toString());
        if(dismiss)advance(d,(String)item.get("employee_key"));
    }
    @Override public Report report(Domain d,int page,int size,boolean all,boolean retry,boolean dismiss){
        boolean enabled=db.queryForObject("""
                SELECT COUNT(*) FROM wecom_scope_head h JOIN wecom_scope_run r
                ON r.tenant_id=h.tenant_id AND r.run_id=h.last_success_run
                WHERE h.tenant_id=? AND h.scope_key=? AND h.paused=0 AND h.latest_attempt=h.last_success_run
                 AND r.started_at>=UTC_TIMESTAMP(6)-INTERVAL 900 SECOND
                """,Integer.class,d.tenant(),d.key())==1;
        long[] stats=db.queryForObject("""
                SELECT COUNT(*),COALESCE(SUM(state IN ('PENDING','WAITING_CONSUMER','PROCESSING')),0),
                COALESCE(SUM(state IN ('RETRY','DEAD')),0),COALESCE(SUM(state='BLOCKED'),0),
                COALESCE(SUM(duplicates),0),COALESCE(MAX(IF(state NOT IN ('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT'),
                TIMESTAMPDIFF(SECOND,received_at,UTC_TIMESTAMP(6)),0)),0)
                FROM wecom_event_inbox WHERE tenant_id=? AND scope_key=?
                """,(r,n)->new long[]{r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6)},d.tenant(),d.key());
        long unresolved=all?db.queryForObject("""
                SELECT COUNT(*) FROM wecom_event_inbox WHERE tenant_id=? AND identity_key=? AND scope_key IS NULL
                """,Long.class,d.tenant(),identity(d)):-1;
        long delay=db.queryForObject("""
                SELECT COALESCE(MAX(TIMESTAMPDIFF(SECOND,created_at,UTC_TIMESTAMP(6))),0)
                FROM wecom_scope_notice WHERE tenant_id=? AND scope_key=? AND acknowledged_at IS NULL
                """,Long.class,d.tenant(),d.key());
        var items=db.query("""
                SELECT e.event_id,e.change_type,e.state,e.stream_seq,s.watermark,e.attempt,
                TIMESTAMPDIFF(SECOND,e.received_at,UTC_TIMESTAMP(6)),e.error_code,e.revision,e.uncertain,
                EXISTS(SELECT 1 FROM wecom_event_conflict c WHERE c.tenant_id=e.tenant_id AND c.event_id=e.event_id)
                FROM wecom_event_inbox e JOIN wecom_event_stream s USING(tenant_id,identity_key,employee_key)
                WHERE e.tenant_id=? AND e.scope_key=? ORDER BY e.received_at DESC,e.event_id LIMIT ? OFFSET ?
                """,(r,i)->new Item(UUID.fromString(r.getString(1)),r.getString(2),r.getString(3),r.getLong(4),
                r.getLong(5),r.getInt(6),r.getLong(7),r.getString(8),r.getLong(9),r.getBoolean(10),r.getBoolean(11)),
                d.tenant(),d.key(),size,(long)(page-1)*size);
        return new Report(enabled?"ACTIVE":"PAUSED",stats[1],stats[2],stats[3],stats[4],unresolved,stats[5],
                delay,stats[0],items,retry&&enabled,dismiss&&enabled);
    }
    @Override public Pending notice(Domain d){
        var list=db.query("""
                SELECT generation,paused,next_attempt_at<=UTC_TIMESTAMP(6) FROM wecom_scope_notice
                WHERE tenant_id=? AND scope_key=? AND acknowledged_at IS NULL ORDER BY generation LIMIT 1 FOR UPDATE
                """,(r,i)->r.getBoolean(3)?new Pending(d,new Notice(d.tenant(),com.rigour.integration.api.v1.model.WecomDelivery.fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope()),r.getLong(1),r.getBoolean(2))):null,
                d.tenant(),d.key());
        if(list.isEmpty() || list.getFirst()==null)return null;
        var job=list.getFirst();
        db.update("""
                UPDATE wecom_scope_notice SET attempt=attempt+1,next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 15 SECOND
                WHERE tenant_id=? AND scope_key=? AND generation=?
                """,d.tenant(),d.key(),job.notice().generation());
        return job;
    }
    @Override public void notified(Pending job,boolean success){
        if(success)db.update("""
                UPDATE wecom_scope_notice SET acknowledged_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND scope_key=?
                AND generation=? AND acknowledged_at IS NULL
                """,job.domain().tenant(),job.domain().key(),job.notice().generation());
    }
    @Override public boolean confirmed(Domain d,long generation){
        return db.queryForObject("""
                SELECT COUNT(*) FROM wecom_scope_notice WHERE tenant_id=? AND scope_key=? AND generation=?
                AND acknowledged_at IS NOT NULL AND paused=0
                """,Integer.class,d.tenant(),d.key(),generation)==1;
    }
}
