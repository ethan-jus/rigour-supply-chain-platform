package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.merchant.application.port.out.WecomSnapshotStore;
import com.rigour.shared.cache.QueryCache;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcWecomSnapshotStore implements WecomSnapshotStore {
    private final JdbcTemplate db;
    private final JdbcWecomFence fence;
    private final JdbcWecomDeltaStore delta;
    private final Environment env;
    private final String version;
    private final QueryCache cache;
    private static final ObjectMapper JSON=new ObjectMapper();
    public JdbcWecomSnapshotStore(JdbcTemplate db,JdbcWecomFence fence,JdbcWecomDeltaStore delta,
            Environment env,@Value("${crm.wecom.detail-key-version:}") String version,Optional<QueryCache> cache){
        this.db=db;this.fence=fence;this.delta=delta;this.env=env;this.version=version;
        this.cache=cache.orElseGet(QueryCache::disabled);
    }
    private static void require(boolean ok){
        if(!ok)throw new StateConflictException("对账批次需重新核查");
    }
    private String key(String v){
        require(v.matches("[A-Z0-9_]{1,32}"));
        return env.getRequiredProperty("WECOM_DETAIL_KEK_"+v);
    }
    private record Batch(long epoch,String digest,String state,String root,int count,String seal){}
    private static String legacy(Run r){return JdbcWecomDeltaStore.hash(r.subject().identityScope());}
    private List<Prior> active(Run r){
        return db.query("""
                SELECT i.identity_key,a.added_at,a.auth_scope,a.binding_revision FROM crm_wecom_relation a
                JOIN crm_wecom_identity i ON i.tenant_id=a.tenant_id AND i.id=a.identity_id
                WHERE a.tenant_id=? AND a.employee_id=? AND a.scope_key=? AND a.active=1 ORDER BY i.identity_key
                """,(rs,n)->{
                    require(rs.getString(3)==null || r.scope().equals(rs.getString(3))
                            && rs.getLong(4)==r.subject().bindingRevision());
                    return new Prior(rs.getString(1),rs.getTimestamp(2).toInstant().getEpochSecond());
                },r.tenant(),r.subject().employeeId(),legacy(r));
    }
    @Override @Transactional(isolation=Isolation.READ_COMMITTED)
    public Reply execute(Call c,Instant expires){
        var r=c.run();var t=r.tenant();var id=r.id().toString();var digest=hash(r);
        fence.guard(r.subject(),r.scope(),expires);
        var rows=db.query("""
                SELECT epoch,run_digest,state,root_digest,row_count,seal_digest FROM crm_wecom_snapshot_run
                WHERE tenant_id=? AND scope_key=? AND employee_key=? ORDER BY epoch DESC LIMIT 1 FOR UPDATE
                """,(rs,n)->new Batch(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5),rs.getString(6)),
                t,r.scope(),r.employee());
        Batch b=rows.isEmpty()?null:rows.getFirst();
        if(b==null || b.epoch()<r.epoch()){
            require(c.step()==Step.BEGIN);
            db.update("""
                    INSERT INTO crm_wecom_snapshot_run(tenant_id,run_id,scope_key,employee_key,epoch,run_digest,state,root_digest,started_at)
                    VALUES(?,?,?,?,?,?,'FETCHING',?,UTC_TIMESTAMP(6))
                    """,t,id,r.scope(),r.employee(),r.epoch(),digest,digest);
            b=new Batch(r.epoch(),digest,"FETCHING",digest,0,null);
        }
        require(b.epoch()==r.epoch() && b.digest().equals(digest));
        int count=b.count();String root=b.root(),state=b.state();
        Proof proof=null;
        switch(c.step()){
            case PAGE -> {
                var p=c.page();var h=hash(p);
                if(p.number()<=count){
                    require(h.equals(db.queryForObject("""
                            SELECT page_hash FROM crm_wecom_snapshot_page WHERE tenant_id=? AND run_id=? AND page_no=?
                            """,String.class,t,id,p.number())));
                }else{
                    require(state.equals("FETCHING") && p.number()==count+1 && root.equals(p.previous()));
                    var bytes=RecordEnvelope.seal(key(version),hash(List.of(digest,p.number(),h)),JSON.writeValueAsBytes(p));
                    db.update("INSERT INTO crm_wecom_snapshot_page VALUES(?,?,?,?,?,?,?,?,?)",
                            t,id,p.number(),p.item().identity(r),h,version,bytes,p.item().removal()!=null,p.item().version());
                    root=h;count++;
                    db.update("UPDATE crm_wecom_snapshot_run SET root_digest=?,row_count=? WHERE tenant_id=? AND run_id=?",root,count,t,id);
                }
            }
            case SEAL -> {
                var s=c.seal();
                require(s!=null && root.equals(s.root()) && count==s.count() && s.h1()>=r.h0());
                if(b.seal()!=null)require(b.seal().equals(hash(s)));
                else{
                    validateList(r,s);
                    state="SEALED";
                    db.update("UPDATE crm_wecom_snapshot_run SET state=?,seal_digest=? WHERE tenant_id=? AND run_id=?",state,hash(s),t,id);
                }
            }
            case APPLY,STATUS -> {
                if(c.step()==Step.STATUS && c.seal()!=null)require(hash(c.seal()).equals(b.seal()));
                if(c.step()==Step.APPLY)require(c.number()>0 && b.seal()!=null && b.seal().equals(hash(c.seal())));
                if(c.number()>0)proof=receipt(r,c.number());
                if(c.step()==Step.APPLY && proof==null){
                    require(!state.equals("COMPLETE") && c.number()<=count);
                    proof=apply(r,c.number());
                    state="APPLYING";
                    db.update("UPDATE crm_wecom_snapshot_run SET state=? WHERE tenant_id=? AND run_id=?",state,t,id);
                }
            }
            case COMPLETE -> {
                require(b.seal()!=null && b.seal().equals(hash(c.seal())));
                if(!state.equals("COMPLETE")){
                    require(count==db.queryForObject("SELECT COUNT(*) FROM crm_wecom_snapshot_receipt WHERE tenant_id=? AND run_id=?",
                            Integer.class,t,id));
                    db.update("""
                            INSERT INTO crm_wecom_sync(tenant_id,scope_key,employee_id,sequence_no,observed_at,payload_hash,coverage_from)
                            VALUES(?,?,?,1,UTC_TIMESTAMP(6),?,UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE sequence_no=sequence_no+1,
                            observed_at=UTC_TIMESTAMP(6),payload_hash=VALUES(payload_hash)
                            """,t,legacy(r),r.subject().employeeId(),b.seal());
                    state="COMPLETE";
                    db.update("UPDATE crm_wecom_snapshot_run SET state=?,finished_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND run_id=?",state,t,id);
                    cache.changed(t);
                }
            }
            default -> { }
        }
        var reply=new Reply(hash(c),state,count,root,c.step()==Step.BEGIN?active(r):List.of(),proof);
        require(expires.isAfter(Instant.now()) && c.deadline()>System.currentTimeMillis());
        return reply;
    }
    private void validateList(Run r,Seal s){
        var all=new HashSet<String>();var included=new TreeSet<String>();
        db.query("""
                SELECT identity_key,is_removal FROM crm_wecom_snapshot_page WHERE tenant_id=? AND run_id=?
                """,rs->{all.add(rs.getString(1));if(!rs.getBoolean(2))included.add(rs.getString(1));},r.tenant(),r.id().toString());
        var prior=active(r);
        require(all.size()==s.count() && hash(included).equals(s.listDigest())
                && prior.stream().allMatch(p->all.contains(p.identity())) && included.size()*2>=prior.size());
        if(included.isEmpty()){
            require(s.count()==0 && r.h0()==s.h1() && db.queryForList("""
                    SELECT 1 FROM crm_wecom_relation WHERE tenant_id=? AND employee_id=? AND scope_key=? LIMIT 1
                    """,r.tenant(),r.subject().employeeId(),legacy(r)).isEmpty());
        }
    }
    private Proof receipt(Run r,int number){
        return db.query("""
                SELECT p.identity_key,p.version,a.revision,a.result,a.applied_digest FROM crm_wecom_snapshot_page p
                JOIN crm_wecom_snapshot_receipt a USING(tenant_id,run_id,page_no)
                WHERE p.tenant_id=? AND p.run_id=? AND p.page_no=?
                """,(rs,i)->new Proof(hash(r),rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getString(4),rs.getString(5)),
                r.tenant(),r.id().toString(),number).stream().findFirst().orElse(null);
    }
    private Proof apply(Run r,int number){
        var t=r.tenant();var id=r.id().toString();
        var page=db.queryForObject("""
                SELECT page_hash,key_version,ciphertext,identity_key FROM crm_wecom_snapshot_page
                WHERE tenant_id=? AND run_id=? AND page_no=? FOR UPDATE
                """,(rs,i)->{
                    var h=rs.getString(1);
                    var bytes=RecordEnvelope.open(key(rs.getString(2)),hash(List.of(hash(r),number,h)),rs.getBytes(3));
                    var p=JSON.readValue(bytes,Page.class);
                    require(p.number()==number && hash(p).equals(h) && p.item().identity(r).equals(rs.getString(4)));
                    return p;
                },t,id,number);
        var item=page.item();
        String result=item.removal()!=null?remove(r,item):delta.merge(command(r,page))?"UPDATED":"UNCHANGED";
        db.update("INSERT INTO crm_wecom_snapshot_receipt VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(6))",
                t,id,number,result,item.version(),hash(page));
        if(!result.equals("UNCHANGED"))cache.changed(t);
        return receipt(r,number);
    }
    private String remove(Run r,Item item){
        var m=item.removal();var q=r.subject();var t=r.tenant();
        delta.advance(t,item.identity(r),item.version());
        var ids=db.query("""
                SELECT id,identity_scope,external_userid,observation_version FROM crm_wecom_identity
                WHERE tenant_id=? AND identity_key=? FOR UPDATE
                """,(rs,n)->{
                    require(q.identityScope().equals(rs.getString(2)) && item.external().equals(rs.getString(3))
                            && rs.getLong(4)<item.version());
                    return rs.getLong(1);
                },t,item.identity(r));
        if(m.addedAt()==0){
            require(ids.isEmpty() || db.queryForList("""
                    SELECT 1 FROM crm_wecom_relation WHERE tenant_id=? AND identity_id=? AND employee_id=?
                    AND (active=1 OR added_at>=?) FOR UPDATE
                    """,t,ids.getFirst(),q.employeeId(),Timestamp.from(Instant.ofEpochSecond(m.deletedAt()))).isEmpty());
        }else{
            require(!ids.isEmpty() && db.update("""
                    UPDATE crm_wecom_relation SET active=0,ended_at=?,end_basis='SNAPSHOT_DELETE',observation_version=?,
                    observed_at=?,last_event_seq=? WHERE tenant_id=? AND identity_id=? AND employee_id=? AND scope_key=?
                    AND active=1 AND added_at=? AND auth_scope=? AND binding_revision=? AND observation_version<? AND last_event_seq<?
                    """,Timestamp.from(Instant.ofEpochSecond(m.deletedAt())),item.version(),Timestamp.from(item.observedAt()),
                    r.h0(),t,ids.getFirst(),q.employeeId(),legacy(r),Timestamp.from(Instant.ofEpochSecond(m.addedAt())),
                    r.scope(),q.bindingRevision(),item.version(),m.sequence())==1);
        }
        return "DELETED";
    }
}
