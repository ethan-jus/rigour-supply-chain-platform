package com.rigour.merchant.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.api.v1.model.WecomModels.*;
import com.rigour.merchant.api.v1.model.StoreContactModels;
import com.rigour.merchant.application.port.out.WecomStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.time.WorkbenchHistory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcWecomStore implements WecomStore {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.rigour.shared.cache.QueryCache queryCache=com.rigour.shared.cache.QueryCache.disabled();
    @org.springframework.beans.factory.annotation.Value("${crm.contact-roles.read-enabled:false}")
    private boolean readRoles;
    private final JdbcTemplate jdbc; private final JdbcStoreContactStore contacts;
    private final ObjectMapper json=new ObjectMapper();
    public JdbcWecomStore(JdbcTemplate jdbc,JdbcStoreContactStore contacts){this.jdbc=jdbc;this.contacts=contacts;}
    private static final String BASE=" FROM crm_wecom_identity i WHERE i.tenant_id=? AND EXISTS (SELECT 1 FROM crm_wecom_relation r WHERE r.tenant_id=i.tenant_id AND r.identity_id=i.id AND r.active=1";
    static final String LINKED=" EXISTS (SELECT 1 FROM crm_store_contact c WHERE c.tenant_id=i.tenant_id AND c.contact_id=i.contact_id AND c.status_code='ACTIVE')";
    private record Filter(String sql,List<Object> args,boolean official) {}
    private Filter filter(StoreScope s,boolean mine){
        return filter(s,mine,null);
    }
    private Filter filter(StoreScope s,boolean mine,Period period){
        var args=new ArrayList<Object>();args.add(s.access().tenantId());if(mine)args.add(s.access().employeeId());
        // Keep date and owner on the same active relation. Historical imports count by
        // their actual add time. The independent acquisition flag never changes here.
        String sql=BASE+(mine?" AND r.employee_id=?":"");
        var directory=mine?WecomDirectory.head(jdbc,s.access().tenantId(),false):null;
        if(directory!=null){
            boolean mapped=Arrays.stream(directory.accounts()).anyMatch(a->a.enabled()
                    && Objects.equals(a.employee(),s.access().employeeId()) && Objects.equals(a.code(),s.access().employeeCode()));
            sql+=mapped?" AND r.source_type='DIRECTORY_SALES' AND r.scope_key=?":" AND 1=0";
            if(mapped)args.add(JdbcWecomDeltaStore.hash("directory/"+directory.company()));
        }
        if(period!=null){
            sql+=" AND r.added_at>=? AND r.added_at<?";
            args.add(Timestamp.from(period.start()));
            args.add(Timestamp.from(period.until()));
        }
        return new Filter(sql+")",args,directory!=null);
    }
    private long count(Filter f,String extra,Object... more){
        var args=new ArrayList<>(f.args());Collections.addAll(args,more);
        String identity=f.official()?"i.id":"COALESCE(i.contact_id,i.id)";
        return jdbc.queryForObject("SELECT COUNT(DISTINCT "+identity+")"+f.sql()+extra,Long.class,args.toArray());
    }
    @Override @Transactional(readOnly=true) public StoreSummary storeSummary(StoreScope s,String store){
        var people=contacts.list(s,store).stream().filter(p->"ACTIVE".equals(p.status())).toList();
        boolean connected=!contacts.redacted(s) && jdbc.queryForObject("SELECT COUNT(*) FROM crm_wecom_sync WHERE tenant_id=?",Long.class,s.access().tenantId())>0;
        return new StoreSummary(people.size(),people.stream().filter(p->p.methods().stream().anyMatch(m->"PHONE".equals(m.type())&&!"INVALID".equals(m.status()))).count(),connected?people.stream().filter(p->!p.wecomRelations().isEmpty()).count():null,connected?"PARTIAL":"NOT_CONNECTED");
    }
    @Override @Transactional(readOnly=true) public Summary summary(StoreScope s,boolean mine,Instant from,Instant now){
        return summary(s,mine,from,now,null);
    }
    @Override @Transactional(readOnly=true) public Summary summary(StoreScope s,boolean mine,Instant from,Instant now,Period period){
        var args=new ArrayList<Object>();args.add(s.access().tenantId());if(mine)args.add(s.access().employeeId());
        var times=jdbc.query("SELECT MIN(observed_at) observed_at FROM crm_wecom_sync WHERE tenant_id=?"+(mine?" AND employee_id=?":""), (r,n)->r.getTimestamp(1),args.toArray());
        var time=times.isEmpty()?null:times.getFirst();
        if(time==null) {
            boolean tenantSnapshot=mine && Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM crm_wecom_sync WHERE tenant_id=?)",
                    Boolean.class,s.access().tenantId()));
            return new Summary("NOT_CONNECTED",null,null,null,null,null,null,tenantSnapshot);
        }
        var f=filter(s,mine);long active=count(f,"");long linked=count(f," AND "+LINKED);
        var access=StoreScopeSql.compile(s);var coverageArgs=new ArrayList<Object>();coverageArgs.add(s.access().tenantId());coverageArgs.add(s.catalog().version());coverageArgs.addAll(access.args());
        if(mine){coverageArgs.add(s.access().employeeId());coverageArgs.add(s.access().employeeId());}
        long covered=jdbc.queryForObject("SELECT COUNT(DISTINCT q.store_id) FROM crm_store_summary q JOIN crm_store_contact c ON c.tenant_id=q.tenant_id AND c.store_id=q.store_id WHERE q.tenant_id=? AND q.admin_area_version=? AND q.record_status='ACTIVE' AND c.status_code='ACTIVE' AND ("+access.sql()+")"+(mine?" AND q.pool_type='PRIVATE' AND q.owner_employee_id=?":"")+" AND EXISTS (SELECT 1 FROM crm_wecom_identity i JOIN crm_wecom_relation r ON r.tenant_id=i.tenant_id AND r.identity_id=i.id WHERE i.tenant_id=c.tenant_id AND i.contact_id=c.contact_id AND r.active=1"+(mine?" AND r.employee_id=?":"")+")",Long.class,coverageArgs.toArray());
        var newArgs=new ArrayList<Object>();newArgs.add(s.access().tenantId());newArgs.add(Timestamp.from(from));newArgs.add(Timestamp.from(now));if(mine)newArgs.add(s.access().employeeId());
        long newly=jdbc.queryForObject("SELECT COUNT(DISTINCT COALESCE(i.contact_id,i.id)) FROM crm_wecom_identity i WHERE i.tenant_id=? AND EXISTS (SELECT 1 FROM crm_wecom_relation n WHERE n.tenant_id=i.tenant_id AND n.identity_id=i.id AND n.acquisition=1 AND n.added_at>=? AND n.added_at<?"+(mine?" AND n.employee_id=?":"")+")",Long.class,newArgs.toArray());
        Long added=period==null?null:count(filter(s,mine,period),"");
        return new Summary(!time.toInstant().isAfter(now.minusSeconds(f.official()?WecomDirectory.TTL:86400))?"STALE":mine?"READY":"PARTIAL",
                time.toInstant(),active,linked,active-linked,covered,newly,true,added,
                period==null?null:period.from(),period==null?null:period.to());
    }
    @Override @Transactional(readOnly=true) public Page list(StoreScope s,boolean mine,boolean pending,String cursor,int size){
        return list(s,mine,new Search(pending?"PENDING":"ALL","",null),cursor,size);
    }
    @Override @Transactional(readOnly=true) public Page list(StoreScope s,boolean mine,Search search,String cursor,int size){
        var added="ADDED".equals(search.filter())?search.period():null;
        var f=filter(s,mine,added);
        String where=switch(search.filter()){
            case "PENDING" -> " AND NOT "+LINKED;
            case "LINKED" -> " AND "+LINKED;
            default -> "";
        };
        boolean redact=contacts.redacted(s);
        if(!search.keyword().isBlank()){
            if(redact)throw new AuthorizationDeniedException("wecom-contact-search");
            where+=" AND LOCATE(LOWER(?),LOWER(COALESCE((SELECT p.name FROM crm_contact_person p"
                    +" WHERE p.tenant_id=i.tenant_id AND p.id=i.contact_id),i.display_name)))>0";
            f.args().add(search.keyword());
        }
        long total=redact?jdbc.queryForObject("SELECT COUNT(*)"+f.sql()+where,Long.class,f.args().toArray()):count(f,where);var args=new ArrayList<>(f.args());
        String having="";if(cursor!=null&&!cursor.isBlank()){having=" HAVING MIN(i.id)<CAST(? AS SIGNED)";args.add(cursor);}args.add(size+1);
        var ids=jdbc.queryForList("SELECT MIN(i.id)"+f.sql()+where+" GROUP BY "+(redact || f.official()?"i.id":"COALESCE(i.contact_id,i.id)")+" "+having+" ORDER BY MIN(i.id) DESC LIMIT ?",String.class,args.toArray());
        boolean more=ids.size()>size;if(more)ids=ids.subList(0,size);
        var items=ids.stream().map(id->person(s,id,mine,redact)).toList();var batch = new JdbcContactRoles(jdbc, s.access().tenantId(), items.stream().flatMap(person ->
                person.stores().stream().map(store -> new JdbcContactRoles.Key(store.id(), person.contactId()))).toList());
        var result = items.stream().map(person -> new Person(person.id(),person.contactId(),person.name(),person.linked(),
                person.stores().stream().map(store -> new Store(store.id(),store.name(),store.role(),
                        batch.project(readRoles,store.id(),person.contactId(),store.role()))).toList(),person.relations(),
                search.period()==null?null:person.relations().stream().map(StoreContactModels.WecomRelation::addedAt)
                        .filter(date->added==null || !date.isBefore(added.start()) && date.isBefore(added.until()))
                        .max(Instant::compareTo).map(date->date.atZone(WorkbenchHistory.ZONE).toLocalDate()).orElse(null))).toList();
        return new Page(total,result,more?ids.getLast():null);
    }
    @Override @Transactional(readOnly=true)
    public Page project(StoreScope s,Search search,com.rigour.merchant.api.v1.model.WecomCustomer.Page page) {
        if(!page.directory() || page.total()==null || !"READY".equals(page.dataStatus()))
            throw new StateConflictException("企微目录待同步，请稍后刷新");
        String tenant=s.access().tenantId();
        var head=WecomDirectory.head(jdbc,tenant,false);
        if(head==null || !Objects.equals(page.lastSuccessAt(),head.generation()*1000)
                || head.generation()+WecomDirectory.TTL<=Instant.now().getEpochSecond())
            throw new StateConflictException("企微目录已更新，请刷新");
        var out=new ArrayList<Person>();
        var seen=new HashSet<String>();
        var source=JdbcWecomDeltaStore.hash("directory/"+head.company());
        for(var row:page.items()){
            var match=row.visibleFollowSummary().stream()
                    .filter(f->f.mine() && "DIRECTORY_SALES".equals(f.state()) && f.endedAt()==null)
                    .filter(f->!"ADDED".equals(search.filter()) || f.addedAt()>=search.period().start().toEpochMilli()
                            && f.addedAt()<search.period().until().toEpochMilli())
                    .max(Comparator.comparingLong(com.rigour.merchant.api.v1.model.WecomCustomer.Interval::addedAt))
                    .orElseThrow(()->new StateConflictException("企微关系已更新，请刷新"));
            var added=Instant.ofEpochMilli(match.addedAt());
            if(!seen.add(row.identityId()) || !Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM crm_wecom_relation WHERE tenant_id=? AND employee_id=?
                        AND scope_key=? AND identity_id=? AND added_at=? AND active=1 AND source_type='DIRECTORY_SALES')
                    """,Boolean.class,tenant,s.access().employeeId(),source,row.identityId(),Timestamp.from(added))))
                throw new StateConflictException("企微关系已变化，请重新查询");
            var person=person(s,row.identityId(),true,true);
            if(("LINKED".equals(search.filter()) && !person.linked()) || ("PENDING".equals(search.filter()) && person.linked()))
                throw new StateConflictException("关联状态已更新，请刷新");
            var official=new Official(match.employeeName(),match.team(),added,match.addWay(),match.remarkSummary(),
                    match.tags(),"ACTIVE",DirectoryImport.directoryAvatar(row.profile().avatarUrl()));
            out.add(new Person(row.identityId(),person.contactId(),row.profile().nickname(),person.linked(),
                    person.stores(),List.of(),added.atZone(WorkbenchHistory.ZONE).toLocalDate(),official));
        }
        return new Page(page.total(),List.copyOf(out),page.nextCursor());
    }
    private Person person(StoreScope s,String id,boolean mine,boolean redact){
        return jdbc.queryForObject("SELECT i.id,i.contact_id,COALESCE(p.name,i.display_name) name,"+LINKED+" linked FROM crm_wecom_identity i LEFT JOIN crm_contact_person p ON p.tenant_id=i.tenant_id AND p.id=i.contact_id WHERE i.tenant_id=? AND i.id=?",(r,n)->{
            String contact=r.getString("contact_id");
            var visible=contact==null?List.<Store>of():stores(s,contact,mine);
            boolean hide=redact && visible.isEmpty();
            return new Person(id,hide?null:contact,hide?"企微客户":r.getString("name"),r.getBoolean("linked"),
                    visible,redact?List.of():relations(s,id,contact,mine));
        },s.access().tenantId(),id);
    }
    private List<Store> stores(StoreScope s,String contact,boolean mine){
        var access=StoreScopeSql.compile(s);var args=new ArrayList<Object>();args.add(s.access().tenantId());args.add(contact);args.add(s.catalog().version());args.addAll(access.args());if(mine)args.add(s.access().employeeId());
        return jdbc.query("SELECT q.store_id,m.name,c.role_name FROM crm_store_contact c JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id JOIN crm_store_master m ON m.tenant_id=q.tenant_id AND m.id=q.store_id WHERE c.tenant_id=? AND c.contact_id=? AND c.status_code='ACTIVE' AND q.record_status='ACTIVE' AND q.admin_area_version=? AND ("+access.sql()+")"+(mine?" AND q.pool_type='PRIVATE' AND q.owner_employee_id=?":"")+" ORDER BY m.name,q.store_id",(r,n)->new Store(r.getString(1),r.getString(2),r.getString(3)),args.toArray());
    }
    private List<StoreContactModels.WecomRelation> relations(StoreScope s,String id,String contact,boolean mine){
        var args=new ArrayList<Object>();args.add(s.access().tenantId());args.add(contact==null?id:contact);if(mine)args.add(s.access().employeeId());
        return jdbc.query("SELECT DISTINCT r.employee_id,r.employee_name,r.added_at FROM crm_wecom_identity i JOIN crm_wecom_relation r ON r.tenant_id=i.tenant_id AND r.identity_id=i.id WHERE i.tenant_id=? AND "+(contact==null?"i.id=?":"i.contact_id=?")+" AND r.active=1"+(mine?" AND r.employee_id=?":"")+" ORDER BY r.added_at",(r,n)->new StoreContactModels.WecomRelation(r.getString(1),r.getString(2),"ACTIVE",r.getTimestamp(3).toInstant()),args.toArray());
    }
    @Override @Transactional public void accept(Snapshot c,Instant now){
        String scope=hash(c.identityScope()),body=hash(json.writeValueAsString(c));
        jdbc.update("INSERT IGNORE INTO crm_wecom_sync(tenant_id,scope_key,employee_id,sequence_no,observed_at,payload_hash,coverage_from) VALUES(?,?,?,0,?,?,?)",c.tenantId(),scope,c.employeeId(),Timestamp.from(c.observedAt()),body,Timestamp.from(c.observedAt()));
        var sync=jdbc.queryForObject("SELECT sequence_no,observed_at,payload_hash FROM crm_wecom_sync WHERE tenant_id=? AND scope_key=? AND employee_id=? FOR UPDATE",(r,n)->new Sync(r.getLong(1),r.getTimestamp(2).toInstant(),r.getString(3)),c.tenantId(),scope,c.employeeId());
        long sequence=sync.sequence();
        if(c.sequence()<sequence)return;
        if(c.sequence()==sequence){if(!body.equals(sync.hash()))throw new StateConflictException("相同同步版本内容不一致");return;}
        if(sequence>0&&c.observedAt().isBefore(sync.observedAt()))throw new StateConflictException("同步时间不能倒退");
        jdbc.update("UPDATE crm_wecom_relation SET active=0,observed_at=? WHERE tenant_id=? AND scope_key=? AND employee_id=? AND active=1",Timestamp.from(c.observedAt()),c.tenantId(),scope,c.employeeId());
        for(var f:c.customers().stream().sorted(Comparator.comparing(CustomerFact::externalUserId)).toList()){
            String identityKey=hash(json.writeValueAsString(List.of(c.identityScope(),f.externalUserId())));
            jdbc.update("INSERT IGNORE INTO crm_wecom_identity(id,tenant_id,identity_key,display_name,created_at) VALUES(?,?,?,?,?)",IdWorker.getId(),c.tenantId(),identityKey,f.name(),Timestamp.from(now));
            String identity=jdbc.queryForObject("SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND identity_key=? FOR UPDATE",String.class,c.tenantId(),identityKey);
            boolean prior=jdbc.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE tenant_id=? AND identity_id=? AND employee_id=?",Long.class,c.tenantId(),identity,c.employeeId())>0;
            jdbc.update("UPDATE crm_wecom_identity SET display_name=? WHERE tenant_id=? AND id=?",f.name(),c.tenantId(),identity);
            jdbc.update("INSERT INTO crm_wecom_relation(tenant_id,identity_id,scope_key,employee_id,employee_name,added_at,active,acquisition,observed_at) VALUES(?,?,?,?,?,?,1,?,?) ON DUPLICATE KEY UPDATE active=1,employee_name=VALUES(employee_name),observed_at=VALUES(observed_at)",c.tenantId(),identity,scope,c.employeeId(),c.employeeName(),Timestamp.from(f.addedAt()),sequence>0&&!prior&&"NEW".equals(f.origin()),Timestamp.from(c.observedAt()));
        }
        jdbc.update("UPDATE crm_wecom_sync SET sequence_no=?,observed_at=?,payload_hash=? WHERE tenant_id=? AND scope_key=? AND employee_id=?",c.sequence(),Timestamp.from(c.observedAt()),body,c.tenantId(),scope,c.employeeId());
        queryCache.changed(c.tenantId());
    }
    private record Sync(long sequence,Instant observedAt,String hash) {}
    private static String hash(String v){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
}
