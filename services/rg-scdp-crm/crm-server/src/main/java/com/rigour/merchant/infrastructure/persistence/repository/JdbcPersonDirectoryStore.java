package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonDirectory.*;
import com.rigour.merchant.application.port.out.PersonDirectoryStore;
import com.rigour.merchant.application.service.DirectoryPaging;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
public class JdbcPersonDirectoryStore implements PersonDirectoryStore {
    private final JdbcTemplate db;
    private final JdbcWecomReadStore wecom;
    private final boolean email,roles;
    private static final int BLOCK=400;

    public JdbcPersonDirectoryStore(JdbcTemplate db,JdbcWecomReadStore wecom,
            @Value("${crm.contact-email.read-enabled:false}") boolean email,
            @Value("${crm.contact-roles.read-enabled:false}") boolean roles) {
        this.db=db; this.wecom=wecom; this.email=email; this.roles=roles;
    }

    // Grant masks are evaluated on the same row as the filters. Never combine geography
    // from one grant with the owner or WeCom follower of another.
    private static final class Masks {
        private final StoreScope scope;
        private final Map<BitSet,StoreScope> scopes=new HashMap<>();
        Masks(StoreScope scope) { this.scope=scope; }
        void select(StringBuilder sql,List<Object> args) {
            if(scope==null)return;
            for(var g:scope.access().grants()){
                var p=StoreScopeSql.compile(scope,List.of(g));
                sql.append(",(").append(p.sql()).append(")");
                args.addAll(p.args());
            }
        }
        int width(){return scope==null?0:scope.access().grants().size();}
        StoreScope get(ResultSet rs,int start) throws SQLException {
            if(scope==null)return null;
            var a=scope.access();
            var mask=new BitSet();
            for(int i=0;i<a.grants().size();i++) if(rs.getBoolean(start+i)) mask.set(i);
            if(mask.isEmpty())return null;
            return scopes.computeIfAbsent(mask,m->new StoreScope(
                    new StoreAccessView(a.tenantId(),a.userId(),a.action(),a.version(),a.employeeId(),a.employeeCode(),
                            a.employeeName(),a.departmentId(),a.permissions(),m.stream().mapToObj(a.grants()::get).toList(),
                            a.personalLimitEnabled(),a.personalAreas()),scope.catalog(),scope.departmentMembers()));
        }
    }
    private record Link(long person,long shop,String revision,String city,String owner,String code,String ownership,
                        boolean primary,String cooperation,String roleName,boolean hasPhone,StoreScope base,StoreScope status) {}
    private record Hit(long person,long shop,String state,String ownership) {
        JdbcContactRoles.Key key(){return new JdbcContactRoles.Key(Long.toString(shop),Long.toString(person));}
    }

    private static void eq(StringBuilder sql,List<Object> args,String field,Object value) {
        if(value!=null){sql.append(" AND ").append(field).append("=?"); args.add(value);}
    }

