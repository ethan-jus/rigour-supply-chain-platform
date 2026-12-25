package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.ReviewCase.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import static com.rigour.merchant.infrastructure.persistence.repository.ReviewCaseReader.*;
import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.merchant.application.port.out.PersonLinkStore.*;
import com.rigour.merchant.application.port.out.ReviewDispatch.*;
import com.rigour.merchant.application.port.out.ReviewCaseStore;
import com.rigour.shared.context.AuthorizationDeniedException;
import java.util.*;
import java.sql.Timestamp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.type.TypeReference;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcReviewCaseStore implements ReviewCaseStore {
    private final JdbcTemplate db;
    private final JdbcPersonLinkStore people;
    private final JdbcReviewDispatch dispatch;
    private final ReviewCaseReader reader;
    private final Set<String> flags;
    private final ObjectMapper json=new ObjectMapper();
    public JdbcReviewCaseStore(JdbcTemplate db,JdbcPersonLinkStore people,JdbcReviewDispatch dispatch,
            @Value("${crm.match.case-actions:}") Set<String> flags){
        this.db=db;this.people=people;this.dispatch=dispatch;this.flags=flags;
        reader=new ReviewCaseReader(db,people,flags);
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Page sources(List<com.rigour.merchant.application.service.StoreScope> scopes,String city,int page,int size,boolean export){
        var t=scopes.getFirst().access().tenantId();
        var prefix=t+"/"+city+"/DINGHUOBAO/";
        if(!flags.contains(prefix+"read") && !export)return Page.empty("DISABLED");
        if(!flags.contains(prefix+"read") || export && !flags.contains(prefix+"export"))throw new AuthorizationDeniedException(READ);
        var latest=new MatchPageReader(db,scopes.subList(2,scopes.size())).read(scopes.getFirst(),scopes.get(1),city,"ALL",1,Integer.MAX_VALUE);
        if(latest.watermark()==null)return Page.empty(latest.status());
        var rows=latest.items().stream().filter(r->Set.of("REVIEW","UNMATCHED").contains(r.state())).toList();
        var cards=new ArrayList<Card>();
        for(var row:rows.stream().skip(export?0:(long)(page-1)*size).limit(export?Long.MAX_VALUE:size).toList()){
            var original=db.queryForMap("""
                    SELECT BIN_TO_UUID(x.binding_id) source_key,b.source_name FROM crm_match_source x JOIN crm_source_binding b
                    ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id WHERE x.tenant_id=? AND x.id=?
                    """,t,row.id());
            var stores=row.candidates().stream().map(c->c.storeId()).sorted().toList();
            var key=hash(List.of(t,"SOURCE","DINGHUOBAO",original.get("source_key"),stores,row.fromMs(),row.untilMs()));
            var label=String.join(" / ",row.candidates().stream().map(c->c.name()+" · "+c.address()).toList());
            cards.add(new Card(UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)),null,city,
                    ReviewCaseReader.mask((String)original.get("source_name")),label,"已隐藏",row.reason(),"OPERATIONS",
                    "SOURCE",null,row.fromMs(),row.untilMs(),row.orders(),null,false,null,0));
        }
        long now=System.currentTimeMillis();
        return new Page(cards,rows.size(),new Metrics(rows.size(),0,0,null,null),now,now+25000);
    }
    public Page list(Rights a,String store,String city,String state,int page,int size,boolean export){
        return reader.list(a,store,city,state,page,size,export);
    }
    private String body(Rights a,Command c){
        return hash(List.of(a.tenant(),a.actor(),c));
    }
    private List<Result> existing(Rights a,Command c){
        var rows=db.queryForList("""
                SELECT actor_id,command_hash,result_json FROM crm_match_case_request WHERE tenant_id=? AND request_id=? FOR SHARE
                """,a.tenant(),c.requestId());
        if(rows.isEmpty())return null;
        var row=rows.getFirst();
        check(a.actor().equals(row.get("actor_id")) && body(a,c).equals(row.get("command_hash")));
        return row.get("result_json")==null?null:json.readValue((String)row.get("result_json"),new TypeReference<List<Result>>(){});
    }
    public List<Result> replay(Rights a,Command c){
        var results=existing(a,c);
        if(results!=null)for(var item:c.items())reader.one(a,item.id());
        return results;
    }
    private record Destination(Seed seed,String fingerprint){}
    private Destination target(Rights a,Entry e,String store){
        var candidate=people.review(at(a,store),e.identity(),null,false);
        check(candidate!=null);
        var rows=db.queryForList("""
                SELECT m.name,m.address,q.owner_employee_id,q.owner_employee_code,q.admin_area_version,
                   i.display_name,i.contact_id FROM crm_store_master m JOIN crm_store_summary q ON q.tenant_id=m.tenant_id AND q.store_id=m.id
                JOIN crm_wecom_identity i ON i.tenant_id=m.tenant_id AND i.id=?
                WHERE m.tenant_id=? AND m.id=? AND m.business_status<>'CLOSED' AND m.record_status='ACTIVE'
                  AND CASE WHEN q.province_code IN ('110000','120000','310000','500000') THEN q.province_code
                    ELSE COALESCE(q.city_code,q.county_code) END=? FOR SHARE
                """,e.identity(),a.tenant(),store,e.card().city());
        if(rows.size()!=1 || !flags.contains(a.tenant()+"/"+e.card().city()+"/FRIENDS/dispatch")
                || !flags.contains(a.tenant()+"/"+e.card().city()+"/FRIENDS/decide"))throw new AuthorizationDeniedException(DECIDE);
        var r=rows.getFirst();
        String fp=JdbcReviewDispatch.evidence(e.domain(),e.key(),(String)r.get("display_name"),e.person(),store,
                (String)r.get("name"),(String)r.get("address"),candidate.option().added());
        return new Destination(new Seed(a.tenant(),e.card().city(),(String)r.get("admin_area_version"),List.of(),store,
                r.get("owner_employee_id").toString(),(String)r.get("owner_employee_code"),e.identity(),e.domain(),e.key(),
                e.person(),"FRIENDS",candidate.option().added(),null,0,fp,false,false,List.of()),hash(List.of(fp,candidate.option().version())));
    }
    private static List<String> targets(Item i){return i.targets()==null?List.of():i.targets();}
    private PersonLink.Command link(Rights a,Entry e,Command c,Item i){
        String id=hash(List.of("case",a.tenant(),a.actor(),c.requestId(),i.id()));
        check(!"IDENTITY_CONFLICT".equals(e.card().reason()) && (e.option().linked()?i.contactId()==null:
                i.contactId()!=null || i.name()!=null && !i.name().isBlank()));
        if(i.contactId()!=null)check(db.queryForList("""
                SELECT p.id FROM crm_contact_person p JOIN crm_store_contact x ON x.tenant_id=p.tenant_id AND x.contact_id=p.id
                WHERE p.tenant_id=? AND p.id=? AND x.store_id=? AND p.revision=? AND x.revision=? AND x.status_code='ACTIVE' FOR SHARE
                """,a.tenant(),i.contactId(),e.card().storeId(),i.personRevision(),i.relationRevision()).size()==1);
        return new PersonLink.Command(id,e.card().storeId(),a.view(),e.identity(),e.option().selection(),e.option().version(),
                i.contactId(),i.personRevision(),i.relationRevision(),i.name(),i.role(),c.reason());
    }
    public Plan plan(Rights a,Command c){
        var steps=new ArrayList<Step>();
        String city=null;
        for(var i:c.items()){
            var e=reader.one(a,i.id());
            var card=e.card();
            check(card.version().equals(i.version()) && (city==null || city.equals(card.city())));
            city=card.city();
            boolean claim=i.action()==Action.CLAIM;
            check(claim?"OPERATIONS".equals(card.state()) && !a.mine():Set.of("OPEN","HELD").contains(card.state()));
            check(i.action()!=Action.CHANGE_STORE || !targets(i).contains(card.storeId()));
            var impact=new Impact(i.id(),card.name(),card.state(),i.action(),targets(i),0);
            var targetVersions=targets(i).stream().filter(v->!v.equals(card.storeId())).sorted()
                    .map(v->target(a,e,v).fingerprint()).toList();
            var command=i.action()==Action.CONFIRM?link(a,e,c,i):null;
            steps.add(new Step(i,impact,command,hash(Arrays.asList(i,impact,e.fingerprint(),targetVersions,command)),card.expires()));
        }
        return new Plan(steps,hash(List.of(a.tenant(),a.actor(),a.view(),c.reason(),steps.stream().map(Step::fingerprint).toList())));
    }
    public Preview preview(Rights a,Command c){
        var plan=plan(a,c);
        var key=UUID.randomUUID();
        long until=System.currentTimeMillis()+300000;
        db.update("""
                INSERT INTO crm_match_case_preview(tenant_id,id,actor_id,request_digest,impact_digest,expires_at)
                VALUES(?,?,?,?,?,?)
                """,a.tenant(),key.toString(),a.actor(),body(a,c),plan.digest(),new Timestamp(until));
        return new Preview(key,until,plan.steps().stream().map(Step::impact).toList(),plan.digest());
    }
    private void consume(Rights a,Command c,Plan plan){
        var original=new Command(c.view(),c.requestId(),c.reason(),c.items(),null);
        check(db.update("""
                UPDATE crm_match_case_preview SET consumed_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND id=? AND actor_id=? AND request_digest=? AND impact_digest=?
                  AND consumed_at IS NULL AND expires_at>UTC_TIMESTAMP(6)
                """,a.tenant(),c.preview().toString(),a.actor(),body(a,original),plan.digest())==1);
    }
    public List<Result> commit(Rights a,Command c,Plan before,Map<UUID,Live> live){
        db.update("""
                INSERT INTO crm_match_case_request(tenant_id,request_id,actor_id,command_hash,created_at)
                VALUES(?,?,?,?,UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE request_id=request_id
                """,a.tenant(),c.requestId(),a.actor(),body(a,c));
        var prior=replay(a,c);
        if(prior!=null)return prior;
        for(var identity:c.items().stream().map(i->db.queryForObject(
                "SELECT identity_id FROM crm_match_case WHERE tenant_id=? AND id=?",String.class,a.tenant(),i.id().toString())).distinct().sorted().toList())
            CorrectionGuard.checkFree(db,a.tenant(),identity);
        var ids=c.items().stream().map(Item::id).sorted().toList();
        for(var id:ids)check(db.queryForList("SELECT id FROM crm_match_case WHERE tenant_id=? AND id=? FOR UPDATE",
                a.tenant(),id.toString()).size()==1);
        var now=plan(a,c);
        check(before.digest().equals(now.digest()));
        if(c.preview()!=null)consume(a,c,now);
        var result=new ArrayList<Result>();
        for(var step:now.steps())result.add(apply(a,c,step,live.get(step.item().id())));
        check(db.update("UPDATE crm_match_case_request SET result_json=? WHERE tenant_id=? AND request_id=?",
                json.writeValueAsString(result),a.tenant(),c.requestId())==1);
        long time=System.currentTimeMillis();
        check(before.steps().stream().allMatch(s->s.expires()>time) && now.steps().stream().allMatch(s->s.expires()>time) && live.values().stream().allMatch(p->p.until()>time));
        return result;
    }
    private Result apply(Rights a,Command c,Step step,Live live){
        var i=step.item();
        var e=reader.one(a,i.id());
        check(e.card().version().equals(i.version()));
        String t=a.tenant(),id=i.id().toString();
        long rev=e.revision()+1;
        var children=new ArrayList<UUID>();
        String state=switch(i.action()){
            case CLAIM -> {
                dispatch.reassign(t,i.id(),rev,new Route(a.writer().access().employeeId(),"CLAIMED"));
                yield "OPEN";
            }
            case ESCALATE -> {
                dispatch.reassign(t,i.id(),rev,new Route(null,"ESCALATE"));
                yield "OPERATIONS";
            }
            case DEFER -> "HELD";
            case NOT_PERSON -> {
                String negative=hash(Arrays.asList(t,"WECOM",e.key(),"PERSON",e.card().storeId(),e.person(),
                        e.domain(),e.identity(),e.card().fromMs(),Long.MAX_VALUE,e.fingerprint()));
                db.update("""
                        INSERT INTO crm_match_case_negative(tenant_id,negative_key,case_id,revision,source_code,source_key,
                            kind,store_id,candidate_id,identity_domain,identity_key,from_ms,until_ms,fingerprint,rejected_at)
                        VALUES(?,?,?,?,'WECOM',?,'PERSON',?,?,CAST(? AS BINARY),?,?,?,?,UTC_TIMESTAMP(6))
                        """,t,negative,id,rev,e.key(),e.card().storeId(),e.person(),e.domain(),e.key(),
                        e.card().fromMs(),Long.MAX_VALUE,e.fingerprint());
                yield "EXCLUDED";
            }
            case CHANGE_STORE,SPLIT -> {
                for(String store:targets(i))if(!store.equals(e.card().storeId())){
                    var seed=target(a,e,store).seed();
                    children.add(dispatch.persist(seed,new Route(a.writer().access().employeeId(),"RECHECK"),i.id()));
                }
                yield targets(i).contains(e.card().storeId())?"OPEN":"REPLACED";
            }
            case CONFIRM -> {
                check(live!=null);
                people.confirm(at(a,e.card().storeId()),step.link(),live.check(),live.until());
                yield "CONFIRMED";
            }
        };
        db.update("""
                INSERT INTO crm_match_case_decision(tenant_id,case_id,revision,request_id,action_code,reason,actor_id,fingerprint,decided_at)
                VALUES(?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))
                """,t,id,rev,c.requestId(),i.action().name(),c.reason().strip(),a.actor(),e.fingerprint());
        check(db.update("""
                UPDATE crm_match_case SET revision=?,state=?,decided_at=IF(?,UTC_TIMESTAMP(6),NULL)
                WHERE tenant_id=? AND id=? AND revision=?
                """,rev,state,Set.of("EXCLUDED","CONFIRMED","REPLACED").contains(state),t,id,e.revision())==1);
        return new Result(i.id(),state,children);
    }
}
