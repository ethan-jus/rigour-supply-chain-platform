package com.rigour.integration.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.integration.application.service.wecom.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.ScopeModels.Failure;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcSnapshotJournal implements SnapshotJournal {
    private final JdbcTemplate db;
    private final EventEnvelope crypto;
    public JdbcSnapshotJournal(JdbcTemplate db,EventEnvelope crypto){this.db=db;this.crypto=crypto;}
    private static void require(boolean ok,String reason){if(!ok)throw new Failure(reason);}
    private static String identity(Request q){return hash(List.of(q.corpId(),q.agentId(),q.identityScope()));}
    private static String employee(Request q){return hash(List.of(identity(q),q.userid()));}
    private static String id(Run r){return r.id().toString();}
    private static final String ACTIVE="""
            FROM wecom_scope_head h JOIN wecom_scope_run s ON s.tenant_id=h.tenant_id AND s.run_id=h.last_success_run
            JOIN wecom_scope_member m ON m.tenant_id=h.tenant_id AND m.run_id=s.run_id
            JOIN wecom_employee_binding b ON b.tenant_id=h.tenant_id AND b.corp_key=h.corp_key AND b.live=1
            AND b.employee_id=m.employee_id AND b.user_key=m.user_key AND b.revision=m.binding_revision
            JOIN wecom_scope_notice n ON n.tenant_id=h.tenant_id AND n.scope_key=h.scope_key AND n.generation=h.generation
            WHERE h.tenant_id=? AND h.scope_key=? AND h.latest_attempt=h.last_success_run AND h.paused=0
            AND n.paused=0 AND n.acknowledged_at IS NOT NULL AND m.reason='ALIGNED'
            AND s.started_at>=UTC_TIMESTAMP(6)-INTERVAL 900 SECOND
            """;
    public List<Staff> staff(Domain d){
        return db.query("SELECT m.employee_id,m.userid,h.generation,m.binding_revision,m.employee_name "+ACTIVE,
                (rs,i)->new Staff(new Request(d.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),
                        rs.getString(1),rs.getString(2),rs.getLong(3),rs.getLong(4)),rs.getString(5)),d.tenant(),d.key());
    }
    private void authorized(Request q,String scope){
        require(db.queryForList("SELECT h.generation "+ACTIVE+"""
                AND h.generation=? AND m.employee_id=? AND m.user_key=CAST(? AS BINARY) AND m.binding_revision=? FOR SHARE
                """,q.tenantId(),scope,q.generation(),q.employeeId(),q.userid(),q.bindingRevision()).size()==1,"REVOKED");
    }
    private record Stream(long epoch,long high){}
    private Stream lock(Request q){
        return db.queryForObject("""
                SELECT snapshot_epoch,high_seq FROM wecom_event_stream
                WHERE tenant_id=? AND identity_key=? AND employee_key=? FOR UPDATE
                """,(rs,i)->new Stream(rs.getLong(1),rs.getLong(2)),q.tenantId(),identity(q),employee(q));
    }
    public Run start(Domain d,Staff staff,String mode){
        var q=staff.request();String t=d.tenant(),key=identity(q),user=employee(q);
        db.update("""
                INSERT INTO wecom_event_stream(tenant_id,identity_key,employee_key) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE high_seq=high_seq
                """,t,key,user);
        var stream=lock(q);
        authorized(q,d.key());
        if(stream.epoch()>0){
            db.update("""
                    UPDATE wecom_snapshot_run SET state='PAUSED',error_code='EXPIRED',finished_at=UTC_TIMESTAMP(6)
                    WHERE tenant_id=? AND identity_key=? AND employee_key=? AND epoch=? AND finished_at IS NULL
                    AND lease_until<=UTC_TIMESTAMP(6)
                    """,t,key,user,stream.epoch());
            require(db.queryForList("""
                    SELECT 1 FROM wecom_snapshot_run WHERE tenant_id=? AND identity_key=? AND employee_key=?
                    AND epoch=? AND finished_at IS NULL FOR UPDATE
                    """,t,key,user,stream.epoch()).isEmpty(),"BUSY");
        }
        var r=new Run(q,UUID.randomUUID(),stream.epoch()+1,stream.high(),staff.name());
        db.update("UPDATE wecom_event_stream SET snapshot_epoch=? WHERE tenant_id=? AND identity_key=? AND employee_key=?",
                r.epoch(),t,key,user);
        db.update("""
                INSERT INTO wecom_snapshot_run(tenant_id,run_id,scope_key,identity_key,employee_key,epoch,generation,
                binding_revision,mode,h0,lease_until,started_at,state,root_digest)
                VALUES(?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6)+INTERVAL 90 SECOND,UTC_TIMESTAMP(6),'FETCHING',?)
                """,t,id(r),d.key(),key,user,r.epoch(),q.generation(),q.bindingRevision(),mode,r.h0(),hash(r));
        return r;
    }
    private record Batch(String scope,String state,int count,String root,long h1){}
    private Batch guard(Run r,String... allowed){
        var q=r.subject();
        var rows=db.query("""
                SELECT scope_key,state,row_count,root_digest,h1 FROM wecom_snapshot_run
                WHERE tenant_id=? AND run_id=? AND identity_key=? AND employee_key=? AND generation=? AND binding_revision=?
                AND epoch=? AND h0=? AND lease_until>UTC_TIMESTAMP(6) AND finished_at IS NULL FOR UPDATE
                """,(rs,i)->new Batch(rs.getString(1),rs.getString(2),rs.getInt(3),rs.getString(4),rs.getLong(5)),
                r.tenant(),id(r),identity(q),employee(q),q.generation(),q.bindingRevision(),r.epoch(),r.h0());
        require(rows.size()==1 && (allowed.length==0 || Arrays.asList(allowed).contains(rows.getFirst().state())),"LEASE_LOST");
        var b=rows.getFirst();
        authorized(q,b.scope());
        require(db.update("""
                UPDATE wecom_snapshot_run SET lease_until=UTC_TIMESTAMP(6)+INTERVAL 90 SECOND
                WHERE tenant_id=? AND run_id=? AND lease_until>UTC_TIMESTAMP(6)
                """,r.tenant(),id(r))==1,"LEASE_LOST");
        return b;
    }
    public void renew(Run r){guard(r);}
    public void stop(Run r,String reason){
        String state=Set.of("REVOKED","RATE_LIMIT","RETRY_EXHAUSTED","STAGE_ONLY","COVERAGE_OFF","REPLAY_PENDING")
                .contains(reason)?"PAUSED":"BLOCKED";
        db.update("""
                UPDATE wecom_snapshot_run SET state=?,error_code=?,finished_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND run_id=? AND epoch=? AND finished_at IS NULL AND lease_until>UTC_TIMESTAMP(6)
                """,state,reason.matches("[A-Z_]{1,48}")?reason:"UNAVAILABLE",r.tenant(),id(r),r.epoch());
    }
    private static String context(Run r,int pass,int page,String h){return hash(List.of(hash(r),pass,page,h));}
    private Listing listing(Run r,int pass,int no,String previous,String digest,String key,byte[] bytes){
        var l=crypto.open(key,context(r,pass,no,digest),bytes,Listing.class);
        require(hash(List.of(previous,l)).equals(digest),"PAGE_MISMATCH");
        return l;
    }
    public void list(Run r,int pass,int no,Listing page,String key){
        guard(r,"FETCHING");
        var last=db.query("""
                SELECT page_no,previous_hash,page_hash,key_version,ciphertext FROM wecom_snapshot_page
                WHERE tenant_id=? AND run_id=? AND pass_no=? ORDER BY page_no DESC LIMIT 1
                """,(rs,i)->{
                    require(rs.getInt(1)==no-1,"PAGE_MISMATCH");
                    var prior=listing(r,pass,no-1,rs.getString(2),rs.getString(3),rs.getString(4),rs.getBytes(5));
                    require(!prior.next().isEmpty() && prior.next().equals(page.cursor()),"BAD_CURSOR");
                    return rs.getString(3);
                },r.tenant(),id(r),pass);
        require(!last.isEmpty() || no==1 && page.cursor().isEmpty(),"PAGE_MISMATCH");
        String prev=last.isEmpty()?hash(r):last.getFirst(),digest=hash(List.of(prev,page));
        db.update("INSERT INTO wecom_snapshot_page VALUES(?,?,?,?,?,?,?,?,?)",
                r.tenant(),id(r),pass,no,prev,digest,key,crypto.seal(key,context(r,pass,no,digest),page),page.next().isEmpty());
    }
    private String manifest(Run r,int pass){
        var ids=new TreeSet<String>();var cursors=new HashSet<String>();
        var chain=new Object(){String cursor="",root=hash(r);};
        db.query("""
                SELECT page_no,previous_hash,page_hash,key_version,ciphertext,terminal FROM wecom_snapshot_page
                WHERE tenant_id=? AND run_id=? AND pass_no=? ORDER BY page_no
                """,rs->{
                    int no=rs.getInt(1);
                    require(no==cursors.size()+1 && chain.root.equals(rs.getString(2)) && cursors.add(chain.cursor),"PAGE_MISMATCH");
                    var l=listing(r,pass,no,chain.root,rs.getString(3),rs.getString(4),rs.getBytes(5));
                    require(chain.cursor.equals(l.cursor()) && rs.getBoolean(6)==l.next().isEmpty(),"BAD_CURSOR");
                    for(var ext:l.ids())require(ids.add(hash(List.of(r.subject().identityScope(),ext))),"DUPLICATE");
                    chain.cursor=l.next();chain.root=rs.getString(3);
                },r.tenant(),id(r),pass);
        require(!cursors.isEmpty() && chain.cursor.isEmpty(),"BAD_CURSOR");
        return hash(ids);
    }
    public void freeze(Run r,Page page,DeltaStore.Stamp stamp,String key){
        var b=guard(r,"FETCHING");var item=page.item();String h=hash(page);
        require(page.number()==b.count()+1 && page.previous().equals(b.root()) && identity(r.subject()).equals(stamp.identity())
                && hash(List.of(stamp.identity(),item.external())).equals(stamp.customer()) && item.version()==stamp.version()+1
                && item.arrivals()==stamp.arrivals(),"PAGE_MISMATCH");
        db.update("""
                INSERT INTO wecom_observation(tenant_id,identity_key,external_key) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE version=version
                """,r.tenant(),stamp.identity(),stamp.customer());
        require(db.update("""
                UPDATE wecom_observation SET version=version+1 WHERE tenant_id=? AND identity_key=? AND external_key=?
                AND version=? AND arrivals=?
                """,r.tenant(),stamp.identity(),stamp.customer(),stamp.version(),stamp.arrivals())==1,"REFRESH_REQUIRED");
        db.update("""
                INSERT INTO wecom_snapshot_item(tenant_id,run_id,item_no,identity_hash,external_key,page_hash,key_version,
                ciphertext,version,arrivals) VALUES(?,?,?,?,?,?,?,?,?,?)
                """,r.tenant(),id(r),page.number(),item.identity(r),stamp.customer(),h,key,
                crypto.seal(key,context(r,0,page.number(),h),page),item.version(),item.arrivals());
        db.update("UPDATE wecom_snapshot_run SET row_count=?,root_digest=? WHERE tenant_id=? AND run_id=?",
                page.number(),h,r.tenant(),id(r));
    }
    public Page load(Run r,int number){
        guard(r,"SEALED","APPLYING");
        var pages=db.query("""
                SELECT i.page_hash,i.key_version,i.ciphertext FROM wecom_snapshot_item i
                JOIN wecom_observation o ON o.tenant_id=i.tenant_id AND o.identity_key=? AND o.external_key=i.external_key
                WHERE i.tenant_id=? AND i.run_id=? AND i.item_no=? AND o.version=i.version AND o.arrivals=i.arrivals
                """,(rs,i)->{
                    var p=crypto.open(rs.getString(2),context(r,0,number,rs.getString(1)),rs.getBytes(3),Page.class);
                    require(hash(p).equals(rs.getString(1)) && p.number()==number,"PAGE_MISMATCH");
                    return p;
                },identity(r.subject()),r.tenant(),id(r),number);
        require(pages.size()==1,"REFRESH_REQUIRED");
        var q=r.subject();
        require(db.queryForList("SELECT 1 FROM wecom_event_inbox WHERE "+STREAM+
                "AND external_key=? AND stream_seq>? LIMIT 1",r.tenant(),identity(q),employee(q),
                hash(List.of(identity(q),pages.getFirst().item().external())),r.h0()).isEmpty(),"REFRESH_REQUIRED");
        if(pages.getFirst().item().removal()!=null)clean(r,r.h0());
        return pages.getFirst();
    }
    public void record(Run r,int number,Proof proof){
        var p=load(r,number);var item=p.item();
        require(hash(r).equals(proof.runDigest()) && hash(p).equals(proof.appliedDigest()) && item.identity(r).equals(proof.identity())
                && item.version()==proof.observationVersion() && proof.revision()==item.version()
                && (item.removal()!=null?"DELETED".equals(proof.result()):Set.of("UPDATED","UNCHANGED").contains(proof.result())),
                "RECEIPT_MISMATCH");
        db.update("UPDATE wecom_snapshot_item SET outcome=?,proof_hash=?,revision=? WHERE tenant_id=? AND run_id=? AND item_no=?",
                proof.result(),hash(proof),proof.revision(),r.tenant(),id(r),number);
        db.update("UPDATE wecom_snapshot_run SET state='APPLYING' WHERE tenant_id=? AND run_id=?",r.tenant(),id(r));
    }
    private static final String TERMINAL="('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT')";
    private static final String STREAM=" tenant_id=? AND identity_key=? AND employee_key=? ";
    private record Event(String id,String externalKey,Gap gap,String state){}
    private List<Event> pending(Run r,Batch b,boolean lock){
        var q=r.subject();
        return db.query("""
                SELECT event_id,external_key,change_type,event_time,stream_seq,payload_digest,key_version,ciphertext,
                scope_key,generation,binding_revision,state,error_code,uncertain FROM wecom_event_inbox WHERE
                """+STREAM+"AND stream_seq<=? AND state NOT IN "+TERMINAL+" ORDER BY stream_seq"+(lock?" FOR UPDATE":""),
                (rs,i)->{
                    var id=rs.getString(1);var digest=rs.getString(6);
                    var content=crypto.open(rs.getString(7),r.tenant()+id+digest,rs.getBytes(8));
                    require(b.scope().equals(rs.getString(9)) && rs.getLong(10)>0 && rs.getLong(10)<=q.generation()
                            && rs.getLong(11)==q.bindingRevision() && q.employeeId().equals(content.employeeId())
                            && q.userid().equals(content.userid()) && ScopeConfig.identifier(content.externalId())
                            && hash(List.of(identity(q),content.externalId())).equals(rs.getString(2))
                            && Set.of("","TEMPORARY","THROTTLED","REFRESH_REQUIRED").contains(Objects.toString(rs.getString(13),"")),
                            "UNRESOLVED");
                    return new Event(id,rs.getString(2),new Gap(content.externalId(),rs.getString(3),rs.getLong(4),
                            rs.getLong(5),digest,rs.getBoolean(14)),rs.getString(12));
                },r.tenant(),identity(q),employee(q),r.h0());
    }
    private void clean(Run r,long limit){
        var q=r.subject();
        require(db.queryForList("""
                SELECT 1 FROM wecom_event_inbox e JOIN wecom_event_conflict c USING(tenant_id,event_id)
                WHERE e.tenant_id=? AND e.identity_key=? AND e.employee_key=? AND e.stream_seq<=? LIMIT 1
                """,r.tenant(),identity(q),employee(q),limit).isEmpty(),"CONFLICT");
    }
    public List<Gap> gaps(Run r){
        var b=guard(r,"FETCHING");var q=r.subject();
        clean(r,r.h0());
        var last=new LinkedHashMap<String,Gap>();
        for(var e:pending(r,b,false)){
            var g=e.gap();
            db.update("INSERT INTO wecom_snapshot_replay VALUES(?,?,?,?,'GAP',NULL,NULL)",
                    r.tenant(),id(r),e.id(),g.sequence());
            if(g.deletion()){
                require(db.queryForList("""
                        SELECT 1 FROM wecom_event_inbox WHERE tenant_id=? AND identity_key=? AND employee_key=?
                        AND external_key=? AND event_id<>? AND (event_time>=? OR stream_seq>?) LIMIT 1
                        """,r.tenant(),identity(q),employee(q),e.externalKey(),e.id(),g.time(),g.sequence()).isEmpty(),
                        "AMBIGUOUS_INTERVAL");
            }
            last.put(e.externalKey(),g);
        }
        return List.copyOf(last.values());
    }
    public Seal seal(Run r,String listDigest){
        require(manifest(r,1).equals(listDigest) && manifest(r,2).equals(listDigest),"LIST_DRIFT");
        var q=r.subject();var stream=lock(q);
        var b=guard(r,"FETCHING");
        require(stream.epoch()==r.epoch(),"LEASE_LOST");
        if(b.count()==0)require(stream.high()==r.h0() && pending(r,b,false).isEmpty(),"ABNORMAL_DROP");
        db.update("""
                INSERT INTO wecom_snapshot_replay(tenant_id,run_id,event_id,stream_seq,kind)
                SELECT tenant_id,?,event_id,stream_seq,'REPLAY' FROM wecom_event_inbox WHERE
                """+STREAM+"AND stream_seq>? AND stream_seq<=?",id(r),r.tenant(),identity(q),employee(q),r.h0(),stream.high());
        db.update("UPDATE wecom_snapshot_run SET state='SEALED',h1=?,list_digest=? WHERE tenant_id=? AND run_id=?",
                stream.high(),listDigest,r.tenant(),id(r));
        return new Seal(b.count(),b.root(),stream.high(),listDigest);
    }
    // The regular dispatcher remains the sole ordered consumer above H0. Never assign a main receipt to these rows.
    public boolean replay(Run r,Seal seal){
        var q=r.subject();var t=r.tenant();
        require(lock(q).epoch()==r.epoch(),"LEASE_LOST");
        var b=guard(r,"SEALED","APPLYING");
        require(b.h1()==seal.h1() && b.count()==seal.count() && b.root().equals(seal.root()),"PAGE_MISMATCH");
        clean(r,b.h1());
        if(!db.queryForList("SELECT 1 FROM wecom_event_inbox WHERE "+STREAM+
                "AND stream_seq>? AND stream_seq<=? AND state<>'APPLIED' LIMIT 1 FOR UPDATE",
                t,identity(q),employee(q),r.h0(),b.h1()).isEmpty())return false;
        require(db.queryForObject("""
                SELECT COUNT(*) FROM wecom_snapshot_item i JOIN wecom_observation o
                ON o.tenant_id=i.tenant_id AND o.identity_key=? AND o.external_key=i.external_key
                WHERE i.tenant_id=? AND i.run_id=? AND i.proof_hash IS NOT NULL AND i.revision=i.version
                AND o.version=i.version AND o.arrivals=i.arrivals
                """,Integer.class,identity(q),t,id(r))==b.count(),"REFRESH_REQUIRED");
        var rows=pending(r,b,true);
        if(rows.stream().anyMatch(e->"PROCESSING".equals(e.state())))return false;
        for(var e:rows){
            require(db.queryForList("""
                    SELECT 1 FROM wecom_refresh_request WHERE tenant_id=? AND event_id=? AND
                    (scope_key<>? OR binding_revision<>? OR generation>?) AND state NOT IN
                    ('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT') FOR UPDATE
                    """,t,e.id(),b.scope(),q.bindingRevision(),q.generation()).isEmpty(),"REVOKED");
            require(db.update("""
                    UPDATE wecom_snapshot_replay a JOIN wecom_snapshot_item i USING(tenant_id,run_id)
                    SET a.kind='COVERED',a.revision=i.revision,a.proof_hash=i.proof_hash
                    WHERE a.tenant_id=? AND a.run_id=? AND a.event_id=? AND a.stream_seq<=? AND a.kind='GAP'
                    AND i.external_key=? AND i.identity_hash=? AND i.proof_hash IS NOT NULL
                    """,t,id(r),e.id(),r.h0(),e.externalKey(),hash(List.of(q.identityScope(),e.gap().external())))==1,"NO_PROOF");
            require(db.update("""
                    UPDATE wecom_event_inbox SET state='RESOLVED_BY_SNAPSHOT',error_code=NULL,finished_at=UTC_TIMESTAMP(6),
                    lease_until=NULL,lease_id=NULL,revision=revision+1 WHERE tenant_id=? AND event_id=? AND stream_seq<=?
                    """,t,e.id(),r.h0())==1,"NO_PROOF");
            db.update("""
                    UPDATE wecom_refresh_request SET state='RESOLVED_BY_SNAPSHOT',lease_id=NULL,lease_until=NULL,error_code=NULL
                    WHERE tenant_id=? AND event_id=? AND scope_key=? AND binding_revision=? AND state NOT IN
                    ('APPLIED','DISMISSED','RESOLVED_BY_SNAPSHOT')
                    """,t,e.id(),b.scope(),q.bindingRevision());
        }
        db.update("""
                UPDATE wecom_snapshot_replay a JOIN wecom_event_inbox e USING(tenant_id,event_id)
                SET a.kind=e.state WHERE a.tenant_id=? AND a.run_id=? AND a.kind IN ('REPLAY','GAP')
                """,t,id(r));
        Long first=db.queryForObject("SELECT MIN(stream_seq) FROM wecom_event_inbox WHERE "+STREAM+"AND state NOT IN "+TERMINAL,
                Long.class,t,identity(q),employee(q));
        db.update("UPDATE wecom_event_stream SET watermark=COALESCE(?,high_seq) WHERE "+STREAM,
                first==null?null:first-1,t,identity(q),employee(q));
        db.update("UPDATE wecom_snapshot_run SET state='REPLAYING' WHERE tenant_id=? AND run_id=?",t,id(r));
        return true;
    }
    public void complete(Run r){
        guard(r,"REPLAYING");
        db.update("UPDATE wecom_snapshot_run SET state='COMPLETE',finished_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND run_id=?",
                r.tenant(),id(r));
    }
}
