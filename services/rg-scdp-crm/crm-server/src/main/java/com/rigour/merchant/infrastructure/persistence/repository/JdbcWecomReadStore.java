package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomRead.*;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.merchant.api.v1.model.WecomStatus.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.application.port.out.WecomReadStore;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcWecomReadStore implements WecomReadStore {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final JdbcTemplate db;
    private final JdbcWecomDeltaStore delta;
    private final Environment env;
    private final boolean redact;
    private final Set<String> enabled,profile,notes,copy;

    public JdbcWecomReadStore(JdbcTemplate db,JdbcWecomDeltaStore delta,Environment env,
            @Value("${crm.wecom.relation-redaction-enabled:false}") boolean redact,
            @Value("${crm.wecom.read-scopes:}") Set<String> enabled,
            @Value("${crm.wecom.profile-scopes:}") Set<String> profile,
            @Value("${crm.wecom.notes-scopes:}") Set<String> notes,
            @Value("${crm.wecom.copy-scopes:}") Set<String> copy){
        this.db=db;this.delta=delta;this.env=env;this.redact=redact;
        this.enabled=enabled;this.profile=profile;this.notes=notes;this.copy=copy;
    }
    Set<String> customerScopes(String tenant) {
        if(!redact) return Set.of();
        return enabled.stream().filter(profile::contains).filter(d->d.startsWith(tenant+"/"))
                .map(d->d.substring(tenant.length()+1)).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    Set<String> reachScopes(String tenant) {
        if (!redact) return Set.of();
        return enabled.stream().filter(d -> d.startsWith(tenant + "/"))
                .map(d -> d.substring(tenant.length()+1)).collect(java.util.stream.Collectors.toSet());
    }
    boolean allowCopy(Lease lease) { return copy.contains(lease.domain()); }

    private static void require(boolean ok){
        if(!ok)throw new StateConflictException("企微授权已失效，请刷新");
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void renew(Batch b){
        String t=b.tenant(),scope=b.scope(),digest=hash(b);
        require(redact && enabled.contains(b.domain()) && db.queryForList("""
                SELECT generation FROM crm_wecom_fence WHERE tenant_id=? AND scope_key=?
                AND generation=? AND paused=0 FOR UPDATE
                """,t,scope,b.generation()).size()==1);
        var versions=db.queryForList("""
                SELECT sequence_no,digest,expires_ms FROM crm_wecom_read_head WHERE tenant_id=? AND scope_key=? FOR UPDATE
                """,t,scope);
        require(b.expires()>System.currentTimeMillis());
        if(!versions.isEmpty()){
            var last=versions.getFirst();
            long prior=((Number)last.get("sequence_no")).longValue();
            if(prior==b.sequence()){
                require(digest.equals(last.get("digest")) && ((Number)last.get("expires_ms")).longValue()==b.expires());
                return;
            }
            require(prior<b.sequence());
        }
        var bindings=new HashMap<String,Long>();
        db.query("""
                SELECT employee_key,binding_revision FROM crm_wecom_grant WHERE tenant_id=? AND scope_key=?
                AND generation=? FOR SHARE
                """,rs->{bindings.put(rs.getString(1),rs.getLong(2));},t,scope,b.generation());
        db.update("""
                INSERT INTO crm_wecom_read_floor VALUES(?,?,UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE cutover_at=cutover_at
                """,t,scope);
        db.update("""
                INSERT INTO crm_wecom_read_head VALUES(?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE generation=VALUES(generation),
                sequence_no=VALUES(sequence_no),batch_id=VALUES(batch_id),digest=VALUES(digest),
                identity_scope=VALUES(identity_scope),expires_ms=VALUES(expires_ms),verified_ms=VALUES(verified_ms),complete=VALUES(complete)
                """,t,scope,b.generation(),b.sequence(),b.id().toString(),digest,b.identityScope(),b.expires(),b.observed(),b.complete());
        db.update("DELETE FROM crm_wecom_read_employee WHERE tenant_id=? AND scope_key=?",t,scope);
        for(var part:b.parts()){
            var args=new ArrayList<Object[]>();
            for(var e:part.rows()){
                require(bindings.getOrDefault(JdbcWecomDeltaStore.hash(e.id()),e.binding())==e.binding());
                args.add(new Object[]{t,scope,e.id(),e.binding(),JSON.writeValueAsString(e)});
            }
            db.batchUpdate("INSERT INTO crm_wecom_read_employee VALUES(?,?,?,?,?)",args);
        }
        require(b.expires()>System.currentTimeMillis());
    }

    record Lease(String tenant,String scope,String identityScope,UUID batch,long expires,boolean complete,
                         Map<String,Employee> staff){
        String domain(){return tenant+"/"+scope;}
        boolean fresh(long now){
            return complete && !staff.isEmpty() && staff.values().stream().allMatch(e->e.baseline()
                    && e.lastFull()>now-86400000 && !e.pending() && !e.pendingDelete() && !e.unresolved()
                    && e.high()==e.watermark() && e.uncertain().isEmpty());
        }
    }
    private Map<String,Lease> leases(String tenant,long now){
        return leases(tenant,now,true);
    }
    Map<String,Lease> leases(String tenant,long now,boolean lock){
        var leases=new LinkedHashMap<String,Lease>();
        if(lock) db.query("""
                SELECT f.scope_key FROM crm_wecom_fence f WHERE f.tenant_id=? AND f.paused=0 ORDER BY f.scope_key FOR SHARE
                """,rs->{},tenant);
        db.query("""
                SELECT h.scope_key,h.identity_scope,h.batch_id,h.expires_ms,h.complete,e.evidence,e.employee_id,e.binding_revision
                FROM crm_wecom_fence f JOIN crm_wecom_read_head h USING(tenant_id,scope_key,generation)
                JOIN crm_wecom_read_employee e USING(tenant_id,scope_key)
                WHERE f.tenant_id=? AND f.paused=0 AND h.expires_ms>? ORDER BY h.scope_key,e.employee_id
                """+(lock?" FOR SHARE":""),rs->{
                    String key=rs.getString(1);
                    if(!enabled.contains(tenant+"/"+key))return;
                    var lease=leases.get(key);
                    if(lease==null){
                        lease=new Lease(tenant,key,rs.getString(2),UUID.fromString(rs.getString(3)),rs.getLong(4),
                                rs.getBoolean(5),new HashMap<>());
                        leases.put(key,lease);
                    }
                    var employee=JSON.readValue(rs.getString(6),Employee.class);
                    if(!lock) require(employee.id().equals(rs.getString(7)) && employee.binding()==rs.getLong(8));
                    lease.staff().put(employee.id(),employee);
                },tenant,now);
        return leases;
    }
    // Keep owner and geography on the same grant, even when an action has multiple grants.
    StoreScope restrict(StoreScope s,String store,boolean own){
        return restrict(s,store,own,false);
    }
    StoreScope restrict(StoreScope s,String store,boolean own,boolean allowPublic){
        var a=s.access();
        var cols=new StringJoiner(",");
        var params=new ArrayList<Object>();
        if(a.grants().isEmpty())return null;
        for(var g:a.grants()){
            var predicate=StoreScopeSql.compile(s,List.of(g));
            cols.add("("+predicate.sql()+")");
            params.addAll(predicate.args());
        }
        params.addAll(List.of(a.tenantId(),store,s.catalog().version()));
        if(own)params.add(a.employeeId());
        var grants=new ArrayList<StoreAccessView.Grant>();
        db.query("SELECT "+cols+"""
                 FROM crm_store_summary q WHERE q.tenant_id=? AND q.store_id=?
                AND q.admin_area_version=? AND q.record_status='ACTIVE'
                """+(allowPublic?"":" AND q.pool_type='PRIVATE'")+(own?" AND q.owner_employee_id=?":"")+" FOR SHARE",rs->{
                    for(int i=0;i<a.grants().size();i++)if(rs.getBoolean(i+1))grants.add(a.grants().get(i));
                },params.toArray());
        if(grants.isEmpty())return null;
        var limited=new StoreAccessView(a.tenantId(),a.userId(),a.action(),a.version(),a.employeeId(),a.employeeCode(),
                a.employeeName(),a.departmentId(),a.permissions(),grants,a.personalLimitEnabled(),a.personalAreas());
        return new StoreScope(limited,s.catalog(),s.departmentMembers());
    }
    static boolean nationwide(StoreScope s){
        return !s.access().personalLimitEnabled() && s.access().grants().stream().anyMatch(g->g.national() && "ALL".equals(g.ownerScope()));
    }
    static boolean managed(StoreScope s,Employee e){
        if(s==null || e==null)return false;
        if(Objects.equals(s.access().employeeId(),e.id()))return true;
        return s.access().grants().stream().anyMatch(g->"ALL".equals(g.ownerScope()) && g.national()
                || "DEPARTMENT".equals(g.ownerScope()) && e.code()!=null && g.departmentIds().stream().anyMatch(id->
                s.departmentMembers().getOrDefault(id+":"+g.descendants(),List.of()).contains(e.code())));
    }
    record Fact(String identity,String key,String external,String nickname,String avatar,String identityScope,
                        String employee,String name,String auth,long binding,boolean active,long added,long observed,
                        String source,String end,String version,byte[] ciphertext,String scope){}
    private Map<String,List<Fact>> facts(String t,Query q,boolean withNotes){
        return facts(t,q,withNotes,true);
    }
    Map<String,List<Fact>> facts(String t,Query q,boolean withNotes,boolean lock){
        boolean people=!q.contacts().isEmpty();
        var args=new ArrayList<Object>();args.add(t);
        String source;
        if(people){
            source="c.contact_id FROM crm_store_contact c LEFT JOIN crm_wecom_identity i ON i.tenant_id=c.tenant_id AND i.contact_id=c.contact_id";
            args.add(q.storeId());
        }else{
            source="i.id FROM crm_wecom_identity i";
            if(q.storeId()!=null)args.add(q.storeId());
        }
        var ids=people?q.contacts():q.identities();
        args.addAll(ids);
        var found=new LinkedHashMap<String,List<Fact>>();
        db.query("""
                SELECT i.id,i.identity_key,i.external_userid,i.display_name,i.avatar_url,i.identity_scope,
                r.employee_id,r.employee_name,r.auth_scope,r.binding_revision,r.active,r.added_at,r.observed_at,
                r.source_type,r.end_basis,
                """+(withNotes?"d.key_version,d.ciphertext":"NULL,NULL")+",r.scope_key,"+source+"""
                 LEFT JOIN crm_wecom_relation r ON r.tenant_id=i.tenant_id AND r.identity_id=i.id
                """+(withNotes?"""
                 LEFT JOIN crm_wecom_relation_detail d ON d.tenant_id=r.tenant_id AND d.identity_id=r.identity_id
                    AND d.employee_id=r.employee_id AND d.added_at=r.added_at
                """:"")+" WHERE "+(people?"c.tenant_id=? AND c.store_id=? AND c.status_code='ACTIVE' AND c.contact_id":
                "i.tenant_id=? "+(q.storeId()==null?"":"""
                AND EXISTS(SELECT 1 FROM crm_store_contact c WHERE c.tenant_id=i.tenant_id AND c.contact_id=i.contact_id
                AND c.store_id=? AND c.status_code='ACTIVE')
                """)+" AND i.id")+" IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+") ORDER BY i.id,r.added_at DESC"+(lock?" FOR SHARE":""),
                rs->{
                    var list=found.computeIfAbsent(rs.getString(19),k->new ArrayList<>());
                    if(rs.getString(1)==null)return;
                    Timestamp added=rs.getTimestamp(12),observed=rs.getTimestamp(13);
                    list.add(new Fact(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),
                            rs.getString(7),rs.getString(8),rs.getString(9),rs.getLong(10),rs.getBoolean(11),
                            added==null?0:added.getTime(),observed==null?0:observed.getTime(),rs.getString(14),
                            rs.getString(15),rs.getString(16),rs.getBytes(17),rs.getString(18)));
                },args.toArray());
        return found;
    }
    private static String mask(String s){
        return s==null?null:java.text.Normalizer.normalize(s,java.text.Normalizer.Form.NFKC)
                .replaceAll("\\p{Nd}","•");
    }
    private static String tagLabel(WecomDelta.Tag tag){
        if(tag.name()!=null && !tag.name().isBlank())
            return mask(tag.group()==null || tag.group().isBlank()?tag.name():tag.group()+" · "+tag.name());
        String id=tag.id();
        return "标签 ••••"+(id!=null && id.length()>8?mask(id.substring(id.length()-4)):"");
    }
    Follow follow(Lease l,Employee e,Fact f,boolean mine,Map<String,StoreScope> rights){
        String account=null;
        if(managed(rights.get("account"),e)){
            var bytes=RecordEnvelope.open(env.getRequiredProperty("WECOM_READ_ACCOUNT_KEY"),
                    aad(l.tenant(),l.scope(),l.batch(),e.id()),Base64.getDecoder().decode(e.sealedAccount()));
            account=new String(bytes,StandardCharsets.UTF_8);
            require(hash(account).equals(e.accountHash()));
        }
        WecomDelta.Notes n=null;
        if(f.ciphertext()!=null && notes.contains(l.domain()) && managed(rights.get("notes"),e)){
            String context=JSON.writeValueAsString(List.of(l.tenant(),l.scope(),f.key(),e.id(),f.added()/1000));
            n=delta.open(f.version(),context,f.ciphertext());
        }
        if(n==null && account==null && !mine)return null;
        return new Follow(mine,f.name(),account,n==null?null:mask(n.remark()),n==null?null:mask(n.description()),
                n==null || n.mobiles()==null?null:n.mobiles().stream().map(JdbcWecomReadStore::mask).toList(),
                n==null || n.tags()==null?null:n.tags().stream().map(JdbcWecomReadStore::tagLabel).toList(),
                f.added(),n==null?null:n.addWay());
    }
    private static final String WAIT="STALE",SELF="SELF",OTHER="COLLEAGUE",UNLINKED="UNLINKED";
    static boolean blocked(Employee e,String key){
        return e==null || e.unresolved() || e.uncertain().contains(key);
    }
    private record Access(StoreScope base,Map<String,StoreScope> rights,Query query,boolean detail,
                          Map<String,Lease> leases,boolean fresh,Long synced){
        String self(){return base.access().employeeId();}
        boolean mine(){return query.view().equals("MINE");}
    }
    private Identity project(Access a,List<Fact> facts,boolean linked){
        var first=facts.getFirst();var rights=a.rights();
        var follows=new ArrayList<Follow>();boolean uncertain=false,ended=false,own=false;
        Lease chosen=null;Fact current=null;
        for(var f:facts){
            boolean mine=a.self()!=null && a.self().equals(f.employee());
            var l=f.auth()==null?null:a.leases().get(f.auth());
            if(l==null || !JdbcWecomDeltaStore.hash(l.identityScope()).equals(f.scope())
                    || f.identityScope()!=null && !l.identityScope().equals(f.identityScope())){
                if(a.mine() && mine && f.active())return new Identity(null,WAIT,null,null,null,List.of());
                uncertain=true;continue;
            }
            var e=l.staff().get(f.employee());
            var viewer=a.self()==null?null:l.staff().get(a.self());
            // Only a personal view requires the viewer to belong to this sales roster.
            // A management view must authorize the actual follower, including for status-only reads.
            if((a.mine() || viewer!=null) && blocked(viewer,f.key()) || blocked(e,f.key()) || f.binding()!=e.binding()
                    || !a.mine() && (!managed(a.base(),e) || !managed(rights.get("status"),e))){
                if(mine && (a.mine() || viewer!=null) && f.active())return new Identity(null,WAIT,null,null,null,List.of());
                uncertain=true;continue;
            }
            if(!f.active()){
                if("SNAPSHOT_DELETE".equals(f.end()))ended=true;
                else if(!"NEW_FOLLOW_INTERVAL".equals(f.end()))uncertain=true;
                continue;
            }
            if(!mine && (a.query().storeId()==null && a.mine() || !linked && a.mine()))continue;
            if(mine)own=true;
            if(chosen==null || mine){chosen=l;current=f;}
            boolean named=mine || !a.mine();
            if(!a.query().statusOnly() && named && profile.contains(l.domain()) && managed(rights.get("identity"),e)){
                if(a.detail()){
                    var row=follow(l,e,f,mine,rights);
                    if(row!=null)follows.add(row);
                }
            }
        }
        if(current==null)return new Identity(null,uncertain || !a.fresh() || !ended?WAIT:"ENDED",null,null,null,List.of());
        String state=!linked?UNLINKED:own?SELF:OTHER;
        var target=chosen.staff().get(current.employee());
        boolean show=!a.query().statusOnly() && profile.contains(chosen.domain()) && managed(rights.get("identity"),target)
                && (own || !a.mine());
        Profile info=null;
        if(show){
            String id=first.external();
            boolean full=id!=null && a.detail() && copy.contains(chosen.domain()) && managed(rights.get("copy"),target);
            String display=id==null?"待同步":id.length()<=6?"••••":id.substring(0,2)+"••••"+id.substring(id.length()-3);
            info=new Profile(first.nickname(),WecomDelta.avatarAllowed(first.avatar())?first.avatar():null,
                    display,full?id:null,full);
        }
        follows.sort(Comparator.comparing(Follow::mine).reversed());
        return new Identity(show?first.identity():null,state,current.observed(),current.source(),info,show?follows:List.of());
    }
    private Row row(Access a,String key,List<Fact> facts,boolean linked){
        var byId=new LinkedHashMap<String,List<Fact>>();
        for(var f:facts)byId.computeIfAbsent(f.identity(),v->new ArrayList<>()).add(f);
        var values=byId.values().stream().map(group->project(a,group,linked)).toList();
        String state=values.stream().anyMatch(i->SELF.equals(i.status()))?SELF:
                values.stream().anyMatch(i->OTHER.equals(i.status()))?OTHER:
                values.stream().anyMatch(i->UNLINKED.equals(i.status()))?UNLINKED:
                !a.fresh() || values.stream().anyMatch(i->WAIT.equals(i.status()))?WAIT:
                values.isEmpty()?"NONE":"ENDED";
        return new Row(key,state,WAIT.equals(state)?"UNKNOWN":a.fresh()?"COMPLETE":"PARTIAL",a.synced(),
                a.query().statusOnly()?List.of():values.stream().filter(i->i.profile()!=null).toList());
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Result read(StoreScope base,Map<String,StoreScope> rights,Query q,boolean detail){
        String t=base.access().tenantId(),self=base.access().employeeId();
        var allowed=new HashMap<>(rights);
        boolean mine="MINE".equals(q.view());
        if(q.storeId()!=null){
            boolean allowPublic="ALL".equals(q.view());
            base=restrict(base,q.storeId(),mine,allowPublic);
            if(base==null)return empty();
            allowed.replaceAll((name,s)->restrict(s,q.storeId(),mine,allowPublic));
            allowed.values().removeIf(Objects::isNull);
        }else{
            if(mine?base.access().grants().isEmpty():!nationwide(base))return empty();
            allowed.values().removeIf(s->mine?s.access().grants().isEmpty():!nationwide(s));
        }
        if(!allowed.containsKey("status"))return empty();
        long now=System.currentTimeMillis();
        var leases=leases(t,now);
        var reader=base;
        var status=allowed.get("status");
        leases.values().removeIf(l->mine?!l.staff().containsKey(self):
                l.staff().values().stream().noneMatch(e->managed(reader,e) && managed(status,e)));
        long expiry=leases.values().stream().mapToLong(Lease::expires).min().orElse(now+5000);
        boolean fresh=!leases.isEmpty() && enabled.stream().filter(d->d.startsWith(t+"/")).allMatch(d->
                leases.containsKey(d.substring(t.length()+1))) && leases.values().stream().allMatch(l->l.fresh(now));
        var synced=leases.values().stream().flatMap(l->l.staff().values().stream())
                .filter(e->mine?Objects.equals(self,e.id()):managed(reader,e) && managed(status,e))
                .map(Employee::lastFull).filter(v->v>0).min(Long::compare).orElse(null);
        var a=new Access(base,allowed,q,detail,leases,fresh,synced);
        var data=facts(t,q,detail && allowed.containsKey("notes") && allowed.containsKey("identity"));
        Set<String> linked=new HashSet<>();
        if(q.storeId()==null){
            var args=new ArrayList<Object>();args.add(t);args.addAll(q.identities());
            linked.addAll(db.queryForList("""
                    SELECT i.id FROM crm_wecom_identity i JOIN crm_store_contact c ON c.tenant_id=i.tenant_id
                    AND c.contact_id=i.contact_id AND c.status_code='ACTIVE' WHERE i.tenant_id=? AND i.id IN (
                    """+String.join(",",Collections.nCopies(q.identities().size(),"?"))+")",String.class,args.toArray()));
        }
        var result=new ArrayList<Row>();var audit=new ArrayList<Object[]>();
        for(var key:q.contacts().isEmpty()?q.identities():q.contacts()){
            var list=data.get(key);
            boolean visible=list!=null && (q.storeId()!=null || list.stream().anyMatch(f->f.active() && (!mine || Objects.equals(self,f.employee()))));
            Row row=visible?row(a,key,list,q.storeId()!=null || linked.contains(key)):null;
            if(row!=null)result.add(row);
            String action=detail?"PROFILE":q.statusOnly()?"STATUS":"SUMMARY";
            audit.add(new Object[]{t,UUID.randomUUID().toString(),base.access().userId(),q.storeId(),key,action,
                    row==null?"DENIED":row.status()});
        }
        db.batchUpdate("INSERT INTO crm_wecom_read_audit VALUES(?,?,?,?,?,?,?,UTC_TIMESTAMP(6))",audit);
        require(expiry>System.currentTimeMillis());
        return new Result(now,expiry,List.copyOf(result));
    }
    private Result empty(){long now=System.currentTimeMillis();return new Result(now,now,List.of());}

    boolean profileEnabled(String tenant,String scope){
        return redact && enabled.contains(tenant+"/"+scope) && profile.contains(tenant+"/"+scope);
    }
    private record Friend(String id,String key,String name,long added,long version,long seq,long profileVersion){}
    @Override @Transactional(isolation=Isolation.READ_COMMITTED)
    public WecomScene.Page candidates(StoreScope base,StoreScope identity,WecomScene.Lookup lookup){
        var call=lookup.call();
        var v=call.visit();
        var grant=lookup.answer().grant();
        require(redact && v.tenant().equals(base.access().tenantId().toString()) && v.employee().equals(base.access().employeeId())
                && restrict(base,v.store(),true)!=null && restrict(identity,v.store(),true)!=null);
        require(db.queryForList("""
                SELECT v.id FROM crm_visit v JOIN crm_store_summary q USING(tenant_id,store_id)
                WHERE v.tenant_id=? AND v.id=? AND v.capture_ref=? AND v.store_id=? AND v.salesperson_id=?
                AND v.ownership_id=? AND q.current_ownership_id=v.ownership_id AND v.status_code='IN_PROGRESS' FOR SHARE
                """,v.tenant(),v.visit(),v.capture().toString(),v.store(),v.employee(),v.ownership()).size()==1);
        var lease=leases(v.tenant(),System.currentTimeMillis()).get(grant.scope());
        require(lease!=null && profile.contains(lease.domain()) && db.queryForList("""
                SELECT scope_key FROM crm_wecom_fence WHERE tenant_id=? AND scope_key=? AND generation=? AND paused=0 FOR SHARE
                """,v.tenant(),grant.scope(),grant.generation()).size()==1);
        var e=lease.staff().get(v.employee());
        require(e!=null && e.binding()==grant.binding() && e.accountHash().equals(grant.accountHash())
                && e.employed() && e.visible() && !e.unresolved() && !e.pendingDelete());
        long until=Math.min(lease.expires(),Math.min(grant.until(),v.cutoff()));
        boolean scan=call.action()==WecomScene.Action.SCANS || call.candidate()!=null;
        var signals=lookup.answer().signals();
        var rows=new ArrayList<WecomScene.Candidate>();
        if(scan && signals.isEmpty())return new WecomScene.Page(List.of(),null,until);
        var params=new ArrayList<Object>(List.of(v.tenant(),lease.identityScope(),v.employee(),grant.scope(),grant.binding()));
        String filter;
        if(scan){
            filter="i.identity_key IN ("+String.join(",",Collections.nCopies(signals.size(),"?"))+")";
            signals.forEach(s->params.add(s.key()));
        }else if(call.identity()!=null){
            filter="i.id=?";params.add(call.identity());
        }else{
            filter="i.id<?";params.add(Objects.toString(call.cursor(),Long.toString(Long.MAX_VALUE)));
        }
        var friends=db.query("""
                SELECT i.id,i.identity_key,i.display_name,r.added_at,r.observation_version,r.last_event_seq,i.observation_version
                FROM crm_wecom_identity i JOIN crm_wecom_relation r ON r.tenant_id=i.tenant_id AND r.identity_id=i.id
                WHERE i.tenant_id=? AND i.identity_scope_bytes=CAST(? AS BINARY) AND r.employee_id=? AND r.auth_scope=?
                AND r.binding_revision=? AND r.active=1 AND
                """+filter+" ORDER BY i.id DESC LIMIT 21 FOR SHARE",
                (rs,n)->new Friend(rs.getString(1),rs.getString(2),rs.getString(3),rs.getTimestamp(4).getTime(),
                        rs.getLong(5),rs.getLong(6),rs.getLong(7)),params.toArray());
        String next=null;
        if(scan){
            next=lookup.answer().next();
            var receipts=new HashMap<String,Long>();
            var args=new ArrayList<Object>(List.of(v.tenant(),grant.scope()));
            signals.forEach(s->args.add(s.event().toString()));
            db.query("SELECT event_id,revision FROM crm_wecom_delta_receipt WHERE tenant_id=? AND scope_key=? AND event_id IN ("
                    +String.join(",",Collections.nCopies(signals.size(),"?"))+")",rs->{
                receipts.put(rs.getString(1),rs.getLong(2));
            },args.toArray());
            for(var signal:signals){
                var matching=friends.stream().filter(f->signal.applied() && signal.key().equals(f.key()) && !blocked(e,f.key())
                        && f.version()>=receipts.getOrDefault(signal.event().toString(),Long.MAX_VALUE)
                        && f.seq()>=signal.seq() && f.added()/1000==signal.time()).toList();
                if(matching.size()!=1)rows.add(new WecomScene.Candidate(signal.event(),null,"SCANS",null,signal.time()*1000,null));
                else rows.add(choice(v,grant,matching.getFirst(),signal.event()));
            }
        }else{
            if(friends.size()>20)next=friends.get(19).id();
            friends.stream().limit(20).filter(f->!blocked(e,f.key())).forEach(f->rows.add(choice(v,grant,f,null)));
        }
        require(until>System.currentTimeMillis());
        return new WecomScene.Page(rows,next,until);
    }
    private static WecomScene.Candidate choice(WecomScene.Visit v,WecomScene.Grant g,Friend f,UUID event){
        String version=hash(List.of(v,g.scope(),g.generation(),g.binding(),g.accountHash(),f.id(),f.added(),
                f.version(),f.profileVersion(),Objects.toString(event,"")));
        return new WecomScene.Candidate(event,f.id(),event==null?"FRIENDS":"SCANS",f.name(),f.added(),version);
    }

    // Scope predicates have already selected the matching grants for this exact private store.
    // Never load profile fields or encrypted notes for the directory.
    final class DirectoryProjection {
        private final Map<String,Lease> active;
        private final String tenant,view;
        private final long now;
        private final Map<String,List<Fact>> byPerson=new HashMap<>();
        private final Map<List<StoreScope>,Access> readers=new HashMap<>();

        DirectoryProjection(String tenant,String view,long now) {
            this.tenant=tenant;
            this.view=view;
            this.now=now;
            active=leases(tenant,now);
        }
        long expiry() {
            return active.values().stream().mapToLong(Lease::expires).min().orElse(Long.MAX_VALUE);
        }
        Set<UUID> batches() {
            var result=new HashSet<UUID>();
            active.values().forEach(l->result.add(l.batch()));
            return Set.copyOf(result);
        }
        void preload(List<Long> people) {
            byPerson.clear();
            if(people.isEmpty() || active.isEmpty())return;
            var args=new ArrayList<Object>(); args.add(tenant);args.addAll(people);
            db.query("""
                    SELECT i.contact_id,i.id,i.identity_key,i.identity_scope,r.employee_id,r.auth_scope,
                           r.binding_revision,r.active,r.end_basis,r.scope_key
                    FROM crm_wecom_identity i LEFT JOIN crm_wecom_relation r
                    ON r.tenant_id=i.tenant_id AND r.identity_id=i.id
                    WHERE i.tenant_id=? AND i.contact_id IN (
                    """+String.join(",",Collections.nCopies(people.size(),"?"))+")",rs->{
                byPerson.computeIfAbsent(rs.getString(1),k->new ArrayList<>()).add(
                        new Fact(rs.getString(2),rs.getString(3),null,null,null,rs.getString(4),
                                rs.getString(5),null,rs.getString(6),rs.getLong(7),rs.getBoolean(8),
                                0,0,null,rs.getString(9),null,null,rs.getString(10)));
            },args.toArray());
        }
        String state(String person,String store,StoreScope base,StoreScope status) {
            if(status==null || base==null)return "RESTRICTED";
            if(active.isEmpty())return WAIT;
            var a=readers.computeIfAbsent(List.of(base,status),k->{
                var allowed=new LinkedHashMap<>(active);
                boolean mine="MINE".equals(view);
                allowed.values().removeIf(l->mine?!l.staff().containsKey(base.access().employeeId()):
                        l.staff().values().stream().noneMatch(e->managed(base,e) && managed(status,e)));
                boolean fresh=!allowed.isEmpty() && enabled.stream().filter(d->d.startsWith(tenant+"/"))
                        .allMatch(d->allowed.containsKey(d.substring(tenant.length()+1)))
                        && allowed.values().stream().allMatch(l->l.fresh(now));
                return new Access(base,Map.of("status",status),new Query(view,store,List.of(person),List.of(),true),
                        false,allowed,fresh,null);
            });
            return row(a,person,byPerson.getOrDefault(person,List.of()),true).status();
        }
    }

    DirectoryProjection directory(String tenant,String view,long now) {
        if(!redact || enabled.stream().noneMatch(d->d.startsWith(tenant+"/")))return null;
        return new DirectoryProjection(tenant,view,now);
    }

    void recheckDirectory(String tenant,Set<UUID> batches) {
        if(batches.isEmpty())return;
        var current=db.queryForList("""
                SELECT h.batch_id FROM crm_wecom_read_head h JOIN crm_wecom_fence f
                  USING(tenant_id,scope_key,generation)
                WHERE h.tenant_id=? AND f.paused=0 AND h.expires_ms>?
                """,String.class,tenant,System.currentTimeMillis());
        if(!batches.stream().allMatch(b->current.contains(b.toString())))
            throw new StateConflictException("企微授权已变化，请重新查询");
    }
}
