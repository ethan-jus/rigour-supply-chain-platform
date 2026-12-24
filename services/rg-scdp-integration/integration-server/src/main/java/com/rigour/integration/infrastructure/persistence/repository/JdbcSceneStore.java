package com.rigour.integration.infrastructure.persistence.repository;

import com.rigour.integration.application.service.wecom.SceneStore;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import static com.rigour.integration.application.service.wecom.ScopeConfig.hash;
import com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.shared.core.sync.RecordEnvelope;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import java.security.SecureRandom;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcSceneStore implements SceneStore {
    private final JdbcTemplate db;
    private final Environment env;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final SecureRandom RANDOM=new SecureRandom();
    public JdbcSceneStore(JdbcTemplate db,Environment env){this.db=db;this.env=env;}
    private String key(){return env.getRequiredProperty("WECOM_SCENE_CONFIG_KEY");}
    private Receipt open(String t,String id,byte[] bytes){
        return JSON.readValue(RecordEnvelope.open(key(),t+id,bytes),Receipt.class);
    }
    private static StateConflictException stale(){return new StateConflictException("场景或请求已变化，请刷新");}
    private static Slot empty(String phase){return new Slot(null,phase,0,null,null);}
    private static String slot(Visit v,Owner o){
        return hash(List.of(o.domain().key(),v.employee(),o.grant().binding(),v.store(),v.ownership(),v.visit(),v.capture()));
    }
    private int occupied(String t,String app){
        return db.queryForObject("SELECT COUNT(*) FROM wecom_scene_config WHERE tenant_id=? AND app_key=? AND phase<>'REMOVED'",
                Integer.class,t,app);
    }
    private void remember(Call c,String s,UUID id){
        db.update("INSERT INTO wecom_scene_request VALUES(?,?,?,?,?)",c.visit().tenant(),c.visit().actor(),
                c.request().toString(),s,id.toString());
    }
    private void retire(String t,String s,String id){
        db.update("UPDATE wecom_scene_slot SET current_id=NULL WHERE tenant_id=? AND slot_key=? AND current_id=?",t,s,id);
        if(db.update("""
                UPDATE wecom_scene_config SET phase='RETIRING',revision=revision+1
                WHERE tenant_id=? AND id=? AND slot_key=? AND receipt IS NOT NULL AND phase IN ('ACTIVE','CREATING','UNKNOWN')
                """,t,id,s)==1)
            db.update("INSERT INTO wecom_scene_job VALUES(?,?,'READY',0,0,1,NULL,NULL)",t,id);
    }
    @Override public Slot reserve(Call c,Owner o,int limit,long now){
        var v=c.visit();
        String t=v.tenant(),s=slot(v,o),capture=v.capture().toString();
        boolean create=c.action()==Action.CREATE;
        long next=0;
        if(create){
            db.update("INSERT INTO wecom_scene_quota VALUES(?,?,0) ON DUPLICATE KEY UPDATE next_ms=next_ms",t,o.app());
            next=db.queryForObject("SELECT next_ms FROM wecom_scene_quota WHERE tenant_id=? AND app_key=? FOR UPDATE",Long.class,t,o.app());
            db.update("INSERT INTO wecom_scene_visit VALUES(?,?,0) ON DUPLICATE KEY UPDATE ended=ended",t,capture);
            if(db.queryForObject("SELECT ended FROM wecom_scene_visit WHERE tenant_id=? AND capture_id=? FOR UPDATE",
                    Boolean.class,t,capture))return empty("EXPIRED");
            db.update("""
                    INSERT INTO wecom_scene_slot VALUES(?,?,?,?,?,?,?,?,?,NULL,0)
                    ON DUPLICATE KEY UPDATE ended=ended
                    """,t,s,o.domain().key(),v.employee(),o.grant().binding(),v.store(),capture,v.visit(),v.ownership());
        }
        var slots=db.queryForList("SELECT current_id FROM wecom_scene_slot WHERE tenant_id=? AND slot_key=? AND ended=0 FOR UPDATE",t,s);
        if(slots.isEmpty())return empty("EMPTY");
        String id=(String)slots.getFirst().get("current_id");
        boolean replay=false;
        if(create){
            var prior=db.queryForList("SELECT slot_key,scene_id FROM wecom_scene_request WHERE tenant_id=? AND actor_id=? AND request_id=?",
                    t,v.actor(),c.request().toString());
            replay=!prior.isEmpty();
            if(replay){
                if(!s.equals(prior.getFirst().get("slot_key")))throw stale();
                if(!prior.getFirst().get("scene_id").equals(id))return empty("EXPIRED");
            }
        }
        if(c.action()==Action.IMAGE && !c.scene().toString().equals(id))return empty("EXPIRED");
        if(id!=null){
            var row=db.queryForMap("SELECT * FROM wecom_scene_config WHERE tenant_id=? AND id=? AND slot_key=? FOR UPDATE",t,id,s);
            String phase=(String)row.get("phase");
            long expiry=(Long)row.get("expires_ms");
            if("ACTIVE".equals(phase) && (expiry<=now || (Long)row.get("generation")!=o.grant().generation())){
                retire(t,s,id);
                if(replay || !create)return empty("EXPIRED");
            }else{
                if(create && !replay)remember(c,s,UUID.fromString(id));
                var receipt=c.action()==Action.IMAGE && "ACTIVE".equals(phase)?open(t,id,(byte[])row.get("receipt")):null;
                return new Slot(UUID.fromString(id),phase,expiry,null,receipt);
            }
        }
        if(!create)return empty("EMPTY");
        if(now>=Math.min(o.grant().until(),v.cutoff()))return empty("EXPIRED");
        if(now<next)return empty("RATE_LIMIT");
        if(occupied(t,o.app())>=limit)return empty("QUOTA");
        // Verify key availability before an irreversible external request.
        RecordEnvelope.seal(key(),t,new byte[0]);
        byte[] random=new byte[18];
        RANDOM.nextBytes(random);
        String state=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        UUID scene=UUID.randomUUID();
        long expires=Math.min(now+600000,v.cutoff());
        db.update("""
                INSERT INTO wecom_scene_config(tenant_id,id,app_key,slot_key,scope_key,generation,state_hash,phase,created_ms,expires_ms,lease_ms)
                VALUES(?,?,?,?,?,?,?,'CREATING',?,?,?)
                """,t,scene.toString(),o.app(),s,o.domain().key(),o.grant().generation(),hash(state),now,expires,now+20000);
        db.update("UPDATE wecom_scene_quota SET next_ms=? WHERE tenant_id=? AND app_key=?",now+1000,t,o.app());
        db.update("UPDATE wecom_scene_slot SET current_id=? WHERE tenant_id=? AND slot_key=?",scene.toString(),t,s);
        remember(c,s,scene);
        return new Slot(scene,"CREATING",expires,state,null);
    }

    @Override public Slot finish(Owner o,UUID scene,Receipt value,boolean valid,long now){
        String t=o.domain().tenant(),id=scene.toString();
        String s=db.queryForObject("SELECT slot_key FROM wecom_scene_config WHERE tenant_id=? AND id=? AND scope_key=?",
                String.class,t,id,o.domain().key());
        var current=db.queryForMap("SELECT current_id,ended FROM wecom_scene_slot WHERE tenant_id=? AND slot_key=? FOR UPDATE",t,s);
        var r=db.queryForMap("SELECT * FROM wecom_scene_config WHERE tenant_id=? AND id=? FOR UPDATE",t,id);
        if(r.get("receipt")!=null || !Set.of("CREATING","UNKNOWN").contains(r.get("phase")))return empty("EXPIRED");
        if(value==null){
            db.update("UPDATE wecom_scene_config SET phase='UNKNOWN',revision=revision+1 WHERE tenant_id=? AND id=?",t,id);
            return empty("UNKNOWN");
        }
        long expiry=(Long)r.get("expires_ms");
        boolean active=valid && id.equals(current.get("current_id")) && "CREATING".equals(r.get("phase"))
                && (Long)r.get("lease_ms")>now && expiry>now && o.grant().until()>now
                && o.grant().generation()==(Long)r.get("generation") && !value.url().isEmpty();
        db.update("""
                UPDATE wecom_scene_config SET receipt=?,config_hash=?,activated=?,phase=?,revision=revision+1
                WHERE tenant_id=? AND id=? AND revision=?
                """,RecordEnvelope.seal(key(),t+id,JSON.writeValueAsBytes(value)),hash(value.id()),active,active?"ACTIVE":"UNKNOWN",t,id,r.get("revision"));
        if(!active){retire(t,s,id);return empty("EXPIRED");}
        return new Slot(scene,"ACTIVE",expiry,null,null);
    }

    @Override public void close(Visit v){
        String t=v.tenant(),capture=v.capture().toString();
        db.update("INSERT INTO wecom_scene_visit VALUES(?,?,1) ON DUPLICATE KEY UPDATE ended=1",t,capture);
        var rows=db.queryForList("SELECT slot_key,current_id FROM wecom_scene_slot WHERE tenant_id=? AND capture_id=? FOR UPDATE",t,capture);
        for(var r:rows)if(r.get("current_id")!=null)retire(t,(String)r.get("slot_key"),(String)r.get("current_id"));
        db.update("UPDATE wecom_scene_slot SET ended=1 WHERE tenant_id=? AND capture_id=?",t,capture);
    }
    @Override public void expire(Domain d,long now){
        var rows=db.queryForList("""
                SELECT c.slot_key,c.id FROM wecom_scene_config c JOIN wecom_scope_head h USING(tenant_id,scope_key)
                LEFT JOIN wecom_scope_run r ON r.tenant_id=h.tenant_id AND r.run_id=h.last_success_run
                WHERE c.tenant_id=? AND c.scope_key=? AND c.phase='ACTIVE'
                AND (c.expires_ms<=? OR h.generation<>c.generation OR h.paused=1 OR h.latest_attempt<>h.last_success_run
                     OR r.started_at IS NULL OR r.started_at<=UTC_TIMESTAMP(6)-INTERVAL 900 SECOND)
                ORDER BY c.slot_key LIMIT 100
                """,d.tenant(),d.key(),now);
        for(var r:rows)retire(d.tenant(),(String)r.get("slot_key"),(String)r.get("id"));
        db.update("""
                UPDATE wecom_scene_config SET phase='UNKNOWN',revision=revision+1
                WHERE tenant_id=? AND scope_key=? AND phase='CREATING' AND lease_ms<=?
                """,d.tenant(),d.key(),now);
    }

    @Override public Answer candidates(Call c,Owner o){
        var d=o.domain();
        String employee=hash(List.of(hash(List.of(d.corpId(),d.agentId(),d.identityScope())),o.user()));
        String event=Objects.toString(c.candidate(),"");
        var rows=db.query("""
                SELECT e.event_id,b.identity_hash,e.event_time,e.stream_seq,e.state FROM wecom_scene_slot s
                JOIN wecom_scene_config a USING(tenant_id,slot_key)
                JOIN wecom_scene_candidate b ON b.tenant_id=a.tenant_id AND b.state_hash=a.state_hash
                JOIN wecom_event_inbox e ON e.tenant_id=b.tenant_id AND e.event_id=b.event_id
                WHERE s.tenant_id=? AND s.slot_key=? AND s.ended=0 AND a.scope_key=? AND a.generation=?
                  AND a.receipt IS NOT NULL AND a.activated=1 AND e.scope_key=a.scope_key AND e.generation=a.generation
                  AND e.employee_key=? AND e.binding_revision=s.binding_revision AND e.change_type='add_external_contact'
                  AND e.uncertain=0 AND e.event_time*1000>a.created_ms AND e.event_time*1000<a.expires_ms
                  AND TIMESTAMPDIFF(MICROSECOND,'1970-01-01',e.received_at) DIV 1000 BETWEEN a.created_ms AND a.expires_ms-1
                  AND NOT EXISTS(SELECT 1 FROM wecom_event_conflict k WHERE k.tenant_id=e.tenant_id AND k.event_id=e.event_id)
                  AND e.event_id>? AND (?='' OR e.event_id=?) ORDER BY e.event_id LIMIT 21
                """,(r,i)->new Signal(UUID.fromString(r.getString(1)),r.getString(2),r.getLong(3),r.getLong(4),"APPLIED".equals(r.getString(5))),
                d.tenant(),slot(c.visit(),o),d.key(),o.grant().generation(),employee,Objects.toString(c.cursor(),""),event,event);
        String next=rows.size()>20?rows.get(19).event().toString():null;
        return new Answer(o.grant(),null,"OK",0,null,rows.stream().limit(20).toList(),next);
    }

    @Override public Job claim(Domain d,long now){
        db.update("""
                UPDATE wecom_scene_job j JOIN wecom_scene_config c ON c.tenant_id=j.tenant_id AND c.id=j.scene_id
                SET j.phase='DEAD',j.reason='DELETE_UNVERIFIED',j.revision=j.revision+1
                WHERE c.tenant_id=? AND c.scope_key=? AND j.phase='WORKING' AND j.attempts>=6 AND j.due_ms<=?
                """,d.tenant(),d.key(),now);
        var jobs=db.query("""
                SELECT c.id,j.revision,j.attempts,c.receipt FROM wecom_scene_job j
                JOIN wecom_scene_config c ON c.tenant_id=j.tenant_id AND c.id=j.scene_id
                JOIN wecom_scene_slot s ON s.tenant_id=c.tenant_id AND s.slot_key=c.slot_key
                WHERE c.tenant_id=? AND c.scope_key=? AND c.phase='RETIRING' AND c.receipt IS NOT NULL
                AND (s.current_id IS NULL OR s.current_id<>c.id) AND j.phase IN ('READY','WORKING') AND j.due_ms<=?
                ORDER BY j.due_ms LIMIT 1 FOR UPDATE OF j SKIP LOCKED
                """,(r,i)->new Job(d.tenant(),UUID.fromString(r.getString(1)),r.getLong(2)+1,r.getInt(3)+1,
                        open(d.tenant(),r.getString(1),r.getBytes(4))),d.tenant(),d.key(),now);
        if(jobs.isEmpty())return null;
        Job j=jobs.getFirst();
        db.update("UPDATE wecom_scene_job SET phase='WORKING',due_ms=?,revision=?,attempts=? WHERE tenant_id=? AND scene_id=?",
                now+60000,j.revision(),j.attempts(),j.tenant(),j.id().toString());
        return j;
    }
    @Override public void complete(Job j,boolean removed,long now){
        String phase=removed?"DONE":j.attempts()>=6?"DEAD":"READY";
        long due=now+(1000L<<Math.min(10,j.attempts()))+RANDOM.nextInt(1000);
        if(db.update("""
                UPDATE wecom_scene_job SET phase=?,due_ms=?,reason=?,revision=revision+1
                WHERE tenant_id=? AND scene_id=? AND phase='WORKING' AND revision=?
                """,phase,due,removed?null:"DELETE_UNVERIFIED",j.tenant(),j.id().toString(),j.revision())==1 && removed)
            db.update("UPDATE wecom_scene_config SET phase='REMOVED',revision=revision+1 WHERE tenant_id=? AND id=? AND phase='RETIRING'",
                    j.tenant(),j.id().toString());
    }
    @Override public Summary report(Domain d,int limit,boolean retry){
        var issues=db.query("""
                SELECT a.id,COALESCE(j.phase,a.phase),j.reason,COALESCE(j.attempts,0),
                GREATEST(0,? - a.created_ms),COALESCE(j.revision,a.revision)
                FROM wecom_scene_config a LEFT JOIN wecom_scene_job j ON a.tenant_id=j.tenant_id AND a.id=j.scene_id
                WHERE a.tenant_id=? AND a.scope_key=? AND a.phase IN ('UNKNOWN','RETIRING','CREATING')
                ORDER BY j.phase='DEAD' DESC,a.created_ms LIMIT 100
                """,(r,i)->new Issue(UUID.fromString(r.getString(1)),r.getString(2),r.getString(3),r.getInt(4),r.getLong(5),r.getLong(6)),
                System.currentTimeMillis(),d.tenant(),d.key());
        var counts=db.queryForMap("""
                SELECT COUNT(IF(phase='UNKNOWN',1,NULL)) AS unknowns,COUNT(IF(phase='RETIRING',1,NULL)) AS backlog
                FROM wecom_scene_config WHERE tenant_id=? AND scope_key=?
                """,d.tenant(),d.key());
        return new Summary(occupied(d.tenant(),hash(List.of(d.corpId(),d.agentId()))),limit,
                ((Number)counts.get("backlog")).intValue(),((Number)counts.get("unknowns")).intValue(),issues,retry);
    }
    @Override public void retry(Domain d,UUID id,long revision,UUID actor){
        if(db.update("""
                UPDATE wecom_scene_job j JOIN wecom_scene_config c ON c.tenant_id=j.tenant_id AND c.id=j.scene_id
                SET j.phase='READY',j.attempts=0,j.due_ms=0,j.revision=j.revision+1,j.retried_by=?
                WHERE c.tenant_id=? AND c.scope_key=? AND c.id=? AND c.phase='RETIRING' AND c.receipt IS NOT NULL
                AND j.phase='DEAD' AND j.revision=?
                """,actor.toString(),d.tenant(),d.key(),id.toString(),revision)!=1)throw stale();
    }
}
