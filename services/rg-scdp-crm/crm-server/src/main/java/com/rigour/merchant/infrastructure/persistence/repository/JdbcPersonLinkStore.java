package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.integration.api.v1.model.WecomRead.Employee;
import com.rigour.merchant.api.v1.model.StoreContactModels.Create;
import com.rigour.merchant.application.port.out.PersonLinkStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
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
public class JdbcPersonLinkStore implements PersonLinkStore {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final JdbcTemplate db;
    private final JdbcWecomReadStore read;
    private final JdbcStoreContactStore contacts;
    private final Set<String> flags;
    private final PersonSelectionInbox inbox;
    @Autowired(required=false)
    private com.rigour.shared.cache.QueryCache cache=com.rigour.shared.cache.QueryCache.disabled();
    public JdbcPersonLinkStore(JdbcTemplate db,JdbcWecomReadStore read,JdbcStoreContactStore contacts,
            @Value("${crm.match.person-actions:}") Set<String> flags){
        this.db=db;this.read=read;this.contacts=contacts;this.flags=flags;
        inbox=new PersonSelectionInbox(db);
    }
    private static void require(boolean ok){if(!ok)throw new AuthorizationDeniedException(CONFIRM);}
    private static void check(boolean ok){
        if(!ok)throw new StateConflictException("候选、授权或联系人已变化，请刷新核实");
    }
    private record Shop(String city,long revision,String ownership,long summary){}
    private Shop shop(String tenant,String store){
        var stores=db.query("""
                SELECT CASE WHEN q.province_code IN ('110000','120000','310000','500000') THEN q.province_code
                     ELSE COALESCE(q.city_code,q.county_code) END,m.revision,q.current_ownership_id,q.revision
                FROM crm_store_master m JOIN crm_store_summary q ON q.tenant_id=m.tenant_id AND q.store_id=m.id
                WHERE m.tenant_id=? AND m.id=? AND m.admin_area_code=q.admin_area_code AND m.admin_area_version=q.admin_area_version
                """,(r,n)->new Shop(r.getString(1),r.getLong(2),r.getString(3),r.getLong(4)),tenant,store);
        require(stores.size()==1 && stores.getFirst().city()!=null);
        return stores.getFirst();
    }
    private boolean enabled(String t,Shop shop,String source,String act){
        return flags.contains(t+"/"+shop.city()+"/"+source+"/"+act);
    }
    public String receive(Selection s,String digest){
        var v=s.visit();
        require(enabled(v.tenant(),shop(v.tenant(),v.store()),s.source(),"receive"));
        return inbox.accept(s,digest);
    }
    private record Context(Rights rights,Shop shop,List<StoreScope> restricted){}
    private Context access(Rights a){
        if(!a.readOnly())contacts.access(a.writer(),a.store(),true);
        var grants=new ArrayList<StoreScope>();
        for(var scope:a.scopes()){
            var limited=read.restrict(scope,a.store(),a.mine(),a.readOnly() && "ALL".equals(a.view()));
            require(limited!=null);
            grants.add(limited);
        }
        var current=shop(a.tenant(),a.store());
        if(a.readOnly())return new Context(a,current,grants);
        require(db.queryForList("""
                SELECT o.id FROM crm_store_ownership o JOIN crm_store_summary q
                    ON q.tenant_id=o.tenant_id AND q.store_id=o.store_id AND q.current_ownership_id=o.id
                WHERE o.tenant_id=? AND o.store_id=? AND o.id=? AND o.owner_employee_id=q.owner_employee_id
                AND o.ended_at IS NULL AND o.hold_reason IS NULL AND o.deadline_at>UTC_TIMESTAMP(6)
                AND q.deadline_at>UTC_TIMESTAMP(6) FOR SHARE
                """,a.tenant(),a.store(),current.ownership()).size()==1);
        return new Context(a,current,grants);
    }
    private record Friend(String key,String name,String domain,String scope,String person,String employee,
            long generation,long binding,long added,long observed,long profile,Employee grant,long expires,
            long personRevision,long relationRevision,String status){}
    private record Evidence(Option option,Friend friend,Selection selection){}
    private Evidence evidence(Context context,String identity,UUID selection,boolean replay){
        return evidence(context,identity,selection,replay,null,null);
    }
    private Evidence evidence(Context context,String identity,UUID selection,boolean replay,String originalEmployee,String originalSource){
        var a=context.rights();
        var chosen=selection==null?null:inbox.find(a.tenant(),selection.toString(),replay);
        if(selection!=null && (chosen==null || !chosen.visit().store().equals(a.store()) || !identity.equals(chosen.identity())
                || !inbox.eligible(chosen,a.readOnly() && !a.mine())))return null;
        String employee=chosen==null?(originalEmployee!=null?originalEmployee:a.writer().access().employeeId()):chosen.visit().employee();
        String source=chosen==null?Objects.requireNonNullElse(originalSource,"FRIENDS"):chosen.source();
        if(employee==null || !enabled(a.tenant(),context.shop(),source,"read") || a.mine() && !employee.equals(a.writer().access().employeeId()))return null;
        var rows=db.query("""
                SELECT i.identity_key,i.display_name,i.identity_scope,r.auth_scope,i.contact_id,r.employee_id,
                    f.generation,r.binding_revision,r.added_at,r.observation_version,i.observation_version,e.evidence,h.expires_ms,
                    p.revision,c.revision,c.status_code
                FROM crm_wecom_identity i
                JOIN crm_wecom_relation r ON r.tenant_id=i.tenant_id AND r.identity_id=i.id
                JOIN crm_wecom_fence f ON f.tenant_id=r.tenant_id AND f.scope_key=r.auth_scope
                JOIN crm_wecom_read_head h ON h.tenant_id=f.tenant_id AND h.scope_key=f.scope_key AND h.generation=f.generation
                JOIN crm_wecom_read_employee e ON e.tenant_id=h.tenant_id AND e.scope_key=h.scope_key
                    AND e.employee_id=r.employee_id AND e.binding_revision=r.binding_revision
                LEFT JOIN crm_contact_person p ON p.tenant_id=i.tenant_id AND p.id=i.contact_id
                LEFT JOIN crm_store_contact c ON c.tenant_id=i.tenant_id AND c.contact_id=i.contact_id AND c.store_id=?
                WHERE i.tenant_id=? AND i.id=? AND r.employee_id=? AND r.active=1 AND r.ended_at IS NULL
                    AND i.identity_scope_bytes=CAST(h.identity_scope AS BINARY) AND i.external_userid IS NOT NULL
                    AND f.paused=0 AND h.expires_ms>? FOR SHARE
                """,(r,n)->new Friend(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),
                    r.getLong(7),r.getLong(8),r.getTimestamp(9).getTime(),r.getLong(10),r.getLong(11),
                    JSON.readValue(r.getString(12),Employee.class),r.getLong(13),r.getLong(14),r.getLong(15),r.getString(16)),
                a.store(),a.tenant(),identity,employee,System.currentTimeMillis());
        if(rows.size()!=1)return null;
        var f=rows.getFirst();
        var e=f.grant();
        if(!read.profileEnabled(a.tenant(),f.scope()) || !e.id().equals(employee) || e.binding()!=f.binding()
                || !e.employed() || !e.visible() || e.pendingDelete() || JdbcWecomReadStore.blocked(e,f.key())
                || context.restricted().stream().anyMatch(scope->!JdbcWecomReadStore.managed(scope,e)))return null;
        if(chosen!=null && (!chosen.scope().equals(f.scope()) || !chosen.accountHash().equals(e.accountHash())
                || chosen.generation()!=f.generation() || chosen.binding()!=f.binding() || chosen.added()!=f.added()))return null;
        String version=hash(Arrays.asList(a.tenant(),a.actor(),a.view(),a.writer().access().version(),a.writer().catalog().version(),
                a.store(),context.shop(),identity,f.key(),f.domain(),f.scope(),employee,e.accountHash(),f.generation(),f.binding(),
                f.added(),f.observed(),f.profile(),f.person(),f.personRevision(),f.relationRevision(),f.status(),chosen));
        return new Evidence(new Option(identity,selection,f.name(),source,f.added(),version,f.person()!=null,
                "ACTIVE".equals(f.status())?f.person():null,chosen==null?null:chosen.visit().visit()),f,chosen);
    }
    record ReviewOption(Option option,long expires){}
    ReviewOption review(Rights rights,String identity,UUID selection,boolean replay){
        var e=evidence(access(rights),identity,selection,replay);
        return e==null?null:new ReviewOption(e.option(),e.friend().expires());
    }
    ReviewOption reviewRead(Rights rights,String identity,UUID selection,boolean closed,String employee,String city){
        var context=access(rights);
        require(context.shop().city().equals(city));
        var e=evidence(context,identity,selection,closed,employee,null);
        return e==null?null:new ReviewOption(e.option(),e.friend().expires());
    }
    Check correction(Rights rights,String identity,String employee,String source,long added,String digest){
        var context=access(rights);
        require(enabled(rights.tenant(),context.shop(),source,"read"));
        var current=evidence(context,identity,null,true,employee,source);
        require(current!=null);
        var f=current.friend();
        require(f.added()==added);
        if(rights.scopes().stream().anyMatch(s->"crm:match:correct".equals(s.access().action())))
            require(enabled(rights.tenant(),context.shop(),source,"confirm"));
        return new Check(rights.tenant(),f.scope(),f.domain(),f.generation(),employee,f.grant().accountHash(),
                f.binding(),digest,UUID.randomUUID(),Math.min(f.expires(),System.currentTimeMillis()+20000));
    }
    private boolean routed(Rights a,String identity,Friend f){
        if(CorrectionGuard.blocked(db,a.tenant(),identity,a.store(),f.person(),f.added()))return true;
        if(a.scopes().stream().anyMatch(s->"crm:match:case-decide".equals(s.access().action())))return false;
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_match_case WHERE tenant_id=? AND store_id=? AND identity_id=?
                    AND from_ms=? AND (candidate_id<=>?) AND state IN ('OPEN','HELD','OPERATIONS','EXCLUDED','REPLACED'))
                """,Boolean.class,a.tenant(),a.store(),identity,f.added(),f.person());
    }
    private record Key(String identity,String selection){}
    public Options options(Rights a,String source,String cursor,String identity){
        var context=access(a);
        boolean visits="VISITS".equals(source);
        long until=System.currentTimeMillis()+25000;
        var items=new ArrayList<Option>();
        String after=cursor;
        String next=null;
        // Only return a cursor drawn from the caller's visible page.
        scan: while(true){
            var keys=visits?db.query("""
                    SELECT identity_id,selection_id FROM crm_match_selection_inbox WHERE tenant_id=? AND store_id=?
                    AND state='PENDING' AND selection_id<? AND (?=0 OR employee_id=?)
                    AND ((?=1 AND source_type='FRIENDS') OR (?=1 AND source_type='SCANS'))
                    ORDER BY selection_id DESC LIMIT 32
                    """,(r,i)->new Key(r.getString(1),r.getString(2)),a.tenant(),a.store(),Objects.toString(after,"z"),
                    a.mine(),a.writer().access().employeeId(),enabled(a.tenant(),context.shop(),"FRIENDS","read"),
                    enabled(a.tenant(),context.shop(),"SCANS","read")):
                    db.query("""
                    SELECT DISTINCT identity_id FROM crm_wecom_relation WHERE tenant_id=? AND employee_id=? AND active=1
                    AND identity_id<? AND (? IS NULL OR identity_id=?) AND ?=1 ORDER BY identity_id DESC LIMIT 32
                    """,(r,i)->new Key(r.getString(1),null),a.tenant(),a.writer().access().employeeId(),
                    Objects.toString(after,Long.toString(Long.MAX_VALUE)),identity,identity,enabled(a.tenant(),context.shop(),"FRIENDS","read"));
            for(var k:keys){
                check(until>System.currentTimeMillis());
                after=visits?k.selection():k.identity();
                var result=evidence(context,k.identity(),visits?UUID.fromString(k.selection()):null,false);
                if(result==null || routed(a,k.identity(),result.friend()))continue;
                if(items.size()==20){
                    next=visits?items.getLast().selection().toString():items.getLast().identity();
                    break scan;
                }
                items.add(result.option());
                until=Math.min(until,result.friend().expires());
            }
            if(keys.size()<32)break;
        }
        long now=System.currentTimeMillis();
        check(until>now);
        return new Options(items,next,now,until);
    }
    private record Proof(Evidence evidence,String digest,String previous){}
    private Proof resolve(Rights a,Command c){
        require(!a.readOnly());
        String digest=hash(List.of(a.tenant(),a.actor(),c));
        var prior=db.queryForList("""
                SELECT command_hash,contact_id FROM crm_match_person_decision WHERE tenant_id=? AND request_id=?
                """,a.tenant(),c.requestId());
        String previous=null;
        if(!prior.isEmpty()){
            check(digest.equals(prior.getFirst().get("command_hash")));
            previous=prior.getFirst().get("contact_id").toString();
        }
        var context=access(a);
        var evidence=evidence(context,c.identity(),c.selection(),previous!=null);
        check(evidence!=null);
        require(enabled(a.tenant(),context.shop(),evidence.option().source(),"confirm"));
        if(previous==null)check(!routed(a,c.identity(),evidence.friend()) && evidence.option().version().equals(c.version()));
        else check(previous.equals(evidence.friend().person()) && "ACTIVE".equals(evidence.friend().status()));
        return new Proof(evidence,digest,previous);
    }
    public Check prepare(Rights a,Command c){
        var proof=resolve(a,c);
        var f=proof.evidence().friend();
        return new Check(a.tenant(),f.scope(),f.domain(),f.generation(),f.employee(),f.grant().accountHash(),
                f.binding(),proof.digest(),UUID.randomUUID(),System.currentTimeMillis()+20000);
    }
    private void lock(String sql,String tenant,String key){
        check(db.queryForList(sql,tenant,key).size()==1);
    }
    public Confirmed confirm(Rights a,Command c,Check live,long until){
        var t=a.tenant();
        check(until>System.currentTimeMillis() && until<=live.deadline() && t.equals(live.tenant()));
        // Fence before identity, then person and one target store. No network calls in this transaction.
        lock("SELECT generation FROM crm_wecom_fence WHERE tenant_id=? AND scope_key=? AND paused=0 FOR SHARE",t,live.scope());
        if(c.selection()!=null)lock("SELECT revision FROM crm_match_selection_head WHERE tenant_id=? AND selection_id=? AND blocked=0 FOR UPDATE",
                t,c.selection().toString());
        CorrectionGuard.checkFree(db,t,c.identity());
        var ids=db.queryForList("SELECT contact_id FROM crm_wecom_identity WHERE tenant_id=? AND id=? FOR UPDATE",String.class,t,c.identity());
        check(ids.size()==1);
        String person=ids.getFirst();
        if(person==null)person=c.contactId();
        if(person!=null)CorrectionGuard.requireAvailable(db,t,person);
        if(person!=null)lock("SELECT revision FROM crm_contact_person WHERE tenant_id=? AND id=? FOR UPDATE",t,person);
        lock("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? AND record_status='ACTIVE' AND business_status<>'CLOSED' FOR UPDATE",t,a.store());
        var proof=resolve(a,c);
        var evidence=proof.evidence();
        var f=evidence.friend();
        check(live.command().equals(proof.digest()) && live.generation()==f.generation() && live.binding()==f.binding()
                && live.employee().equals(f.employee()) && live.scope().equals(f.scope()) && live.identityScope().equals(f.domain())
                && live.accountHash().equals(f.grant().accountHash()) && until>System.currentTimeMillis());
        if(person!=null)check(db.queryForList("""
                    SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND contact_id=? AND identity_scope_bytes=CAST(? AS BINARY)
                    AND id<>? FOR SHARE
                    """,t,person,f.domain(),c.identity()).isEmpty());
        if(proof.previous()!=null)return new Confirmed(proof.previous(),"CONFIRMED");
        var now=Instant.now();
        String request=UUID.nameUUIDFromBytes(("person-link:"+proof.digest()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        if(person==null){
            check(c.name()!=null && !c.name().isBlank());
            person=contacts.create(a.writer(),a.store(),new Create(request,c.name().strip(),c.role().strip(),false,null,null),now).id();
        }else if(f.person()==null){
            check(db.queryForList("""
                    SELECT p.id FROM crm_contact_person p JOIN crm_store_contact c ON c.tenant_id=p.tenant_id AND c.contact_id=p.id
                    WHERE p.tenant_id=? AND p.id=? AND c.store_id=? AND p.revision=? AND c.revision=? AND c.status_code='ACTIVE'
                    FOR UPDATE
                    """,t,person,a.store(),c.personRevision(),c.relationRevision()).size()==1);
        }else{
            check(c.contactId()==null);
            contacts.linkWecom(a.writer(),a.store(),person,c.role().strip(),c.reason(),request,now);
        }
        if(f.person()==null)check(db.update("UPDATE crm_wecom_identity SET contact_id=? WHERE tenant_id=? AND id=? AND contact_id IS NULL",
                person,t,c.identity())==1);
        var history=db.queryForList("""
                SELECT contact_id FROM crm_match_identity_history WHERE tenant_id=? AND current_identity=? FOR UPDATE
                """,String.class,t,c.identity());
        if(history.isEmpty())db.update("""
                INSERT INTO crm_match_identity_history(tenant_id,id,identity_id,identity_scope,identity_key,contact_id,started_at)
                VALUES(?,UUID(),?,CAST(? AS BINARY),?,?,?)
                """,t,c.identity(),f.domain(),f.key(),person,Timestamp.from(now));
        else check(history.getFirst().equals(person));
        contacts.openAssignment(t,person,a.store(),now);
        var selection=evidence.selection();
        if(selection!=null)check(db.update("""
                UPDATE crm_match_selection_inbox SET state='CONFIRMED'
                WHERE tenant_id=? AND selection_id=? AND revision=? AND state='PENDING'
                """,t,selection.id().toString(),selection.revision())==1);
        db.update("""
                INSERT INTO crm_match_person_decision(tenant_id,request_id,actor_id,command_hash,version_hash,identity_id,contact_id,
                    store_id,selection_id,selection_revision,scope_key,generation,employee_id,binding_revision,added_at,reason,confirmed_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,t,c.requestId(),a.actor(),proof.digest(),c.version(),c.identity(),person,a.store(),
                Objects.toString(c.selection(),null),selection==null?null:selection.revision(),f.scope(),f.generation(),
                f.employee(),f.binding(),new Timestamp(f.added()),c.reason().strip(),Timestamp.from(now));
        cache.changed(t);
        check(until>System.currentTimeMillis() && f.expires()>System.currentTimeMillis());
        return new Confirmed(person,"CONFIRMED");
    }
}