    private record Match(String sql,List<Object> args) {}
    private Match matching(Rights r,Query q,String detail,long upper,long now) {
        var args=new ArrayList<Object>();
        var sql=new StringBuilder();
        sql.append("""
                 FROM crm_store_contact c
                 JOIN crm_contact_person p ON p.tenant_id=c.tenant_id AND p.id=c.contact_id
                 JOIN crm_store_master m ON m.tenant_id=c.tenant_id AND m.id=c.store_id
                 JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                 LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.store_id=q.store_id
                   AND o.id=q.current_ownership_id AND o.owner_employee_id=q.owner_employee_id
                 WHERE c.tenant_id=? AND c.status_code='ACTIVE' AND m.record_status='ACTIVE'
                   AND q.record_status='ACTIVE' AND q.admin_area_version=?
                   AND m.admin_area_version=q.admin_area_version AND m.admin_area_code=q.admin_area_code
                """);
        args.addAll(List.of(r.person().access().tenantId(),r.person().catalog().version()));
        if(!"ALL".equals(q.view())){
            sql.append(" AND ").append(StoreScopeSql.ACTIVE_PRIVATE);
            var time=new Timestamp(now);
            args.addAll(List.of(time,time,time));
        }
        for(var scope:List.of(r.person(),r.view())) {
            var predicate=StoreScopeSql.compile(scope);
            sql.append(" AND (").append(predicate.sql()).append(")");
            args.addAll(predicate.args());
        }
        if("MINE".equals(q.view()))eq(sql,args,"q.owner_employee_id",Long.valueOf(r.view().access().employeeId()));
        if(detail!=null)eq(sql,args,"c.contact_id",Long.valueOf(detail));
        sql.append(detail==null?" AND c.contact_id<=?":" AND c.store_id<=?");
        args.add(upper);
        eq(sql,args,"q.city_code",q.cityCode());
        if(q.ownerEmployeeId()!=null)eq(sql,args,"q.owner_employee_id",Long.valueOf(q.ownerEmployeeId()));
        if(q.role()!=null){
            sql.append("""
                     AND (c.role_name=? OR EXISTS(SELECT 1 FROM crm_store_contact_role z
                       WHERE z.tenant_id=c.tenant_id AND z.store_id=c.store_id AND z.contact_id=c.contact_id AND z.role_name=?))
                    """);
            args.add(q.role()); args.add(q.role());
        }
        if(q.keyword()!=null){
            String term="%"+q.keyword().replace("!","!!").replace("%","!%").replace("_","!_")+"%";
            sql.append(" AND (p.name LIKE ? ESCAPE '!' OR m.name LIKE ? ESCAPE '!')");
            args.add(term); args.add(term);
        }
        if(q.channel()!=null && !"WECOM".equals(q.channel())) {
            sql.append("NO_PHONE".equals(q.channel())?" AND NOT EXISTS":" AND EXISTS");
            sql.append("""
                    (SELECT 1 FROM crm_contact_method x WHERE x.tenant_id=c.tenant_id AND x.contact_id=c.contact_id
                      AND x.method_type=? AND x.status_code IN ('PENDING','VERIFIED'))
                    """);
            args.add("EMAIL".equals(q.channel())?"EMAIL":"PHONE");
        }
        if(q.ownershipState()!=null) {
            var time=new Timestamp(now);
            switch(q.ownershipState()) {
                case "PUBLIC" -> sql.append(" AND q.pool_type='PUBLIC'");
                case "PRIVATE_ACTIVE" -> {
                    sql.append(" AND (").append(StoreScopeSql.ACTIVE_PRIVATE).append(")");
                    args.addAll(List.of(time,time,time));
                }
                case "PRIVATE_EXPIRED" -> {
                    sql.append(" AND q.pool_type='PRIVATE' AND NOT (").append(StoreScopeSql.ACTIVE_PRIVATE).append(")");
                    args.addAll(List.of(time,time,time));
                }
                default -> {}
            }
        }
        eq(sql,args,"q.cooperation_status",q.cooperationStatus());
        if(Boolean.TRUE.equals(q.primaryOnly())) sql.append(" AND c.is_primary=1");
        return new Match(sql.toString(),args);
    }

    // Do not pass sensitive bindings to Spring's trace-logging value setter.
    private <T> List<T> query(String sql,List<Object> args,RowMapper<T> mapper) {
        return db.query(sql,ps->{for(int i=0;i<args.size();i++)ps.setObject(i+1,args.get(i));},mapper);
    }

