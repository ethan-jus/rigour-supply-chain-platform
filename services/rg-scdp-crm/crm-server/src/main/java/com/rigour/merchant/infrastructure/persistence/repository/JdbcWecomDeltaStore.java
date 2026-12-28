package com.rigour.merchant.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.cache.QueryCache;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcWecomDeltaStore implements WecomDeltaStore {
    private final JdbcTemplate db;
    private final WecomFence fence;
    private final Environment env;
    private final String keyVersion;
    private final QueryCache cache;
    private static final ObjectMapper JSON=new ObjectMapper();
    public JdbcWecomDeltaStore(JdbcTemplate db,WecomFence fence,Environment env,
            @Value("${crm.wecom.detail-key-version:}") String keyVersion,Optional<QueryCache> cache){
        this.db=db;this.fence=fence;this.env=env;this.keyVersion=keyVersion;this.cache=cache.orElseGet(QueryCache::disabled);
    }
    private static StateConflictException conflict(){return new StateConflictException("客户变更需重新核对");}
    static String hash(String text){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    @Override @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void reject(Command c,String digest,String reason){
        var m=c.message();
        db.update("""
                INSERT INTO crm_wecom_delta_rejection VALUES(?,?,?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE reason=reason
                """,m.subject().tenantId(),m.eventId().toString(),m.scopeKey(),digest,reason);
    }
    @Override @Transactional(isolation=Isolation.READ_COMMITTED)
    public Ack apply(Command c,Instant expires,String digest){
        var m=c.message();
        var tenant=m.subject().tenantId();
        fence.apply(m,expires,digest,()->{
            try{
                db.update("INSERT INTO crm_wecom_delta_receipt VALUES(?,?,?,?,?,?)",tenant,m.eventId().toString(),
                        m.scopeKey(),c.refreshId().toString(),c.observationVersion(),digest);
            }catch(org.springframework.dao.DuplicateKeyException duplicate){throw conflict();}
            merge(c);
            cache.changed(tenant);
        });
        var receipts=db.query("""
                SELECT refresh_id,revision FROM crm_wecom_delta_receipt
                WHERE tenant_id=? AND event_id=? AND scope_key=? AND command_hash=?
                """,(r,i)->new Ack(m.eventId(),UUID.fromString(r.getString(1)),"APPLIED",r.getLong(2)),
                tenant,m.eventId().toString(),m.scopeKey(),digest);
        if(receipts.size()!=1 || !expires.isAfter(Instant.now()))throw conflict();
        return receipts.getFirst();
    }

    void advance(String tenant,String identity,long version){
        db.update("""
                INSERT INTO crm_wecom_identity_floor VALUES(?,?,0)
                ON DUPLICATE KEY UPDATE revision=revision
                """,tenant,identity);
        if(db.update("UPDATE crm_wecom_identity_floor SET revision=? WHERE tenant_id=? AND identity_key=? AND revision<?",
                version,tenant,identity,version)!=1)throw conflict();
    }

    private record Identity(long id,String domain,String external,long version,String name,String avatar){}
    boolean merge(Command c){
        var q=c.message().subject();
        var f=c.fact();
        var t=q.tenantId();
        String key=hash(JSON.writeValueAsString(List.of(q.identityScope(),f.externalUserId())));
        var observed=Timestamp.from(c.observedAt());
        long v=c.observationVersion();
        advance(t,key,v);
        db.update("""
                INSERT INTO crm_wecom_identity(id,tenant_id,identity_key,display_name,created_at)
                VALUES(?,?,?,?,UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE id=id
                """,IdWorker.getId(),t,key,Objects.requireNonNullElse(f.displayName(),"企微客户"));
        var old=db.queryForObject("""
                SELECT id,identity_scope,external_userid,observation_version,display_name,avatar_url FROM crm_wecom_identity
                WHERE tenant_id=? AND identity_key=? FOR UPDATE
                """,(r,i)->new Identity(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6)),t,key);
        if(old==null || (old.domain()!=null || old.external()!=null)
                && (!q.identityScope().equals(old.domain()) || !f.externalUserId().equals(old.external())))throw conflict();
        // A different employee may already have delivered a newer identity. Do not acknowledge a stale observation.
        if(old.version()>=v)throw conflict();
        boolean changed=old.domain()==null || f.displayName()!=null && !f.displayName().equals(old.name())
                || f.avatarUrl()!=null && !f.avatarUrl().equals(old.avatar());
        if(!changed && "SNAPSHOT".equals(c.message().changeType())){
            db.update("UPDATE crm_wecom_identity SET observation_version=?,observed_at=? WHERE tenant_id=? AND id=?",
                    v,observed,t,old.id());
            return relationship(c,old.id(),key);
        }
        try{
            db.update("""
                    UPDATE crm_wecom_identity SET identity_scope=?,external_userid=?,observation_version=?,observed_at=?,
                    display_name=COALESCE(?,display_name),name_version=IF(? IS NULL,name_version,?),
                    avatar_url=COALESCE(?,avatar_url),avatar_version=IF(? IS NULL,avatar_version,?),
                    avatar_observed_at=IF(? IS NULL,avatar_observed_at,?) WHERE tenant_id=? AND id=?
                    """,q.identityScope(),f.externalUserId(),v,observed,f.displayName(),f.displayName(),v,
                    f.avatarUrl(),f.avatarUrl(),v,f.avatarUrl(),observed,t,old.id());
        }catch(org.springframework.dao.DuplicateKeyException otherIdentity){throw conflict();}
        relationship(c,old.id(),key);
        return true;
    }

    private record Interval(Instant start,boolean active,String scope,String auth,long binding,long version,long sequence,String name,Timestamp end){}
    private boolean relationship(Command c,long id,String key){
        var m=c.message();var q=m.subject();var t=q.tenantId();var employee=q.employeeId();
        var start=c.fact().addedAt();
        String source="SNAPSHOT".equals(m.changeType())?"SNAPSHOT":"DELTA";
        var intervals=db.query("""
                SELECT added_at,active,scope_key,auth_scope,binding_revision,observation_version,last_event_seq,employee_name,ended_at
                FROM crm_wecom_relation WHERE tenant_id=? AND identity_id=? AND employee_id=?
                ORDER BY added_at DESC FOR UPDATE
                """,(r,i)->new Interval(r.getTimestamp(1).toInstant(),r.getBoolean(2),r.getString(3),r.getString(4),
                        r.getLong(5),r.getLong(6),r.getLong(7),r.getString(8),r.getTimestamp(9)),t,id,employee);
        var prev=intervals.stream().filter(Interval::active).findFirst().orElse(null);
        var scope=hash(q.identityScope());
        var added=Timestamp.from(start);
        var now=Timestamp.from(c.observedAt());
        // A delete hint cannot prove removal. A fresh follow after that event is a distinct interval.
        if(("del_external_contact".equals(m.changeType()) || "del_follow_user".equals(m.changeType()))
                && !start.isAfter(m.occurredAt()))throw conflict();
        if(prev!=null){
            if(!prev.scope().equals(scope) || prev.auth()!=null && (!prev.auth().equals(m.scopeKey()) || prev.binding()!=q.bindingRevision())
                    || prev.version()>=c.observationVersion() || prev.sequence()>m.streamSeq()
                    || start.isBefore(prev.start()) || !prev.start().equals(intervals.getFirst().start()))throw conflict();
            if(start.isAfter(prev.start())){
                db.update("""
                        UPDATE crm_wecom_relation SET active=0,ended_at=?,end_basis='NEW_FOLLOW_INTERVAL'
                        WHERE tenant_id=? AND identity_id=? AND employee_id=? AND active=1
                        """,added,t,id,employee);
                prev=null;
            }
        }
        if(prev==null){
            if(!intervals.isEmpty() && (!start.isAfter(intervals.getFirst().start())
                    || intervals.getFirst().end()!=null && !start.isAfter(intervals.getFirst().end().toInstant())))throw conflict();
            db.update("""
                    INSERT INTO crm_wecom_relation(tenant_id,identity_id,scope_key,employee_id,employee_name,
                    added_at,active,acquisition,observed_at,auth_scope,binding_revision,observation_version,last_event_seq,source_type)
                    VALUES(?,?,?,?,?,?,1,0,?,?,?,?,?,?)
                    """,t,id,scope,employee,c.employeeName(),added,now,m.scopeKey(),q.bindingRevision(),c.observationVersion(),m.streamSeq(),source);
        }else{
            db.update("""
                    UPDATE crm_wecom_relation SET employee_name=?,observed_at=?,auth_scope=?,binding_revision=?,
                    observation_version=?,last_event_seq=?,source_type=?
                    WHERE tenant_id=? AND identity_id=? AND employee_id=? AND added_at=?
                    """,c.employeeName(),now,m.scopeKey(),q.bindingRevision(),c.observationVersion(),m.streamSeq(),source,t,id,employee,added);
        }
        String aad=JSON.writeValueAsString(List.of(t,m.scopeKey(),key,employee,start.getEpochSecond()));
        var prior=db.query("""
                SELECT key_version,ciphertext FROM crm_wecom_relation_detail
                WHERE tenant_id=? AND identity_id=? AND employee_id=? AND added_at=? FOR UPDATE
                """,(r,i)->open(r.getString(1),aad,r.getBytes(2)),t,id,employee,added);
        var n=c.fact().notes();
        var old=prior.isEmpty()?new Notes(null,null,null,null):prior.getFirst();
        var merged=new Notes(n.remark()==null?old.remark():n.remark(),n.description()==null?old.description():n.description(),
                n.mobiles()==null?old.mobiles():n.mobiles(),mergeTags(n.tags(),old.tags()),
                n.addWay()==null?old.addWay():n.addWay());
        if(!prior.isEmpty() && merged.equals(old) && "SNAPSHOT".equals(source))
            return prev==null || prev.auth()==null || !c.employeeName().equals(prev.name());
        var sealed=RecordEnvelope.seal(secret(keyVersion),aad,JSON.writeValueAsBytes(merged));
        db.update("""
                INSERT INTO crm_wecom_relation_detail VALUES(?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE key_version=VALUES(key_version),ciphertext=VALUES(ciphertext)
                """,t,id,employee,added,keyVersion,sealed);
        return true;
    }
    // Membership comes from the current observation. Only fill missing labels for surviving IDs.
    static List<Tag> mergeTags(List<Tag> current,List<Tag> prior){
        if(current==null)return prior;
        if(current.isEmpty() || prior==null || prior.isEmpty())return current;
        var byId=new HashMap<String,Tag>();
        for(var tag:prior)if(tag.id()!=null)byId.put(tag.id(),tag);
        return current.stream().map(t->t.fillFrom(byId.get(t.id()))).toList();
    }
    private String secret(String version){
        if(!version.matches("[A-Z0-9_]{1,32}"))throw new IllegalStateException("KEY_UNAVAILABLE");
        return env.getRequiredProperty("WECOM_DETAIL_KEK_"+version);
    }
    Notes open(String version,String aad,byte[] bytes){
        return JSON.readValue(RecordEnvelope.open(secret(version),aad,bytes),Notes.class);
    }
}
