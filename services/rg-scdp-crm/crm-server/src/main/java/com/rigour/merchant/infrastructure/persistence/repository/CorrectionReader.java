package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import static com.rigour.merchant.infrastructure.persistence.repository.CorrectionGuard.*;
import com.rigour.merchant.api.v1.model.PersonLink.Check;
import com.rigour.merchant.application.port.out.PersonLinkStore.Rights;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Resolves only decisions whose current relation and original WeCom authority are both visible. */
final class CorrectionReader {
    final JdbcTemplate db;
    final JdbcPersonLinkStore people;
    final Set<String> flags;
    CorrectionReader(JdbcTemplate db,JdbcPersonLinkStore people,Set<String> flags){
        this.db=db;this.people=people;this.flags=flags;
    }
    static void visible(boolean ok){if(!ok)throw new AuthorizationDeniedException(PREVIEW);}
    record Root(String id,String identity,String source,String employee,long added,String store,String person,
                long started,String domain,String key,String label,long stamp,String scope,long generation,long binding){}
    record Last(UUID id,String state,long version,long revision,String oldStore,String oldPerson,String newStore,String newPerson,
                long previous,Kind kind,long from,long until,String direction,String after){}
    record Current(Root root,Last last,Subject subject,Check proof,String city){}
    record Plan(Current current,String target,String person,long until,String digest,String snapshot,long expiry){}
    private static final String QUERY="""
            SELECT d.request_id,d.identity_id,d.employee_id,d.added_at,d.scope_key,d.generation,d.binding_revision,
                COALESCE(b.source_type,'FRIENDS') src,COALESCE(h.current_store,d.store_id) shop,
                COALESCE(h.current_person,d.contact_id) person,h.effective_ms,d.confirmed_at,
                i.identity_scope,i.identity_key,i.display_name,h.id hid,h.state,h.version,h.revision,h.old_store,h.old_person,
                h.new_store,h.new_person,h.previous_ms,h.kind,h.from_ms,h.until_ms,h.direction,h.after_hash
            FROM crm_match_person_decision d
            JOIN crm_wecom_identity i ON i.tenant_id=d.tenant_id AND i.id=d.identity_id
            LEFT JOIN crm_match_selection_inbox b ON b.tenant_id=d.tenant_id AND b.selection_id=d.selection_id AND b.revision=d.selection_revision
            LEFT JOIN crm_match_correction h ON h.tenant_id=d.tenant_id AND h.decision_id=d.request_id AND h.revision=(
                SELECT MAX(x.revision) FROM crm_match_correction x WHERE x.tenant_id=d.tenant_id AND x.decision_id=d.request_id)
            WHERE d.tenant_id=? AND COALESCE(h.current_store,d.store_id)=?
            """;
    private String city(String t,String store){
        var cities=db.queryForList("""
                SELECT CASE WHEN q.province_code IN ('110000','120000','310000','500000') THEN q.province_code
                    ELSE COALESCE(q.city_code,q.county_code) END FROM crm_store_summary q JOIN crm_store_master m
                    ON m.id=q.store_id AND m.tenant_id=q.tenant_id WHERE q.tenant_id=? AND q.store_id=?
                    AND m.record_status='ACTIVE' AND m.business_status<>'CLOSED' FOR SHARE
                """,String.class,t,store);
        visible(cities.size()==1 && cities.getFirst()!=null);
        return cities.getFirst();
    }
    Check access(Rights a,Root r,String store,String city,String action){
        var targetCity=city(a.tenant(),store);
        var prefix=a.tenant()+"/"+targetCity+"/"+r.source()+"/";
        String employee=a.writer().access().employeeId();
        visible(flags.contains(prefix+action) && (city.equals(targetCity) ||
                flags.contains(prefix+"operator/"+employee) &&
                flags.contains(a.tenant()+"/"+city+"/"+r.source()+"/operator/"+employee)));
        var proof=people.correction(ReviewCaseReader.at(a,store),r.identity(),r.employee(),r.source(),r.added(),"");
        visible(r.scope().equals(proof.scope()) && r.generation()==proof.generation() && r.binding()==proof.binding()
                && r.domain().equals(proof.identityScope()));
        return proof;
    }
    // Stable revisions, not lease renewal times, determine whether an inverse is still safe.
    String graph(String t,Root r,String one,String two,String first,String second){
        var identities=db.queryForList("""
                SELECT id,contact_id,identity_scope,identity_key FROM crm_wecom_identity WHERE tenant_id=?
                    AND (id=? OR contact_id IN (?,?)) ORDER BY id FOR SHARE
                """,t,r.identity(),first,second);
        var relations=db.queryForList("""
                SELECT c.contact_id,c.store_id,c.revision,c.status_code,p.revision person_revision,
                    a.id segment FROM crm_store_contact c JOIN crm_contact_person p ON p.tenant_id=c.tenant_id AND p.id=c.contact_id
                LEFT JOIN crm_match_assignment a ON a.tenant_id=c.tenant_id AND a.contact_id=c.contact_id AND a.current_store=c.store_id
                WHERE c.tenant_id=? AND c.contact_id IN (?,?) ORDER BY c.contact_id,c.store_id FOR SHARE
                """,t,first,second);
        var decisions=db.queryForList("""
                SELECT request_id,version_hash FROM crm_match_person_decision WHERE tenant_id=? AND identity_id=?
                ORDER BY request_id FOR SHARE
                """,t,r.identity());
        var stores=db.queryForList("""
                SELECT store_id,current_ownership_id,revision FROM crm_store_summary
                WHERE tenant_id=? AND store_id IN (?,?) ORDER BY store_id FOR SHARE
                """,t,one,two);
        return hash(List.of(identities,relations,decisions,stores));
    }
    private Current resolve(Rights a,Root r,Last last,String action){
        String t=a.tenant(),city=city(t,r.store());
        var proof=access(a,r,r.store(),city,action);
        if(last!=null)for(String st:List.of(last.oldStore(),last.newStore()))if(!r.store().equals(st))access(a,r,st,city,action);
        String graph=last==null?graph(t,r,r.store(),r.store(),r.person(),r.person()):
                graph(t,r,last.oldStore(),last.newStore(),last.oldPerson(),last.newPerson());
        var guard=db.queryForList("SELECT revision,pending_id FROM crm_match_correction_guard WHERE tenant_id=? AND object_key=?",
                t,stream(r.identity()));
        long streamVersion=guard.isEmpty()?0:((Number)guard.getFirst().get("revision")).longValue();
        boolean successor=last!=null && (!last.after().equals(graph) || last.revision()!=streamVersion);
        if(!guard.isEmpty() && guard.getFirst().get("pending_id")!=null &&
                (last==null || !last.id().toString().equals(guard.getFirst().get("pending_id"))))successor=true;
        var active=db.queryForList("""
                SELECT i.id FROM crm_wecom_identity i JOIN crm_store_contact c ON c.tenant_id=i.tenant_id AND c.contact_id=i.contact_id
                JOIN crm_match_assignment a ON a.tenant_id=c.tenant_id AND a.contact_id=c.contact_id AND a.current_store=c.store_id
                WHERE i.tenant_id=? AND i.id=? AND i.contact_id=? AND c.store_id=? AND c.status_code='ACTIVE' FOR SHARE
                """,t,r.identity(),r.person(),r.store());
        if(active.size()!=1 || db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_match_person_decision d JOIN crm_match_person_decision newer
                  ON newer.tenant_id=d.tenant_id AND newer.identity_id=d.identity_id AND newer.store_id=d.store_id
                    AND newer.confirmed_at>d.confirmed_at WHERE d.tenant_id=? AND d.request_id=?)
                """,Boolean.class,t,r.id()))successor=true;
        var version=hash(Arrays.asList(t,a.actor(),a.writer().access().version(),a.writer().catalog().version(),r,graph,last,streamVersion,
                proof.scope(),proof.binding(),proof.accountHash(),proof.generation()));
        var item=new Subject(r.id(),r.store(),r.person(),ReviewCaseReader.mask(r.label()),r.started(),version,
                last==null?null:last.id(),last==null?"CONFIRMED":last.state(),last==null?0:last.version(),successor,
                !successor && last!=null && "CLOSED".equals(last.state()) && "FORWARD".equals(last.direction()),
                last==null?null:last.kind(),last==null?null:last.from(),last==null || last.until()==Long.MAX_VALUE?null:last.until(),
                db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM crm_match_correction_referral
                        WHERE tenant_id=? AND decision_id=? AND resolved_by IS NULL)
                        """,Boolean.class,t,r.id()));
        return new Current(r,last,item,proof,city);
    }
    List<Current> find(Rights a,String decision,String action){
        var result=new ArrayList<Current>();
        var args=new ArrayList<Object>(List.of(a.tenant(),a.store()));
        if(decision!=null)args.add(decision);
        var sql=QUERY+(decision==null?"":" AND d.request_id=?")+" ORDER BY d.confirmed_at DESC,d.request_id";
        var rows=db.query(sql,(rs,n)->{
            long at=rs.getTimestamp("confirmed_at").getTime();
            var r=new Root(rs.getString("request_id"),rs.getString("identity_id"),rs.getString("src"),rs.getString("employee_id"),
                    rs.getTimestamp("added_at").getTime(),rs.getString("shop"),rs.getString("person"),
                    rs.getObject("effective_ms")==null?at:rs.getLong("effective_ms"),rs.getString("identity_scope"),
                    rs.getString("identity_key"),rs.getString("display_name"),at,rs.getString("scope_key"),rs.getLong("generation"),rs.getLong("binding_revision"));
            Last h=rs.getString("hid")==null?null:new Last(UUID.fromString(rs.getString("hid")),rs.getString("state"),
                    rs.getLong("version"),rs.getLong("revision"),rs.getString("old_store"),rs.getString("old_person"),
                    rs.getString("new_store"),rs.getString("new_person"),rs.getLong("previous_ms"),Kind.valueOf(rs.getString("kind")),
                    rs.getLong("from_ms"),rs.getLong("until_ms"),rs.getString("direction"),rs.getString("after_hash"));
            return new AbstractMap.SimpleEntry<>(r,h);
        },args.toArray());
        for(var entry:rows)try{result.add(resolve(a,entry.getKey(),entry.getValue(),action));}
        catch(AuthorizationDeniedException | StateConflictException hidden){/* Do not disclose restricted endpoints. */}
        return result;
    }
    Current one(Rights a,String decision,String action){
        var items=find(a,decision,action);
        visible(items.size()==1);
        return items.getFirst();
    }
    Plan plan(Rights a,Change c,String action){
        var current=one(a,c.decision(),action);
        var r=current.root();var last=current.last();
        check(current.subject().version().equals(c.version()) && (last==null || "CLOSED".equals(last.state())));
        long until=c.untilMs()==null?Long.MAX_VALUE:c.untilMs();
        String store=Objects.requireNonNullElse(c.targetStore(),r.store()),person=Objects.requireNonNullElse(c.targetPerson(),r.person());
        if(c.reverse()!=null){
            check(last!=null && "FORWARD".equals(last.direction()) && last.id().equals(c.reverse()) &&
                    last.kind()==c.kind() && last.from()==c.fromMs() && last.until()==until);
            store=last.oldStore();person=last.oldPerson();
        }
        var proof=access(a,r,store,current.city(),action);
        String t=a.tenant();
        if(c.kind()==Kind.PERSON){
            visible(!person.equals(r.person()) && db.queryForList("""
                    SELECT contact_id FROM crm_store_contact WHERE tenant_id=? AND store_id=? AND contact_id=?
                       AND status_code='ACTIVE' FOR SHARE
                    """,t,store,person).size()==1);
            visible(db.queryForList("""
                    SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND identity_scope_bytes=CAST(? AS BINARY)
                      AND contact_id=? AND id<>? FOR SHARE
                    """,t,r.domain(),person,r.identity()).isEmpty());
            for(var other:db.queryForList("""
                    SELECT DISTINCT store_id FROM crm_store_contact WHERE tenant_id=? AND contact_id IN (?,?) AND status_code='ACTIVE'
                    """,String.class,t,r.person(),person))access(a,r,other,current.city(),action);
        }
        if(!store.equals(r.store()) && until==Long.MAX_VALUE){
            check(db.queryForList("""
                    SELECT store_id FROM crm_store_contact WHERE tenant_id=? AND contact_id=? AND status_code='ACTIVE'
                      AND (store_id=? OR (store_id=? AND is_primary=1)) FOR SHARE
                    """,t,person,store,r.store()).isEmpty());
        }
        if(c.reverse()==null && c.kind()==Kind.TIME && until==Long.MAX_VALUE)check(c.fromMs()!=r.started());
        var target=graph(t,r,r.store(),store,r.person(),person);
        String snapshot=hash(List.of(t,"A",r.id(),r.store(),store,r.person(),person,c.fromMs(),until,List.of(),0,0,0));
        return new Plan(current,store,person,until,hash(List.of(t,a.actor(),c,target,snapshot)),snapshot,
                Math.min(current.proof().deadline(),proof.deadline()));
    }
}
