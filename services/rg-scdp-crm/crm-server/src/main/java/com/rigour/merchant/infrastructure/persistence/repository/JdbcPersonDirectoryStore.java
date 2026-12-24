package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.PersonDirectory.*;
import com.rigour.merchant.application.port.out.PersonDirectoryStore;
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
    private record Link(long person,long shop,String revision,String city,String owner,String code,StoreScope base,StoreScope status) {}
    private record Hit(long person,long shop,String state) {
        JdbcContactRoles.Key key(){return new JdbcContactRoles.Key(Long.toString(shop),Long.toString(person));}
    }

    private static void eq(StringBuilder sql,List<Object> args,String field,Object value) {
        if(value!=null){sql.append(" AND ").append(field).append("=?"); args.add(value);}
    }

    private List<Link> scan(Rights r,Query q,String detail,long upper,Link last,Masks base,Masks status,long now) {
        var args=new ArrayList<Object>();
        var sql=new StringBuilder("""
                SELECT c.contact_id,c.store_id,CONCAT_WS(':',p.revision,c.revision,m.revision,q.revision,o.revision,
                  (SELECT COALESCE(SUM(x.revision),0) FROM crm_contact_method x
                    WHERE x.tenant_id=p.tenant_id AND x.contact_id=p.id AND x.method_type IN ('PHONE'
                """);
        sql.append(email?",'EMAIL')))":")))");
        sql.append(",q.city_code,q.owner_employee_id,q.owner_employee_code");
        base.select(sql,args);
        status.select(sql,args);
        sql.append("""
                 FROM crm_store_contact c
                 JOIN crm_contact_person p ON p.tenant_id=c.tenant_id AND p.id=c.contact_id
                 JOIN crm_store_master m ON m.tenant_id=c.tenant_id AND m.id=c.store_id
                 JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                 JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.store_id=q.store_id
                   AND o.id=q.current_ownership_id AND o.owner_employee_id=q.owner_employee_id
                 WHERE c.tenant_id=? AND c.status_code='ACTIVE' AND m.record_status='ACTIVE'
                   AND q.record_status='ACTIVE' AND q.pool_type='PRIVATE' AND q.admin_area_version=?
                   AND m.admin_area_version=q.admin_area_version AND m.admin_area_code=q.admin_area_code
                   AND o.ended_at IS NULL AND o.hold_reason IS NULL AND o.started_at<=? AND o.deadline_at>? AND q.deadline_at>?
                """);
        var time=new Timestamp(now);
        args.addAll(List.of(r.person().access().tenantId(),r.person().catalog().version(),time,time,time));
        for(var scope:List.of(r.person(),r.view())) {
            var predicate=StoreScopeSql.compile(scope);
            sql.append(" AND (").append(predicate.sql()).append(")");
            args.addAll(predicate.args());
        }
        if("MINE".equals(q.view()))eq(sql,args,"q.owner_employee_id",Long.valueOf(r.view().access().employeeId()));
        if(detail!=null)eq(sql,args,"c.contact_id",Long.valueOf(detail));
        sql.append(detail==null?" AND c.contact_id<=?":" AND c.store_id<=?");
        args.add(upper);
        if(last!=null) {
            sql.append(" AND (c.contact_id<? OR (c.contact_id=? AND c.store_id<?))");
            args.addAll(List.of(last.person(),last.person(),last.shop()));
        }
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
        sql.append(" ORDER BY c.contact_id DESC,c.store_id DESC LIMIT ").append(BLOCK);
        // Do not pass sensitive bindings to Spring's trace-logging value setter.
        return db.query(sql.toString(),ps->{for(int i=0;i<args.size();i++)ps.setObject(i+1,args.get(i));},
                (rs,n)->new Link(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),base.get(rs,7),
                        status.get(rs,7+r.view().access().grants().size())));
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
        int total=0;
        Long next=null;
        MessageDigest hash;
        try { hash=MessageDigest.getInstance("SHA-256"); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        hash.update((availability+email+roles).getBytes(StandardCharsets.UTF_8));
        var cities=new TreeMap<String,String>();
        var owners=new TreeMap<String,String>();
        Link last=null;
        boolean first=window.revision()==null;
        do {
            var batch=scan(r,q,detail,upper,last,base,status,now);
            if(batch.isEmpty())break;
            if(last==null && first)upper=detail==null?batch.getFirst().person():batch.getFirst().shop();
            if(projection!=null)projection.preload(batch.stream().filter(l->l.status()!=null).map(Link::person).distinct().toList());
            for(var link:batch) {
                String state=link.status()==null?"RESTRICTED":projection==null?"STALE":
                        projection.state(Long.toString(link.person()),Long.toString(link.shop()),link.base(),link.status());
                if(q.wecomStatus()!=null && !q.wecomStatus().equals(state)
                        || "WECOM".equals(q.channel()) && !"SELF".equals(state) && !"COLLEAGUE".equals(state))continue;
                hash.update((link.person()+"/"+link.shop()+"/"+link.revision()+"/"+state+";").getBytes(StandardCharsets.UTF_8));
                if(detail==null) {
                    var city=link.city()==null?null:r.view().nodes().get(link.city());
                    if(city!=null)cities.put(city.code(),city.name());
                    if(link.code()!=null)owners.put(link.owner(),link.code());
                }
                if(link.person()!=prev) {total++; prev=link.person();}
                var hit=new Hit(link.person(),link.shop(),state);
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
        return new Result(items,total,upper,next,HexFormat.of().formatHex(hash.digest()),
                projection==null?Long.MAX_VALUE:projection.expiry(),projection==null?Set.of():projection.batches(),
                availability,email,cities.entrySet().stream().map(e->new Option(e.getKey(),e.getValue())).toList(),
                owners.entrySet().stream().map(e->new Option(e.getKey(),e.getValue())).toList());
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
        var states=new HashMap<JdbcContactRoles.Key,String>();
        args.clear();args.add(tenant);
        hits.forEach(h->{args.add(h.shop());args.add(h.person());states.put(h.key(),h.state());});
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
                SELECT c.contact_id,c.store_id,m.name,q.city_code,c.role_name,c.is_primary,q.owner_employee_code
                FROM crm_store_contact c JOIN crm_store_master m ON m.tenant_id=c.tenant_id AND m.id=c.store_id
                JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                WHERE c.tenant_id=? AND (c.store_id,c.contact_id) IN
                """+pairs+" ORDER BY c.store_id DESC",rs->{
            String shop=rs.getString(2),person=rs.getString(1),role=rs.getString(5);
            var projected=roleBatch.project(roles,shop,person,role);
            var city=rs.getString(4)==null?null:r.view().nodes().get(rs.getString(4));
            shops.computeIfAbsent(rs.getLong(1),k->new ArrayList<>()).add(new Shop(shop,rs.getString(3),
                    city==null?null:city.name(),projected==null?List.of(role):projected.stream().map(v->v.name()).toList(),
                    rs.getBoolean(6),rs.getString(7),states.get(new JdbcContactRoles.Key(shop,person)),
                    changes.getOrDefault(shop,List.of())));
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
