package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.WecomCustomer.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomReadStore.*;
import com.rigour.merchant.api.v1.model.WecomStatus;
import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.integration.api.v1.model.WecomRead.Employee;
import com.rigour.merchant.application.port.out.WecomCustomerStore;
import com.rigour.merchant.application.service.DirectoryPaging;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.security.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
public class JdbcWecomCustomerStore implements WecomCustomerStore {
    private final JdbcTemplate db;
    private final JdbcWecomReadStore read;
    private static final int BLOCK=400;
    public JdbcWecomCustomerStore(JdbcTemplate db,JdbcWecomReadStore read){this.db=db;this.read=read;}

    private record Segment(long id,String key,String scope,String domain,String auth,String employee,
                           long binding,boolean active,long added,Long ended,String basis,long version,
                           Long contact,String nickname,long profileVersion,String employeeName) {
        boolean current(){return active && ended==null;}
    }
    private record Link(String state,Ref person,List<Ref> stores) {}
    private record Candidate(long id,long added,String state,Link link,List<Segment> visible) {
        String key(){return added+"-"+id;}
    }
    private record Rank(long added,long id,Candidate retained) {}
    private static final Link HIDDEN=new Link("RESTRICTED",null,List.of());
    private static StateConflictException changed(){return new StateConflictException("企微资料已变化，请重新查询");}
    private static boolean fresh(Employee e,long now){
        return e.baseline() && e.lastFull()>now-86400000 && !e.pending() && !e.pendingDelete()
                && !e.unresolved() && e.high()==e.watermark() && e.uncertain().isEmpty();
    }
    private static long day(String date,long fallback){
        return date==null?fallback:LocalDate.parse(date).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    }
    private static boolean contains(String value,String keyword){
        return value!=null && value.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT));
    }
    private static String slots(int size){return String.join(",",Collections.nCopies(size,"?"));}

    // Bounded identity windows prevent an employee split at a chunk boundary. No note, ID or image here.
    private Map<Long,List<Segment>> segments(String tenant,String self,List<Long> ids){
        var params=new ArrayList<Object>();params.add(tenant);params.addAll(ids);
        if(self!=null)params.add(self);
        var rows=new LinkedHashMap<Long,List<Segment>>();
        db.query("""
                SELECT i.id,i.identity_key,r.scope_key,i.identity_scope,r.auth_scope,r.employee_id,
                 r.binding_revision,r.active,r.added_at,r.ended_at,r.end_basis,r.observation_version,
                 i.contact_id,i.display_name,i.observation_version,r.employee_name
                FROM crm_wecom_identity i JOIN crm_wecom_relation r
                  ON r.tenant_id=i.tenant_id AND r.identity_id=i.id
                WHERE i.tenant_id=? AND i.id IN (
                """+slots(ids.size())+")"+(self==null?"":" AND r.employee_id=?")+
                " ORDER BY i.id,r.added_at DESC,r.employee_id",rs->{
            long id=rs.getLong(1);
            var end=rs.getTimestamp(10);
            rows.computeIfAbsent(id,k->new ArrayList<>()).add(new Segment(id,rs.getString(2),rs.getString(3),
                    rs.getString(4),rs.getString(5),rs.getString(6),rs.getLong(7),rs.getBoolean(8),
                    rs.getTimestamp(9).getTime(),end==null?null:end.getTime(),rs.getString(11),rs.getLong(12),
                    rs.getObject(13,Long.class),rs.getString(14),rs.getLong(15),rs.getString(16)));
        },params.toArray());
        return rows;
    }

    private Map<Long,Link> links(Access a,List<Long> contacts,boolean mine,long now){
        if(!a.links() || contacts.isEmpty())return Map.of();
        var args=new ArrayList<Object>();
        var time=new Timestamp(now);
        args.addAll(List.of(time,time,time));
        var visible=new StringBuilder();
        for(var scope:List.of(a.page(),a.base(),a.rights().get("person"),a.rights().get("identity"),a.rights().get("status"))){
            var predicate=StoreScopeSql.compile(scope);
            visible.append(" AND (").append(predicate.sql()).append(")");
            args.addAll(predicate.args());
        }
        if(mine){visible.append(" AND q.owner_employee_id=?");args.add(a.self());}
        visible.append(" AND q.admin_area_version=?");
        args.add(a.page().catalog().version());
        if(mine){
            visible.append(" AND ").append(StoreScopeSql.ACTIVE_PRIVATE);
            args.addAll(List.of(time,time,time));
        }
        args.add(a.tenant());args.addAll(contacts);
        var result=new HashMap<Long,Link>();
        db.query("""
                SELECT p.id,p.name,m.id,m.name,c.store_id,
                """+StoreScopeSql.OWNERSHIP_STATE+"""
                 FROM crm_contact_person p
                LEFT JOIN crm_store_contact c ON p.tenant_id=c.tenant_id AND p.id=c.contact_id AND c.status_code='ACTIVE'
                LEFT JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.store_id=q.store_id
                  AND o.id=q.current_ownership_id AND o.owner_employee_id=q.owner_employee_id
                LEFT JOIN crm_store_master m ON m.tenant_id=q.tenant_id AND m.id=q.store_id
                  AND m.record_status='ACTIVE' AND q.record_status='ACTIVE'
                  AND m.admin_area_version=q.admin_area_version AND m.admin_area_code=q.admin_area_code
                """+visible+"""
                 WHERE p.tenant_id=? AND p.id IN (
                """+slots(contacts.size())+") ORDER BY p.id,m.id",rs->{
            long key=rs.getLong(1);
            if(rs.getString(3)!=null){
                var person=new Ref(rs.getString(1),rs.getString(2));
                result.computeIfAbsent(key,k->new Link("LINKED",person,new ArrayList<>()))
                        .stores().add(new Ref(rs.getString(3),rs.getString(4),rs.getString(6)));
            } else if(!mine && rs.getString(5)==null) {
                // A-CRM-1 never exposes a standalone person.
                result.put(key,new Link("NO_STORE",null,List.of()));
            }
        },args.toArray());
        return result;
    }

    private static final class Scan {
        final MessageDigest digest;
        final Map<String,UUID> batches=new TreeMap<>();
        final Set<String> people=new HashSet<>(), stores=new HashSet<>();
        final Map<String,String> employees=new TreeMap<>();
        final PriorityQueue<Rank> page=new PriorityQueue<>(Comparator.comparingLong(Rank::added).thenComparingLong(Rank::id));
        final long offset;
        long total,active,expires;
        Long last;
        boolean partial, baselineMissing, hasMore, limited;
        final long beforeAdded,beforeId;
        Scan(long now,boolean mine,String after,long offset){
            this.offset=offset;
            expires=now+30000;
            var key=after==null?null:after.split("-");
            beforeAdded=key==null?Long.MAX_VALUE:Long.parseLong(key[0]);
            beforeId=key==null?Long.MAX_VALUE:Long.parseLong(key[1]);
            try{digest=mine?MessageDigest.getInstance("SHA-256"):null;}
            catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
        }
        void add(Object v){if(digest!=null)digest.update((v+"\n").getBytes(StandardCharsets.UTF_8));}
        void accept(Candidate c,Query q){
            total++;
            add(c);
            var link=c.link();
            if(link.person()!=null)people.add(link.person().id());
            link.stores().forEach(s->stores.add(s.id()));
            if(c.state().equals("ACTIVE")){
                if(link==HIDDEN || link.state().equals("NO_STORE"))limited=true;
                active+=c.visible().stream().filter(Segment::current).count();
            }
            // The sort key is the latest authorized follow, never a hidden follower's timestamp.
            if(c.added()>beforeAdded || c.added()==beforeAdded && c.id()>=beforeId)return;
            // On deep pages keep just authorized sort keys, never the skipped customers' full records.
            page.add(new Rank(c.added(),c.id(),offset==0?c:null));
            if(page.size()>offset+q.size()){page.poll();hasMore=true;}
        }
        List<Rank> selected(){
            var rows=new ArrayList<Rank>();
            while(page.size()>offset)rows.add(page.remove());
            return rows.reversed();
        }
    }

    private Map<String,Lease> roster(Access a,boolean mine,Scan scan,long now){
        var scopes=read.customerScopes(a.tenant());
        if(scopes.isEmpty())return Map.of();
        var floors=new HashSet<>(db.queryForList("SELECT scope_key FROM crm_wecom_read_floor WHERE tenant_id=?",String.class,a.tenant()));
        var leases=read.leases(a.tenant(),now,false);
        leases.keySet().retainAll(scopes);
        boolean hadRoster=!leases.isEmpty();
        var it=leases.values().iterator();
        while(it.hasNext()){
            var l=it.next();
            if(!floors.contains(l.scope()) || l.identityScope()==null || l.identityScope().isBlank())throw changed();
            var self=a.self()==null?null:l.staff().get(a.self());
            if(mine && (self==null || !Objects.equals(self.code(),a.page().access().employeeCode())
                    || !self.employed() || !self.visible())){it.remove();continue;}
            scan.batches.put(l.scope(),l.batch());
            scan.expires=Math.min(scan.expires,l.expires());
            if(!l.complete())scan.partial=true;
            for(var e:l.staff().values()){
                if(mine && !e.id().equals(a.self()))continue;
                if(!e.employed() || !e.visible() || !fresh(e,now))scan.partial=true;
                if(!e.baseline()){scan.baselineMissing=true;continue;}
                if(fresh(e,now))scan.expires=Math.min(scan.expires,e.lastFull()+86400000);
                scan.last=scan.last==null?e.lastFull():Math.min(scan.last,e.lastFull());
            }
        }
        if(mine && leases.isEmpty() && hadRoster)throw new AuthorizationDeniedException(READ);
        if(leases.size()!=scopes.size())scan.partial=true;
        scan.add(scan.batches);
        return leases;
    }
    private Candidate candidate(Access a, Query q, List<Segment> rows, Map<Long,Link> links,
                                Map<String,Lease> leases, Scan scan, long now, long start, long end){
        var visible=new ArrayList<Segment>();
        boolean stale=false,active=false,deleted=false,unknownCurrent=false;
        for(var s:rows){
            var l=leases.get(s.auth());
            if(l==null || !JdbcWecomDeltaStore.hash(l.identityScope()).equals(s.scope())
                    || s.domain()!=null && !s.domain().equals(l.identityScope())){
                if(s.active()){scan.partial=true;unknownCurrent=true;}
                continue;
            }
            var e=l.staff().get(s.employee());
            if(e==null || !e.employed() || !e.visible() || e.binding()!=s.binding()
                    || !managed(a.base(),e) || !managed(a.page(),e)
                    || !managed(a.rights().get("identity"),e) || !managed(a.rights().get("status"),e)){
                if(s.active()){scan.partial=true;unknownCurrent=true;}
                continue;
            }
            if(!fresh(e,now) || blocked(e,s.key()) || !s.current() && (s.active() || s.ended()==null
                    || !("SNAPSHOT_DELETE".equals(s.basis()) || "NEW_FOLLOW_INTERVAL".equals(s.basis())))){
                stale=true;scan.partial=true;continue;
            }
            if(!s.current() && !l.complete()){stale=true;continue;}
            if(s.current())active=true;
            else if("SNAPSHOT_DELETE".equals(s.basis()))deleted=true;
            visible.add(s);
        }
        if(!active && unknownCurrent)return null;

        if(!active && (stale || !deleted)){
            if(!stale || q.keyword()!=null || q.employeeId()!=null || q.linkState()!=null || q.addedFrom()!=null
                    || q.addedTo()!=null || !Set.of("STALE","ANY").contains(q.relationState()))return null;
            return new Candidate(rows.getFirst().id(),0,"STALE",HIDDEN,List.of());
        }
        String state=active?"ACTIVE":"ENDED";
        var first=visible.getFirst();
        var current=visible.stream().filter(s->s.current()==state.equals("ACTIVE")).toList();
        if(!active && !"SNAPSHOT_DELETE".equals(first.basis())){
            scan.partial=true;
            return null;
        }
        if(active && "ALL".equals(q.view()))
            current.forEach(s->scan.employees.put(s.employee(),s.employeeName()));
        if(!state.equals(q.relationState()) && !"ANY".equals(q.relationState()))return null;
        if(current.stream().noneMatch(s->s.added()>=start && s.added()<end
                && (q.employeeId()==null || state.equals("ACTIVE") && q.employeeId().equals(s.employee()))))return null;
        var link=!active || !a.links()?HIDDEN:first.contact()==null
                ?new Link("UNBOUND",null,List.of()):links.getOrDefault(first.contact(),HIDDEN);
        if(q.linkState()!=null && !q.linkState().equals(link.state())
                && !("PENDING".equals(q.linkState()) && Set.of("UNBOUND","NO_STORE").contains(link.state())))return null;
        var term=q.keyword();
        if(term!=null && (!active || !(contains(first.nickname(),term)
                || link.person()!=null && contains(link.person().name(),term)
                || link.stores().stream().anyMatch(s->contains(s.name(),term)))))return null;
        visible.sort(Comparator.comparing((Segment s)->!s.employee().equals(a.self()))
                .thenComparing(Segment::added,Comparator.reverseOrder()).thenComparing(Segment::employee));
        return new Candidate(first.id(),current.getFirst().added(),state,link,visible);
    }

    private Row render(Access a,Candidate c,List<Fact> facts,Map<String,Lease> leases,
                       boolean detail,int skip,int size,Long last,Set<String> tagOptions){
        var summary=new ArrayList<Interval>();
        var timeline=new ArrayList<Interval>();
        boolean active="ACTIVE".equals(c.state());
        WecomStatus.Profile profile=null;
        String note=null;
        int index=0;
        for(var s:c.visible()){
            boolean mine=s.employee().equals(a.self());
            var lease=leases.get(s.auth());
            var employee=lease.staff().get(s.employee());
            boolean inPage=detail && index>=skip && index<skip+size;
            index++;
            WecomStatus.Follow fields=null;
            Integer addWay=null;
            List<String> tags=List.of();
            String remarkSummary=null;
            if(s.current()){
                var f=facts.stream().filter(x->x.active() && x.employee().equals(s.employee())
                        && x.added()==s.added() && x.binding()==s.binding() && x.auth().equals(s.auth())
                        && x.key().equals(s.key())).findFirst().orElseThrow(JdbcWecomCustomerStore::changed);
                String id=f.identityScope()==null?null:f.external();
                if(id!=null && !s.key().equals(
                        com.rigour.integration.api.v1.model.WecomSnapshot.hash(List.of(f.identityScope(),id))))throw changed();
                boolean full=detail && id!=null && read.allowCopy(lease) && managed(a.rights().get("copy"),employee);
                if(profile==null || full){
                    String display=id==null?"待同步":id.length()<=6?"••••":id.substring(0,2)+"••••"+id.substring(id.length()-3);
                    profile=new WecomStatus.Profile(f.nickname(),WecomDelta.avatarAllowed(f.avatar())?f.avatar():null,
                            display,full?id:null,full);
                }
                if(inPage || a.rights().containsKey("notes")){
                    fields=read.follow(lease,employee,f,mine,inPage?a.rights():Map.of("notes",a.rights().get("notes")));
                    if(fields!=null){
                        addWay=fields.addWay();
                        tags=fields.tags()==null?List.of():fields.tags();
                        tagOptions.addAll(tags);
                        if(fields.remark()!=null && !fields.remark().isBlank()){
                            remarkSummary=fields.remark().substring(0,Math.min(40,fields.remark().length()));
                            if(mine && note==null)note=remarkSummary;
                        }
                    }
                }
                summary.add(new Interval(mine,f.name(),s.added(),null,"ACTIVE",null,null,addWay,tags,remarkSummary));
            }
            if(inPage)timeline.add(new Interval(mine,s.current()?s.employeeName():null,s.added(),s.ended(),
                    s.current()?"ACTIVE":s.basis(),fields,null,addWay,tags,remarkSummary));
        }
        if(!active && !c.visible().isEmpty()){
            var newest=c.visible().stream().max(Comparator.comparingLong(Segment::added)).orElseThrow();
            summary.add(new Interval(false,null,newest.added(),newest.ended(),newest.basis(),null));
        }
        return new Row(Long.toString(c.id()),profile,note,summary,c.link().state(),c.state(),c.link().person(),
                c.link().stores(),timeline,last);
    }

    private boolean matchesDetailFilter(Access a,Query q,Candidate c,List<Fact> facts,Map<String,Lease> leases,long start,long end){
        if(!"ACTIVE".equals(c.state()))return false;
        String needle=q.tag()==null?null:q.tag().toLowerCase(Locale.ROOT);
        for(var s:c.visible()){
            if(!s.current() || s.added()<start || s.added()>=end)continue;
            if(q.employeeId()!=null && !q.employeeId().equals(s.employee()))continue;
            var lease=leases.get(s.auth());
            var employee=lease.staff().get(s.employee());
            var fact=facts.stream().filter(x->x.active() && x.employee().equals(s.employee())
                    && x.added()==s.added() && x.binding()==s.binding() && x.auth().equals(s.auth())
                    && x.key().equals(s.key())).findFirst().orElse(null);
            if(fact==null)continue;
            var fields=read.follow(lease,employee,fact,s.employee().equals(a.self()),Map.of("notes",a.rights().get("notes")));
            if(fields==null)continue;
            if(q.addWay()!=null && !Objects.equals(q.addWay(),fields.addWay()))continue;
            if(needle!=null && (fields.tags()==null || fields.tags().stream()
                    .noneMatch(t->t!=null && t.toLowerCase(Locale.ROOT).contains(needle))))continue;
            return true;
        }
        return false;
    }

    private List<Candidate> candidates(Access a,Query q,List<Long> ids,boolean mine,Map<String,Lease> leases,
                                       Scan scan,long now,long start,long end){
        var groups=segments(a.tenant(),mine?a.self():null,ids);
        var contacts=groups.values().stream().map(group->group.getFirst().contact()).filter(Objects::nonNull).distinct().toList();
        var links=links(a,contacts,mine,now);
        var batchCandidates=new ArrayList<Candidate>();
        for(var group:groups.values()){
            var c=candidate(a,q,group,links,leases,scan,now,start,end);
            if(c!=null)batchCandidates.add(c);
        }
        return batchCandidates;
    }

    @Override
    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Result read(Access a,Query q,String identity,String after,long now){
        boolean mine="MINE".equals(q.view()),detail=identity!=null;
        var scan=new Scan(now,mine,detail?null:after,DirectoryPaging.offset(q.page(),q.size()));
        var leases=roster(a,mine,scan,now);
        if(leases.isEmpty()){
            boolean configured=!read.customerScopes(a.tenant()).isEmpty();
            var previous=configured?db.queryForList("SELECT verified_ms FROM crm_wecom_read_head WHERE tenant_id=? AND complete=1 AND scope_key IN ("
                    +slots(read.customerScopes(a.tenant()).size())+")",Long.class,
                    java.util.stream.Stream.concat(java.util.stream.Stream.of(a.tenant()),read.customerScopes(a.tenant()).stream()).toArray()):List.<Long>of();
            return new Result(List.of(),null,null,"empty",!configured?"NOT_CONFIGURED":previous.isEmpty()?"SYNCING":"STALE",
                    previous.stream().min(Long::compareTo).orElse(null),scan.expires,Map.of(),null,null,null,List.of());
        }
        long start=day(q.addedFrom(),Long.MIN_VALUE),end=day(q.addedTo(),Long.MAX_VALUE);
        boolean detailFilter=!detail && (q.addWay()!=null || q.tag()!=null);
        long lastId=0;
        do {
            var ids=detail?List.of(Long.valueOf(identity)):db.queryForList(
                    "SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND id>? ORDER BY id LIMIT "+BLOCK,
                    Long.class,a.tenant(),lastId);
            if(ids.isEmpty())break;
            lastId=ids.getLast();
            var batchCandidates=candidates(a,q,ids,mine,leases,scan,now,start,end);
            if(detailFilter && !batchCandidates.isEmpty()){
                var activeIds=batchCandidates.stream().filter(c->"ACTIVE".equals(c.state()))
                        .map(c->Long.toString(c.id())).toList();
                var batchFacts=activeIds.isEmpty()?Map.<String,List<Fact>>of():read.facts(a.tenant(),
                        new WecomStatus.Query(q.view(),null,List.of(),activeIds,false),true,false);
                for(var c:batchCandidates)
                    if(matchesDetailFilter(a,q,c,batchFacts.getOrDefault(Long.toString(c.id()),List.of()),leases,start,end))
                        scan.accept(c,q);
            } else {
                for(var c:batchCandidates)scan.accept(c,q);
            }
            if(detail || ids.size()<BLOCK)break;
        }while(true);
        var ranks=scan.selected();
        List<Candidate> selected;
        if(scan.offset==0 || ranks.isEmpty()){
            selected=ranks.stream().map(Rank::retained).toList();
        }else{
            // Read only the chosen page again under the same repeatable-read snapshot.
            var byId=new HashMap<Long,Candidate>();
            var pageIds=ranks.stream().map(Rank::id).toList();
            for(var c:candidates(a,q,pageIds,mine,leases,scan,now,start,end))byId.put(c.id(),c);
            if(byId.size()!=ranks.size())throw changed();
            selected=pageIds.stream().map(byId::get).toList();
        }
        var ids=selected.stream().filter(c->"ACTIVE".equals(c.state())).map(c->Long.toString(c.id())).toList();
        var facts=ids.isEmpty()?Map.<String,List<Fact>>of():read.facts(a.tenant(),
                new WecomStatus.Query(q.view(),null,List.of(),ids,false),a.rights().containsKey("notes"),false);
        int skip=detail && after!=null?Integer.parseInt(after):0;
        var tagOptions=new TreeSet<String>();
        var items=selected.stream().map(c->render(a,c,facts.getOrDefault(Long.toString(c.id()),List.of()),
                leases,detail,skip,q.size(),scan.last,tagOptions)).toList();
        String next=null;
        if(detail && !selected.isEmpty() && selected.getFirst().visible().size()>skip+q.size())next=""+(skip+q.size());
        if(!detail && scan.hasMore)next=selected.getLast().key();
        boolean complete=!scan.partial;
        boolean linked=complete && a.links() && !scan.limited;
        String status=complete?"READY":scan.baselineMissing && scan.last==null?"SYNCING":scan.total==0?"STALE":"PARTIAL";
        return new Result(items,complete?scan.total:null,next,mine?HexFormat.of().formatHex(scan.digest.digest()):"keyset",
                status,scan.last,scan.expires,scan.batches,linked?(long)scan.people.size():null,
                complete?scan.active:null,linked?(long)scan.stores.size():null,
                scan.employees.entrySet().stream().map(e->new Ref(e.getKey(),e.getValue())).toList(),
                null,List.of(),List.copyOf(tagOptions));
    }

    @Override
    public void recheck(String tenant,Map<String,UUID> batches){
        if(batches.isEmpty())return;
        var current=new HashMap<String,UUID>();
        db.query("""
                SELECT h.scope_key,h.batch_id FROM crm_wecom_read_head h JOIN crm_wecom_fence f
                USING(tenant_id,scope_key,generation) JOIN crm_wecom_read_floor d USING(tenant_id,scope_key)
                WHERE h.tenant_id=? AND f.paused=0 AND h.expires_ms>?
                """,rs->{current.put(rs.getString(1),UUID.fromString(rs.getString(2)));},tenant,System.currentTimeMillis());
        current.keySet().retainAll(read.customerScopes(tenant));
        if(!current.entrySet().containsAll(batches.entrySet()))throw changed();
    }
}
