package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import static com.rigour.merchant.infrastructure.persistence.repository.CorrectionGuard.*;
import static com.rigour.merchant.infrastructure.persistence.repository.CorrectionReader.*;
import com.rigour.merchant.api.v1.model.PersonLink.Check;
import com.rigour.merchant.api.v1.model.StoreMatch;
import com.rigour.merchant.application.port.out.CorrectionStore;
import com.rigour.merchant.application.port.out.PersonLinkStore.*;
import com.rigour.shared.cache.QueryCache;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcCorrectionStore implements CorrectionStore {
    private final JdbcTemplate db;
    private final CorrectionReader reader;
    private final JdbcStoreContactStore contacts;
    private final ObjectMapper json=new ObjectMapper();
    @Autowired(required=false) private QueryCache cache=QueryCache.disabled();
    public JdbcCorrectionStore(JdbcTemplate db,JdbcPersonLinkStore people,JdbcStoreContactStore contacts,
            @Value("${crm.match.correction-actions:}") Set<String> flags){
        this.db=db;this.contacts=contacts;this.reader=new CorrectionReader(db,people,flags);
    }
    public boolean fromCase(String tenant,String decision){
        // S4-3 used a deterministic person decision key. Reconstruct it from local references only.
        return db.query("""
                SELECT h.actor_id,h.request_id,h.case_id FROM crm_match_person_decision p
                JOIN crm_match_case c ON c.tenant_id=p.tenant_id AND c.store_id=p.store_id AND c.identity_id=p.identity_id
                JOIN crm_match_case_decision h ON h.tenant_id=c.tenant_id AND h.case_id=c.id AND h.actor_id=p.actor_id
                WHERE p.tenant_id=? AND p.request_id=? AND h.action_code='CONFIRM'
                """,(rs,n)->hash(List.of("case",tenant,rs.getString(1),rs.getString(2),UUID.fromString(rs.getString(3)))),
                tenant,decision).contains(decision);
    }
    public List<Subject> list(Rights a){
        return reader.find(a,null,"preview").stream().map(Current::subject).toList();
    }
    public Preview preview(Rights a,Change c){
        var origin=reader.one(a,c.decision(),"preview");
        check(origin.subject().version().equals(c.version()));
        Plan p;
        try{p=reader.plan(a,c,"preview");}
        catch(com.rigour.shared.context.AuthorizationDeniedException restricted){
            // The authorized source is sufficient to queue review, never to disclose an attempted target.
            db.update("""
                    INSERT INTO crm_match_correction_referral(tenant_id,decision_id,revision_hash,submitted_by,submitted_at,kind)
                    VALUES(?,?,?,?,UTC_TIMESTAMP(6),?) ON DUPLICATE KEY UPDATE revision_hash=revision_hash
                    """,a.tenant(),c.decision(),hash(Arrays.asList(c.decision(),origin.subject().latest(),c.kind())),
                    a.actor(),c.kind().name());
            return new Preview(null,0,c.version(),c.fromMs(),c.untilMs(),0,0,0,false,null,true,null);
        }
        boolean conflict=p.current().subject().successor();
        var key=conflict?null:UUID.randomUUID();
        long expiry=System.currentTimeMillis()+300000;
        if(!conflict)db.update("""
                INSERT INTO crm_match_correction_preview(tenant_id,token_hash,actor_id,plan_hash,expires_at) VALUES(?,?,?,?,?)
                """,a.tenant(),hash(key),a.actor(),p.digest(),new Timestamp(expiry));
        String label=switch(c.kind()){
            case TIME -> null;
            case PERSON -> ReviewCaseReader.mask(db.queryForObject(
                    "SELECT name FROM crm_contact_person WHERE tenant_id=? AND id=?",String.class,a.tenant(),p.person()));
            default -> db.queryForObject("SELECT name FROM crm_store_master WHERE tenant_id=? AND id=?",
                    String.class,a.tenant(),p.target());
        };
        return new Preview(key,expiry,c.version(),c.fromMs(),c.untilMs(),c.kind()==Kind.TIME?1:2,0,0,conflict,p.digest(),false,label);
    }
    private static String body(Rights a,Commit c){return hash(List.of(a.tenant(),a.actor(),c));}
    public Result replay(Rights a,Commit cmd){
        var rows=db.queryForList("""
                SELECT id,actor_id,request_hash,revision,old_store,new_store FROM crm_match_correction
                WHERE tenant_id=? AND request_id=? FOR SHARE
                """,a.tenant(),cmd.change().requestId().toString());
        if(rows.isEmpty())return null;
        var saved=rows.getFirst();
        check(a.actor().equals(saved.get("actor_id")) && body(a,cmd).equals(saved.get("request_hash")));
        var root=original(a,cmd.change().decision());
        for(String k:List.of("old_store","new_store"))
            reader.access(a,root.root(),saved.get(k).toString(),root.city(),"write");
        return new Result(UUID.fromString(saved.get("id").toString()),((Number)saved.get("revision")).longValue(),"PENDING");
    }
    private Current original(Rights a,String decision){
        var stores=db.queryForList("""
                SELECT current_store FROM crm_match_correction WHERE tenant_id=? AND decision_id=? ORDER BY revision DESC LIMIT 1
                """,String.class,a.tenant(),decision);
        return reader.one(stores.isEmpty()?a:ReviewCaseReader.at(a,stores.getFirst()),decision,"write");
    }
    private void token(Rights a,Commit cmd,Plan p,boolean consume){
        check(!p.current().subject().successor());
        String where=" WHERE tenant_id=? AND token_hash=? AND actor_id=? AND plan_hash=? AND consumed_at IS NULL AND expires_at>UTC_TIMESTAMP(6)";
        Object[] args={a.tenant(),hash(cmd.token()),a.actor(),p.digest()};
        if(consume)check(db.update("UPDATE crm_match_correction_preview SET consumed_at=UTC_TIMESTAMP(6)"+where,args)==1);
        else check(db.queryForList("SELECT token_hash FROM crm_match_correction_preview"+where,args).size()==1);
    }
    public Check prepare(Rights a,Commit cmd){
        var p=reader.plan(a,cmd.change(),"write");
        token(a,cmd,p,false);
        var q=p.current().proof();
        return new Check(q.tenant(),q.scope(),q.identityScope(),q.generation(),q.employee(),q.accountHash(),q.binding(),
                hash(List.of(body(a,cmd),p.digest())),q.nonce(),p.expiry());
    }
    private void lockRow(String sql,String tenant,String id){
        check(db.queryForList(sql,tenant,id).size()==1);
    }
    private long acquire(String t,Plan p){
        var r=p.current().root();
        var keys=new TreeSet<>(List.of(stream(r.identity()),hash(List.of("DOMAIN",r.domain(),r.key())),
                hash(List.of("PERSON",r.person())),hash(List.of("PERSON",p.person()))));
        long next=0;
        for(var k:keys){
            long version=lock(db,t,k);
            if(k.equals(stream(r.identity())))next=version+1;
        }
        lockRow("SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND id=? FOR UPDATE",t,r.identity());
        for(var person:new TreeSet<>(List.of(r.person(),p.person())))
            lockRow("SELECT id FROM crm_contact_person WHERE tenant_id=? AND id=? FOR UPDATE",t,person);
        for(var store:new TreeSet<>(List.of(r.store(),p.target())))
            lockRow("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",t,store);
        db.queryForList("""
                SELECT id FROM crm_match_assignment WHERE tenant_id=? AND contact_id IN (?,?) AND store_id IN (?,?)
                ORDER BY contact_id,store_id,started_at,id FOR UPDATE
                """,t,r.person(),p.person(),r.store(),p.target());
        return next;
    }
    private void apply(Rights a,Plan p,Change c,UUID id){
        var r=p.current().root();
        String t=a.tenant();
        Instant now=Instant.now();
        var at=Timestamp.from(now);
        // Closed periods are ledger overlays. They must never replace today's contact.
        if(p.until()!=Long.MAX_VALUE)return;
        if(c.kind()==Kind.PERSON){
            check(db.update("""
                    UPDATE crm_match_identity_history SET ended_at=? WHERE tenant_id=? AND current_identity=? AND contact_id=?
                    """,at,t,r.identity(),r.person())==1);
            check(db.update("UPDATE crm_wecom_identity SET contact_id=? WHERE tenant_id=? AND id=? AND contact_id=?",
                    p.person(),t,r.identity(),r.person())==1);
            db.update("""
                    INSERT INTO crm_match_identity_history(tenant_id,id,identity_id,identity_scope,identity_key,contact_id,started_at)
                    VALUES(?,UUID(),?,CAST(? AS BINARY),?,?,?)
                    """,t,r.identity(),r.domain(),r.key(),p.person(),at);
            contacts.openAssignment(t,p.person(),r.store(),now);
        }else if(!p.target().equals(r.store())){
            String role=db.queryForObject("""
                    SELECT role_name FROM crm_store_contact WHERE tenant_id=? AND store_id=? AND contact_id=? AND status_code='ACTIVE'
                    """,String.class,t,r.store(),r.person());
            check(db.update("""
                    UPDATE crm_store_contact SET status_code='LEFT',revision=revision+1,updated_by=?,updated_at=?
                    WHERE tenant_id=? AND store_id=? AND contact_id=? AND status_code='ACTIVE' AND is_primary=0
                    """,a.actor(),at,t,r.store(),r.person())==1);
            check(db.update("UPDATE crm_match_assignment SET ended_at=? WHERE tenant_id=? AND contact_id=? AND current_store=?",
                    at,t,r.person(),r.store())==1);
            int restored=db.update("""
                    UPDATE crm_store_contact SET status_code='ACTIVE',revision=revision+1,updated_by=?,updated_at=?
                    WHERE tenant_id=? AND store_id=? AND contact_id=? AND status_code='LEFT'
                    """,a.actor(),at,t,p.target(),p.person());
            if(restored==0)contacts.linkWecom(a.writer(),p.target(),p.person(),role,c.reason(),id.toString(),now);
            contacts.openAssignment(t,p.person(),p.target(),now);
        }
    }
    public Result commit(Rights a,Commit cmd,Live live){
        String t=a.tenant();
        var c=cmd.change();
        var prior=replay(a,cmd);
        if(prior!=null)return prior;
        // Serialize this stream before reading relations with shared locks.
        var identity=db.queryForList("SELECT identity_id FROM crm_match_person_decision WHERE tenant_id=? AND request_id=?",
                String.class,t,c.decision());
        visible(identity.size()==1);
        CorrectionGuard.checkFree(db,t,identity.getFirst());
        var before=reader.plan(a,c,"write");
        long revision=acquire(t,before);
        var p=reader.plan(a,c,"write");
        var proof=p.current().proof();var q=live.check();
        check(before.digest().equals(p.digest()) && live.until()<=q.deadline() && live.until()>System.currentTimeMillis()
                && q.command().equals(hash(List.of(body(a,cmd),p.digest()))) && q.tenant().equals(t)
                && q.employee().equals(proof.employee()) && q.binding()==proof.binding() && q.scope().equals(proof.scope())
                && q.identityScope().equals(proof.identityScope()) && q.generation()==proof.generation()
                && q.accountHash().equals(proof.accountHash()));
        token(a,cmd,p,true);
        var r=p.current().root();
        UUID id=UUID.randomUUID();
        var last=p.current().last();
        String stream=stream(r.identity());
        for(String k:new TreeSet<>(List.of(stream,hash(List.of("DOMAIN",r.domain(),r.key())),
                hash(List.of("PERSON",r.person())),hash(List.of("PERSON",p.person())))))
            check(db.update("""
                    UPDATE crm_match_correction_guard SET pending_id=?,revision=revision+1
                    WHERE tenant_id=? AND object_key=? AND pending_id IS NULL
                    """,id.toString(),t,k)==1);
        apply(a,p,c,id);
        boolean current=p.until()==Long.MAX_VALUE;
        long effective=!current?r.started():c.reverse()==null?c.fromMs():last.previous();
        var after=reader.graph(t,r,r.store(),p.target(),r.person(),p.person());
        db.update("""
                INSERT INTO crm_match_correction(tenant_id,id,stream_key,request_id,actor_id,request_hash,decision_id,previous_id,
                    direction,kind,source_code,identity_id,old_store,new_store,current_store,current_person,effective_ms,previous_ms,
                    old_person,new_person,from_ms,until_ms,reason,revision,plan_hash,after_hash,snapshot_hash,state,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',UTC_TIMESTAMP(6))
                """,t,id.toString(),stream,c.requestId().toString(),a.actor(),body(a,cmd),c.decision(),last==null?null:last.id().toString(),
                c.reverse()==null?"FORWARD":"REVERSE",c.kind().name(),r.source(),r.identity(),r.store(),p.target(),
                current?p.target():r.store(),current?p.person():r.person(),effective,r.started(),r.person(),p.person(),c.fromMs(),p.until(),
                c.reason().strip(),revision,p.digest(),after,p.snapshot());
        db.update("""
                UPDATE crm_match_correction_referral SET resolved_by=? WHERE tenant_id=? AND decision_id=? AND resolved_by IS NULL
                """,id.toString(),t,c.decision());
        invalidate(t,id,p,c);
        for(String target:List.of("CRM","SALES")){
            var effect=new Effect(t,stream,id,revision,target,r.source(),r.store(),p.target(),r.person(),p.person(),
                    c.fromMs(),p.until(),p.snapshot(),0,0,0);
            var bytes=json.writeValueAsBytes(effect);
            db.update("""
                    INSERT INTO crm_match_effect_outbox(tenant_id,correction_id,target,revision,from_ms,until_ms,payload,digest,state,next_at)
                    VALUES(?,?,?,?,?,?,?,?,'PENDING',UTC_TIMESTAMP(6))
                    """,t,id.toString(),target,revision,c.fromMs(),p.until(),bytes,StoreMatch.digest(bytes));
        }
        cache.changed(t);
        check(Math.min(live.until(),p.expiry())>System.currentTimeMillis());
        return new Result(id,revision,"PENDING");
    }
    private void invalidate(String t,UUID id,Plan p,Change c){
        var r=p.current().root();
        if(p.until()!=Long.MAX_VALUE || c.kind()==Kind.TIME){
            db.update("UPDATE crm_match_case SET revision=revision+1 WHERE tenant_id=? AND identity_id=? AND store_id=? AND from_ms=?",
                    t,r.identity(),r.store(),r.added());
            return;
        }
        db.update("""
                UPDATE crm_match_case SET revision=revision+1,
                    state=IF(state IN ('OPEN','HELD','OPERATIONS','CONFIRMED'),'REPLACED',state)
                WHERE tenant_id=? AND identity_id=? AND store_id IN (?,?) AND from_ms=?
                """,t,r.identity(),r.store(),p.target(),r.added());
        db.update("""
                UPDATE crm_match_correction_exclusion SET released_by=? WHERE tenant_id=? AND identity_id=? AND store_id=?
                    AND contact_id=? AND added_ms=? AND released_by IS NULL
                """,id.toString(),t,r.identity(),p.target(),p.person(),r.added());
        db.update("""
                INSERT INTO crm_match_correction_exclusion(tenant_id,correction_id,identity_id,store_id,contact_id,added_ms)
                VALUES(?,?,?,?,?,?)
                """,t,id.toString(),r.identity(),r.store(),r.person(),r.added());
        db.update("""
                UPDATE crm_match_case_negative SET released_at=UTC_TIMESTAMP(6),release_reason='CORRECTION'
                WHERE tenant_id=? AND identity_domain=CAST(? AS BINARY) AND identity_key=? AND store_id=?
                    AND candidate_id=? AND from_ms=? AND until_ms=? AND released_at IS NULL
                """,t,r.domain(),r.key(),p.target(),p.person(),r.added(),Long.MAX_VALUE);
    }
    public Result retry(Rights a,Replay cmd){
        var current=reader.one(a,cmd.decision(),"replay");
        var h=current.last();
        check(h!=null && h.id().equals(cmd.correction()) && h.version()==cmd.version() && "DEAD".equals(h.state()));
        String t=a.tenant(),id=h.id().toString();
        check(db.update("""
                UPDATE crm_match_correction SET state='PENDING',version=version+1
                WHERE tenant_id=? AND id=? AND version=? AND state='DEAD'
                """,t,id,h.version())==1);
        check(db.update("""
                UPDATE crm_match_effect_outbox SET state='PENDING',attempts=0,next_at=UTC_TIMESTAMP(6),lease_id=NULL
                WHERE tenant_id=? AND correction_id=? AND state='DEAD'
                """,t,id)>0);
        db.update("INSERT INTO crm_match_effect_replay VALUES(?,?,?,?,?,UTC_TIMESTAMP(6))",t,id,h.version(),a.actor(),cmd.reason().strip());
        return new Result(h.id(),h.revision(),"PENDING");
    }
}