    private List<Link> scan(Match filter,boolean all,List<Long> people,Link last,Masks base,Masks status,long now) {
        var args=new ArrayList<Object>();
        var sql=new StringBuilder();
        if(all)sql.append("SELECT c.contact_id,c.store_id,NULL");
        else {
            sql.append("""
                SELECT c.contact_id,c.store_id,CONCAT_WS(':',p.revision,c.revision,m.revision,q.revision,o.revision,
                  (SELECT COALESCE(SUM(x.revision),0) FROM crm_contact_method x
                    WHERE x.tenant_id=p.tenant_id AND x.contact_id=p.id AND x.method_type IN ('PHONE'
                """);
            sql.append(email?",'EMAIL')))":")))");
        }
        sql.append(",q.city_code,q.owner_employee_id,q.owner_employee_code,");
        if(all){
            sql.append(StoreScopeSql.OWNERSHIP_STATE);
            var time=new Timestamp(now);
            args.addAll(List.of(time,time,time));
        } else sql.append("'PRIVATE_ACTIVE'");
        sql.append(",c.is_primary,q.cooperation_status,c.role_name,EXISTS(SELECT 1 FROM crm_contact_method xp"
                + " WHERE xp.tenant_id=c.tenant_id AND xp.contact_id=c.contact_id AND xp.method_type='PHONE'"
                + " AND xp.status_code IN ('PENDING','VERIFIED'))");
        base.select(sql,args);
        status.select(sql,args);
        sql.append(filter.sql());
        args.addAll(filter.args());
        if(people!=null) {
            sql.append(" AND c.contact_id IN (").append(String.join(",",Collections.nCopies(people.size(),"?"))).append(")");
            args.addAll(people);
        }
        if(last!=null) {
            sql.append(" AND (c.contact_id<? OR (c.contact_id=? AND c.store_id<?))");
            args.addAll(List.of(last.person(),last.person(),last.shop()));
        }
        sql.append(" ORDER BY c.contact_id DESC,c.store_id DESC LIMIT ").append(BLOCK);
        return query(sql.toString(),args,(rs,n)->new Link(rs.getLong(1),rs.getLong(2),rs.getString(3),
                rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),
                rs.getBoolean(8),rs.getString(9),rs.getString(10),rs.getBoolean(11),
                base.get(rs,12),status.get(rs,12+base.width())));
    }

    private static void options(Rights r,Map<String,String> cities,Map<String,String> owners,String code,String id,String owner) {
        var city=code==null?null:r.view().nodes().get(code);
        if(city!=null)cities.put(city.code(),city.name());
        if(id!=null && owner!=null)owners.put(id,owner);
    }

    private static final List<String> PRIORITY=List.of("SELF","COLLEAGUE","UNLINKED","STALE","ENDED","NONE","RESTRICTED");
    private static class Count {
        int stores;
        String state="RESTRICTED";
        final List<Hit> hits=new ArrayList<>();
        void add(Hit hit) {
            stores++;
            if(PRIORITY.indexOf(hit.state())<PRIORITY.indexOf(state))state=hit.state();
        }
    }

    @Override @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Result read(Rights r,Query q,String detail,Window window,long now) {
        String tenant=r.person().access().tenantId();
        var projection=r.status()==null?null:wecom.directory(tenant,q.view(),now);
        String availability=r.status()==null?"RESTRICTED":projection==null?"NOT_CONNECTED":
                projection.batches().isEmpty()?"STALE":"READY";
        if(("WECOM".equals(q.channel()) || q.wecomStatus()!=null) && !"READY".equals(availability))
            throw new StateConflictException("企微状态不可用，请移除企微筛选");
        if("EMAIL".equals(q.channel()) && !email)throw new StateConflictException("邮箱查询未开启");
        var base=new Masks(r.view());
        var status=new Masks(r.status());
        Map<Long,Count> page=new LinkedHashMap<>();
        long upper=window.upper(),prev=0;
        long offset=DirectoryPaging.offset(q.page(),q.size());
        int total=0;
        Long next=null;
        boolean all="ALL".equals(q.view());
        MessageDigest hash=null;
        if(!all){
            try { hash=MessageDigest.getInstance("SHA-256"); }
            catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            hash.update((availability+email+roles).getBytes(StandardCharsets.UTF_8));
        }
        var cities=new TreeMap<String,String>();
        var owners=new TreeMap<String,String>();
        var roleSet=new TreeSet<String>();
        var visibleShopIds=new HashSet<Long>();
        var phonePeople=new HashSet<Long>();
        var wecomPeople=new HashSet<Long>();
        var cooperatedPeople=new HashSet<Long>();
        var primaryPeople=new HashSet<Long>();
        var personShopCounts=new HashMap<Long,Integer>();
        Stats fastStats=null;
        Link last=null;
        boolean first=window.revision()==null;
        var match=matching(r,q,detail,upper,now);
        List<Long> people=null;
        // WeCom status is projected from authorized live leases, so that filter must precede paging.
        if(all && detail==null && q.wecomStatus()==null && !"WECOM".equals(q.channel())){
            var agg=query("""
                    SELECT COUNT(DISTINCT c.contact_id),
                           COUNT(DISTINCT CASE WHEN EXISTS(SELECT 1 FROM crm_contact_method xp
                             WHERE xp.tenant_id=c.tenant_id AND xp.contact_id=c.contact_id
                               AND xp.method_type='PHONE' AND xp.status_code IN ('PENDING','VERIFIED'))
                             THEN c.contact_id END),
                           COUNT(DISTINCT c.store_id),
                           COUNT(DISTINCT CASE WHEN q.cooperation_status='COOPERATED' THEN c.contact_id END),
                           COUNT(DISTINCT CASE WHEN c.is_primary=1 THEN c.contact_id END)
                    """+match.sql(),match.args(),(rs,i)->new int[]{rs.getInt(1),rs.getInt(2),rs.getInt(3),rs.getInt(4),rs.getInt(5)}).getFirst();
            total=agg[0];
            int multi=total==0?0:query("SELECT COUNT(*) FROM (SELECT c.contact_id"+match.sql()
                    +" GROUP BY c.contact_id HAVING COUNT(DISTINCT c.store_id)>=2) ms",match.args(),(rs,i)->rs.getInt(1)).getFirst();
            fastStats=new Stats(total,agg[1],null,agg[2],agg[3],multi,agg[4]);
            query("SELECT DISTINCT q.city_code,q.owner_employee_id,q.owner_employee_code,c.role_name"+match.sql(),match.args(),(rs,i)->{
                options(r,cities,owners,rs.getString(1),rs.getString(2),rs.getString(3));
                String rn=rs.getString(4);
                if(rn!=null && !rn.isBlank())roleSet.add(rn.strip());
                return null;
            });
            if(roles && total>0){
                query("SELECT DISTINCT z.role_name"+match.sql().replaceFirst("WHERE ","JOIN crm_store_contact_role z ON z.tenant_id=c.tenant_id AND z.store_id=c.store_id AND z.contact_id=c.contact_id WHERE "),
                        match.args(),(rs,i)->{
                            String rn=rs.getString(1);
                            if(rn!=null && !rn.isBlank())roleSet.add(rn.strip());
                            return null;
                        });
            }
            var args=new ArrayList<>(match.args());
            if(!first)args.add(window.before());
            args.add(q.page()==null?q.size()+1:q.size());
            args.add(offset);
            people=query("SELECT DISTINCT c.contact_id"+match.sql()+(first?"":" AND c.contact_id<?")
                    +" ORDER BY c.contact_id DESC LIMIT ? OFFSET ?",args,(rs,i)->rs.getLong(1));
            if(people.size()>q.size()) {
                people=people.subList(0,q.size());
                next=people.getLast();
            }
        }
        do {
            if(people!=null && people.isEmpty())break;
            var batch=scan(match,all,people,last,base,status,now);
            if(batch.isEmpty())break;
            if(last==null && first)upper=detail==null?batch.getFirst().person():batch.getFirst().shop();
            if(projection!=null)projection.preload(batch.stream().filter(l->l.status()!=null).map(Link::person).distinct().toList());
            for(var link:batch) {
                String state=link.status()==null?"RESTRICTED":projection==null?"STALE":
                        projection.state(Long.toString(link.person()),Long.toString(link.shop()),link.base(),link.status());
                if(q.wecomStatus()!=null && !q.wecomStatus().equals(state)
                        || "WECOM".equals(q.channel()) && !"SELF".equals(state) && !"COLLEAGUE".equals(state))continue;
                if(hash!=null)hash.update((link.person()+"/"+link.shop()+"/"+link.revision()+"/"+state+";").getBytes(StandardCharsets.UTF_8));
                if(people==null){
                    if(detail==null){
                        options(r,cities,owners,link.city(),link.owner(),link.code());
                        if(link.roleName()!=null && !link.roleName().isBlank())roleSet.add(link.roleName().strip());
                        visibleShopIds.add(link.shop());
                        if(link.hasPhone())phonePeople.add(link.person());
                        if("SELF".equals(state)||"COLLEAGUE".equals(state))wecomPeople.add(link.person());
                        if("COOPERATED".equals(link.cooperation()))cooperatedPeople.add(link.person());
                        if(link.primary())primaryPeople.add(link.person());
                        personShopCounts.merge(link.person(),1,Integer::sum);
                    }
                    if(link.person()!=prev) {total++; prev=link.person();}
                    // Count every authorized match, but page distinct people, never store links.
                    if(q.page()!=null && (total<=offset || total>offset+q.size()))continue;
                }
                var hit=new Hit(link.person(),link.shop(),state,link.ownership());
                if(detail==null) {
                    if(!first && link.person()>=window.before())continue;
                    if(!page.containsKey(link.person()) && page.size()==q.size()){
                        if(next==null)next=page.keySet().stream().reduce((a,b)->b).orElseThrow();
                        continue;
                    }
                    var count=page.computeIfAbsent(link.person(),k->new Count());
                    count.add(hit);
                    if(count.hits.size()<3)count.hits.add(hit);
                } else {
                    var count=page.computeIfAbsent(link.person(),k->new Count());
                    count.add(hit);
                    if(!first && link.shop()>=window.before())continue;
                    if(count.hits.size()<q.size())count.hits.add(hit);
                    else next=count.hits.getLast().shop();
                }
            }
            if(batch.size()<BLOCK)break;
            last=batch.getLast();
        } while(true);
        var items=page.isEmpty()?List.<Person>of():expand(r,page,detail!=null);
        if(detail==null && roles) items.stream().flatMap(p->p.stores().stream()).flatMap(s->s.roles().stream())
                .filter(rn->rn!=null && !rn.isBlank()).forEach(rn->roleSet.add(rn.strip()));
        Stats stats=null;
        if(detail==null) {
            stats=fastStats!=null?fastStats:new Stats(
                    total,
                    phonePeople.size(),
                    "READY".equals(availability)?wecomPeople.size():null,
                    visibleShopIds.size(),
                    cooperatedPeople.size(),
                    (int)personShopCounts.values().stream().filter(cnt->cnt>=2).count(),
                    primaryPeople.size());
        }
        return new Result(items,total,upper,next,hash==null?"keyset":HexFormat.of().formatHex(hash.digest()),
                projection==null?Long.MAX_VALUE:projection.expiry(),projection==null?Set.of():projection.batches(),
                availability,email,cities.entrySet().stream().map(e->new Option(e.getKey(),e.getValue())).toList(),
                owners.entrySet().stream().map(e->new Option(e.getKey(),e.getValue())).toList(),
                List.copyOf(roleSet),stats);
    }
    @Override public void recheck(String tenant,Set<UUID> batches) {
        wecom.recheckDirectory(tenant,batches);
    }

    private record Summary(String name,Instant time) {}
    private List<Person> expand(Rights r,Map<Long,Count> page,boolean detail) {
        String tenant=r.person().access().tenantId();
        var args=new ArrayList<Object>();
        args.add(tenant);args.addAll(page.keySet());
        String ids="("+String.join(",",Collections.nCopies(page.size(),"?"))+")";
        var people=new HashMap<Long,Summary>();
        db.query("SELECT id,name,updated_at FROM crm_contact_person WHERE tenant_id=? AND id IN "+ids,
                (RowCallbackHandler)rs->people.put(rs.getLong(1),new Summary(rs.getString(2),rs.getTimestamp(3).toInstant())),
                args.toArray());
        var methods=new HashMap<Long,List<Method>>();
        db.query("""
                SELECT contact_id,method_type,status_code,
                   CASE WHEN method_type='PHONE' AND CHAR_LENGTH(method_value)>=7 THEN CONCAT('****',RIGHT(method_value,4))
                        WHEN method_type='EMAIL' AND LOCATE('@',method_value)>1 THEN CONCAT(LEFT(method_value,1),'***@***')
                        ELSE '****' END
                FROM crm_contact_method WHERE tenant_id=? AND contact_id IN
                """+ids+" AND status_code IN ('VERIFIED','PENDING') AND method_type IN ("+
                (email?"'PHONE','EMAIL'":"'PHONE'")+") ORDER BY status_code='VERIFIED' DESC,id",
                (RowCallbackHandler)rs->methods.computeIfAbsent(rs.getLong(1),k->new ArrayList<>())
                        .add(new Method(rs.getString(2),rs.getString(4),rs.getString(3))),args.toArray());
        var hits=page.values().stream().flatMap(c->c.hits.stream()).toList();
        if(hits.isEmpty())return List.of();
        var states=new HashMap<JdbcContactRoles.Key,Hit>();
        args.clear();args.add(tenant);
        hits.forEach(h->{args.add(h.shop());args.add(h.person());states.put(h.key(),h);});
        String pairs="("+String.join(",",Collections.nCopies(hits.size(),"(?,?)"))+")";
        var roleBatch=new JdbcContactRoles(db,tenant,hits.stream().map(Hit::key).toList());
        var changes=new HashMap<String,List<Change>>();
        if(detail)db.query("""
                SELECT store_id,operation,occurred_at FROM crm_contact_change
                WHERE tenant_id=? AND (store_id,contact_id) IN
                """+pairs+" ORDER BY occurred_at DESC,id DESC LIMIT 50",rs->{
            String op=rs.getString(2);
            if(Set.of("CREATE","UPDATE","LINK","ADD_METHOD","VERIFY_METHOD").contains(op))
                changes.computeIfAbsent(rs.getString(1),k->new ArrayList<>()).add(new Change(op,rs.getTimestamp(3).toInstant()));
        },args.toArray());
        var shops=new HashMap<Long,List<Shop>>();
        db.query("""
                SELECT c.contact_id,c.store_id,m.name,q.city_code,c.role_name,c.is_primary,q.owner_employee_code,
                       q.cooperation_status,q.last_visit_at
                FROM crm_store_contact c JOIN crm_store_master m ON m.tenant_id=c.tenant_id AND m.id=c.store_id
                JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                WHERE c.tenant_id=? AND (c.store_id,c.contact_id) IN
                """+pairs+" ORDER BY c.store_id DESC",rs->{
            String shop=rs.getString(2),person=rs.getString(1),role=rs.getString(5);
            var hit=states.get(new JdbcContactRoles.Key(shop,person));
            var projected=roleBatch.project(roles,shop,person,role);
            var city=rs.getString(4)==null?null:r.view().nodes().get(rs.getString(4));
            var lastVisit=rs.getTimestamp(9);
            shops.computeIfAbsent(rs.getLong(1),k->new ArrayList<>()).add(new Shop(shop,rs.getString(3),
                    city==null?null:city.name(),projected==null?List.of(role):projected.stream().map(v->v.name()).toList(),
                    rs.getBoolean(6),"PUBLIC".equals(hit.ownership())?null:rs.getString(7),hit.state(),
                    changes.getOrDefault(shop,List.of()),hit.ownership(),rs.getString(8),
                    lastVisit==null?null:lastVisit.toInstant()));
        },args.toArray());
        var result=new ArrayList<Person>();
        page.forEach((id,count)->{
            var data=people.get(id);
            var available=methods.getOrDefault(id,List.of());
            var channels=new LinkedHashSet<String>();
            available.forEach(m->channels.add(m.type()));
            if("SELF".equals(count.state)||"COLLEAGUE".equals(count.state))channels.add("WECOM");
            var phone=available.stream().filter(m->"PHONE".equals(m.type())).findFirst();
            result.add(new Person(id.toString(),data.name(),data.time(),List.copyOf(channels),
                    phone.map(Method::masked).orElse(null),phone.map(Method::status).orElse("NONE"),count.stores,
                    shops.get(id),count.state,detail?available:List.of()));
        });
        return List.copyOf(result);
    }
}
