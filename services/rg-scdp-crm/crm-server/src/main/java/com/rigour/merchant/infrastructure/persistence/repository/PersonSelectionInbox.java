package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.merchant.api.v1.model.WecomScene.Visit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Called inside the CRM receipt transaction. A gap is unacknowledged, so the original outbox retries it. */
final class PersonSelectionInbox {
    private final JdbcTemplate db;
    PersonSelectionInbox(JdbcTemplate db){this.db=db;}
    String accept(Selection s,String digest){
        var v=s.visit();
        String tenant=v.tenant(),id=s.id().toString();
        db.update("""
                INSERT INTO crm_match_selection_head(tenant_id,selection_id) VALUES(?,?)
                ON DUPLICATE KEY UPDATE revision=revision
                """,tenant,id);
        long last=db.queryForObject("SELECT revision FROM crm_match_selection_head WHERE tenant_id=? AND selection_id=? FOR UPDATE",Long.class,tenant,id);
        if(db.queryForObject("SELECT blocked FROM crm_match_selection_head WHERE tenant_id=? AND selection_id=?",Boolean.class,tenant,id))return "QUARANTINED";
        if(s.revision()>last+1)return "GAP";
        if(s.revision()<=last){
            var previous=db.queryForMap("""
                    SELECT digest,state FROM crm_match_selection_inbox WHERE tenant_id=? AND selection_id=? AND revision=?
                    """,tenant,id,s.revision());
            if(!digest.equals(previous.get("digest")))return block(tenant,id,digest);
            if(s.revision()<last)return "OBSOLETE";
            return "QUARANTINED".equals(previous.get("state"))?"QUARANTINED":"RECEIVED";
        }
        if(last>0){
            var old=find(tenant,id);
            if(old==null || !old.visit().equals(v) || !old.identity().equals(s.identity()) || !old.scope().equals(s.scope())
                    || old.binding()!=s.binding() || old.generation()!=s.generation() || !Objects.equals(old.event(),s.event())
                    || !Objects.equals(old.accountHash(),s.accountHash()) || old.added()!=s.added())return block(tenant,id,digest);
            db.update("""
                    UPDATE crm_match_selection_inbox SET state='SUPERSEDED'
                    WHERE tenant_id=? AND selection_id=? AND revision=? AND state='PENDING'
                    """,tenant,id,last);
        }
        boolean usable=eligible(s);
        db.update("""
                INSERT INTO crm_match_selection_inbox(tenant_id,selection_id,revision,digest,visit_id,capture_id,ownership_id,
                    store_id,actor_id,employee_id,scope_key,generation,binding_revision,identity_id,source_type,event_id,
                    added_ms,evidence,cutoff_ms,account_hash,state,received_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))
                """,tenant,id,s.revision(),digest,v.visit(),v.capture().toString(),v.ownership(),v.store(),v.actor(),v.employee(),
                s.scope(),s.generation(),s.binding(),s.identity(),s.source(),Objects.toString(s.event(),null),s.added(),s.evidence(),
                v.cutoff(),Objects.toString(s.accountHash(),""),usable?"PENDING":"QUARANTINED");
        db.update("UPDATE crm_match_selection_head SET revision=?,blocked=? WHERE tenant_id=? AND selection_id=?",
                s.revision(),!usable,tenant,id);
        return usable?"RECEIVED":"QUARANTINED";
    }
    private String block(String tenant,String id,String digest){
        db.update("UPDATE crm_match_selection_head SET blocked=1,conflict_digest=? WHERE tenant_id=? AND selection_id=?",digest,tenant,id);
        db.update("""
                UPDATE crm_match_selection_inbox SET state='QUARANTINED'
                WHERE tenant_id=? AND selection_id=? AND state='PENDING'
                """,tenant,id);
        return "QUARANTINED";
    }
    Selection find(String tenant,String id){return find(tenant,id,false);}
    Selection find(String tenant,String id,boolean replay){
        var rows=db.query("""
                SELECT i.* FROM crm_match_selection_inbox i JOIN crm_match_selection_head h USING(tenant_id,selection_id,revision)
                WHERE i.tenant_id=? AND i.selection_id=? AND h.blocked=0 AND (i.state='PENDING' OR (? AND i.state='CONFIRMED')) FOR SHARE
                """,(r,n)->new Selection(UUID.fromString(id),r.getLong("revision"),new Visit(tenant,r.getString("actor_id"),
                    r.getString("employee_id"),r.getString("store_id"),r.getString("ownership_id"),r.getString("visit_id"),
                    UUID.fromString(r.getString("capture_id")),r.getLong("cutoff_ms")),r.getString("scope_key"),
                    r.getLong("generation"),r.getLong("binding_revision"),r.getString("account_hash"),r.getString("identity_id"),
                    r.getString("source_type"),r.getString("event_id")==null?null:UUID.fromString(r.getString("event_id")),
                    r.getLong("added_ms"),r.getString("evidence")),tenant,id,replay);
        return rows.isEmpty()?null:rows.getFirst();
    }
    boolean eligible(Selection s){return eligible(s,false);}
    boolean eligible(Selection s,boolean historicalRead){
        var v=s.visit();
        if(s.generation()<1 || s.binding()<1 || s.added()<=0 || s.accountHash()==null || v.cutoff()<=0)return false;
        var versions=db.query("""
                SELECT r.added_at,r.observation_version,i.observation_version
                FROM crm_visit v JOIN crm_store_summary q USING(tenant_id,store_id)
                JOIN crm_store_ownership o ON o.tenant_id=v.tenant_id AND o.store_id=v.store_id AND o.id=v.ownership_id
                    AND o.owner_employee_id=v.salesperson_id
                    AND (? OR (o.ended_at IS NULL AND o.hold_reason IS NULL
                      AND o.deadline_at>UTC_TIMESTAMP(6) AND q.deadline_at>UTC_TIMESTAMP(6)
                      AND q.current_ownership_id=v.ownership_id AND q.owner_employee_id=v.salesperson_id))
                JOIN crm_wecom_identity i ON i.tenant_id=v.tenant_id AND i.id=?
                JOIN crm_wecom_relation r ON r.tenant_id=i.tenant_id AND r.identity_id=i.id AND r.employee_id=?
                JOIN crm_wecom_fence f ON f.tenant_id=r.tenant_id AND f.scope_key=r.auth_scope
                WHERE v.tenant_id=? AND v.id=? AND v.capture_ref=? AND v.store_id=? AND v.salesperson_id=?
                AND v.ownership_id=?
                AND q.record_status='ACTIVE' AND v.status_code IN ('IN_PROGRESS','SUBMITTED','EFFECTIVE')
                AND COALESCE(v.review_source,'')<>'CANCELLED' AND i.identity_scope IS NOT NULL
                AND f.paused=0 AND f.generation=? AND r.auth_scope=? AND r.binding_revision=? AND r.active=1
                AND r.ended_at IS NULL AND r.added_at>=? AND r.added_at<TIMESTAMPADD(MICROSECOND,1000,?) FOR SHARE
                """,(r,n)->hash(List.of(v,s.scope(),s.generation(),s.binding(),s.accountHash(),s.identity(),
                        r.getTimestamp(1).getTime(),r.getLong(2),r.getLong(3),Objects.toString(s.event(),""))),
                historicalRead,s.identity(),v.employee(),v.tenant(),v.visit(),v.capture().toString(),v.store(),v.employee(),v.ownership(),
                s.generation(),s.scope(),s.binding(),new java.sql.Timestamp(s.added()),new java.sql.Timestamp(s.added()));
        return versions.size()==1 && s.evidence().equals(versions.getFirst());
    }
}
