package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.ReviewCase.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.merchant.application.port.out.PersonLinkStore.Rights;
import com.rigour.merchant.application.service.ReviewCaseService;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

final class ReviewCaseReader {
    private final JdbcTemplate db;
    private final JdbcPersonLinkStore people;
    private final Set<String> flags;
    ReviewCaseReader(JdbcTemplate db,JdbcPersonLinkStore people,Set<String> flags){
        this.db=db;this.people=people;this.flags=flags;
    }
    record Entry(Card card,long revision,String identity,String fingerprint,String source,String domain,String key,
                 String person,PersonLink.Option option,Long elapsed,boolean delivered){}
    static void check(boolean ok){
        if(!ok)throw new StateConflictException("核实卡、权限或证据已变化，请刷新再核实");
    }
    static Rights at(Rights a,String store){return new Rights(store,a.view(),a.writer(),a.scopes());}
    private static final String QUERY="""
            SELECT c.*,a.employee_id,a.route,i.identity_scope,i.identity_key,i.display_name,i.contact_id,
              m.name,m.address,x.role_name,TIMESTAMPDIFF(MICROSECOND,c.created_at,c.decided_at) DIV 1000 AS elapsed,
              EXISTS(SELECT 1 FROM crm_match_case_assignment h WHERE h.tenant_id=c.tenant_id AND h.case_id=c.id
                      AND h.employee_id IS NOT NULL) AS delivered
            FROM crm_match_case c JOIN crm_match_case_assignment a ON a.tenant_id=c.tenant_id AND a.current_case=c.id
            JOIN crm_wecom_identity i ON i.tenant_id=c.tenant_id AND i.id=c.identity_id
            JOIN crm_store_master m ON m.tenant_id=c.tenant_id AND m.id=c.store_id
            LEFT JOIN crm_store_contact x ON x.tenant_id=c.tenant_id AND x.store_id=c.store_id AND x.contact_id=i.contact_id
                AND x.status_code='ACTIVE'
            WHERE c.tenant_id=? AND c.kind='PERSON' AND m.record_status='ACTIVE' AND m.business_status<>'CLOSED'
            """;
    private static final String ASSIGNED=" AND (a.employee_id=? OR (a.employee_id IS NULL AND ?=0))";
    private static String safe(String s){
        return Objects.toString(s,"").replaceAll("[\\p{Cntrl}]|(?:\\p{Nd}[ -]*){5,}|\\S+@\\S+","***");
    }
    static String mask(String s){
        if(s==null || s.isBlank() || !Character.isLetter(s.codePointAt(0)))return "企微客户 · ***";
        return s.substring(0,s.offsetByCodePoints(0,1))+"***";
    }
    private Entry project(Rights a,Map<String,Object> r,String action){
        String city=(String)r.get("city"),source=(String)r.get("source_code"),state=(String)r.get("state");
        String flag=a.tenant()+"/"+city+"/"+source+"/";
        if(!flags.contains(flag+"read") || !flags.contains(flag+action))return null;
        String store=r.get("store_id").toString(),identity=r.get("identity_id").toString();
        UUID id=UUID.fromString(r.get("id").toString());
        boolean closed=Set.of("CONFIRMED","EXCLUDED","REPLACED").contains(state);
        UUID selection=r.get("selection_id")==null?null:UUID.fromString(r.get("selection_id").toString());
        String domain=(String)r.get("identity_scope"),key=(String)r.get("identity_key"),name=(String)r.get("name");
        String address=(String)r.get("address"),display=(String)r.get("display_name"),fp=(String)r.get("fingerprint");
        String person=Objects.toString(r.get("candidate_id"),null);
        long rev=((Number)r.get("revision")).longValue(),from=((Number)r.get("from_ms")).longValue();
        if(CorrectionGuard.blocked(db,a.tenant(),identity,store,person,from))return null;
        if(!closed && !fp.equals(JdbcReviewDispatch.evidence(domain,key,display,Objects.toString(r.get("contact_id"),null),
                store,name,address,from)))return null;
        var option=a.readOnly()?people.reviewRead(at(a,store),identity,selection,closed,
                Objects.toString(r.get("employee_id"),null),city):people.review(at(a,store),identity,selection,closed);
        if(option==null || option.option().added()!=from || !source.equals(option.option().source()) || option.expires()<=System.currentTimeMillis())return null;
        String version=hash(Arrays.asList(a.tenant(),a.actor(),a.view(),id,rev,fp,option.option().version(),
                r.get("employee_id"),r.get("route"),state,city));
        boolean assignedElsewhere=r.get("employee_id")!=null &&
                !r.get("employee_id").toString().equals(a.writer().access().employeeId());
        var card=new Card(id,store,city,safe(name),safe(address),mask(display),(String)r.get("reason"),state,
                (String)r.get("route"),assignedElsewhere?null:version,from,null,0,(String)r.get("parent_id"),
                option.option().linked(),safe((String)r.get("role_name")),option.expires());
        return new Entry(card,rev,identity,fp,source,domain,key,person,option.option(),
                r.get("elapsed")==null?null:((Number)r.get("elapsed")).longValue(),((Number)r.get("delivered")).intValue()!=0);
    }
    Entry one(Rights a,UUID id){
        var rows=db.queryForList(QUERY+ASSIGNED+" AND c.id=? FOR SHARE",a.tenant(),a.writer().access().employeeId(),a.mine(),id.toString());
        var entry=rows.size()==1?project(a,rows.getFirst(),"decide"):null;
        if(entry==null)throw new AuthorizationDeniedException(DECIDE);
        return entry;
    }
    Page list(Rights a,String store,String city,String state,int page,int size,boolean export){
        long until=System.currentTimeMillis()+25000;
        var entries=new ArrayList<Entry>();
        var args=new ArrayList<Object>(List.of(a.tenant()));
        String sql=QUERY;
        if(!a.readOnly() || a.mine()){
            sql+=ASSIGNED;
            args.add(a.writer().access().employeeId());
            args.add(a.mine());
        }
        if(store!=null){sql+=" AND c.store_id=?";args.add(store);}
        if(city!=null){sql+=" AND c.city=?";args.add(city);}
        if("ACTIVE".equals(state))sql+=" AND c.state IN ('OPEN','HELD','OPERATIONS')";
        for(var r:db.queryForList(sql+" ORDER BY c.created_at,c.id",args.toArray())){
            if(!Set.of("ACTIVE","ALL").contains(state) && !state.equals(ReviewCaseService.category((String)r.get("state"))))continue;
            try{
                var e=project(a,r,export?"export":"read");
                if(e!=null){entries.add(e);until=Math.min(until,e.card().expires());}
            }catch(AuthorizationDeniedException | StateConflictException hidden){/* Scope changes hide the whole row. */}
        }
        var durations=entries.stream().map(Entry::elapsed).filter(Objects::nonNull).sorted().toList();
        int count=durations.size();
        var metrics=new Metrics(entries.size(),(int)entries.stream().filter(Entry::delivered).count(),count,
                count==0?null:durations.get((count-1)/2),count==0?null:durations.get((9*count-1)/10));
        var cards=entries.stream().skip(export?0:(long)(page-1)*size).limit(export?Long.MAX_VALUE:size).map(Entry::card).toList();
        long now=System.currentTimeMillis();
        check(until>now);
        return new Page(cards,entries.size(),metrics,now,until);
    }
}
