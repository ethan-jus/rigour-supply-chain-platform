package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.api.v1.model.StoreContactModels.Create;
import com.rigour.merchant.api.v1.model.StoreModels.Row;
import com.rigour.merchant.api.v1.model.WecomStoreLink.*;
import com.rigour.merchant.api.v1.model.WecomModels.Store;
import com.rigour.merchant.application.port.out.WecomStoreLinkStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.cache.QueryCache;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Internal person/store decisions only. No WeCom operations, pool transfers or acquisition writes. */
@Repository
public class JdbcWecomStoreLinkStore implements WecomStoreLinkStore {
    private final JdbcTemplate db;
    private final JdbcStorePoolStore pools;
    private final JdbcStoreContactStore contacts;
    @Autowired(required=false) private QueryCache cache=QueryCache.disabled();
    public JdbcWecomStoreLinkStore(JdbcTemplate db,JdbcStorePoolStore pools,JdbcStoreContactStore contacts){
        this.db=db;this.pools=pools;this.contacts=contacts;
    }
    private static void require(boolean ok){
        if(!ok)throw new AuthorizationDeniedException("crm:match:person-confirm");
    }
    private static void check(boolean ok){
        if(!ok)throw new StateConflictException("企微关系、门店或申请已变化，请刷新后重新核实");
    }
    private static boolean current(WecomDirectory.Head h,Instant now){
        return h!=null && h.generation()<=now.getEpochSecond()
                && h.generation()+WecomDirectory.TTL>now.getEpochSecond();
    }
    public boolean fresh(StoreScope scope,Instant now){
        return current(WecomDirectory.head(db,scope.access().tenantId(),false),now);
    }
    private WecomDirectory.Head directory(String tenant,Instant now,boolean write){
        var h=WecomDirectory.head(db,tenant,write);
        if(!current(h,now))throw new StateConflictException("企微目录同步已过期，请刷新后重试");
        return h;
    }

    private record Friend(String id,String key,String nickname,String person,String personName,String employee,
                          String scope,long added,String fingerprint) {}
    private record Selection(Row row,Friend friend,Preview preview) {}
    private record Request(String id,String actor,String employee,String identity,String store,String command,
                           String version,String state,String name,String role,String reason,String reviewer,String decision) {}
    private record Predicate(String sql,List<Object> args) {}
    private Predicate visible(Rights a,boolean review){
        var clauses=new ArrayList<String>();
        var args=new ArrayList<Object>();
        // A request may concern another seller's store, but only inside the applicant's library.
        // The reviewer must independently hold every relevant action for the target.
        for(var scope:a.scopes()){
            if(!review && !"crm:store:library-read".equals(scope.access().action()))continue;
            var p=StoreScopeSql.compile(scope);
            clauses.add("("+p.sql()+")");args.addAll(p.args());
        }
        require(!clauses.isEmpty());
        args.add(a.writer().catalog().version());
        return new Predicate(String.join(" AND ",clauses)+" AND q.admin_area_version=?",args);
    }
    private StoreScope library(Rights a){
        return a.scopes().stream().filter(s->"crm:store:library-read".equals(s.access().action())).findFirst().orElseThrow();
    }
    @Override @Transactional(readOnly=true)
    public Map<String,List<Store>> confirmed(StoreScope library,List<String> identities){
        require("crm:store:library-read".equals(library.access().action()));
        if(identities.isEmpty())return Map.of();
        var access=StoreScopeSql.compile(library);
        var params=new ArrayList<Object>(List.of(library.access().tenantId(),library.access().userId(),
                library.access().employeeId(),library.catalog().version()));
        params.addAll(access.args());params.addAll(identities);
        record Pair(String identity,String store){}
        // An old approval does not entitle anyone to follow a person to a different or no-longer-visible store.
        var rows=db.query("""
                SELECT DISTINCT r.identity_id,r.store_id
                  FROM crm_wecom_store_request r
                  JOIN crm_wecom_identity i ON i.tenant_id=r.tenant_id AND i.id=r.identity_id AND i.contact_id=r.contact_id
                  JOIN crm_store_contact c ON c.tenant_id=r.tenant_id AND c.store_id=r.store_id
                     AND c.contact_id=r.contact_id AND c.status_code='ACTIVE'
                  JOIN crm_store_summary q ON q.tenant_id=r.tenant_id AND q.store_id=r.store_id
                 WHERE r.tenant_id=? AND r.actor_id=? AND r.employee_id=? AND r.state_code='CONFIRMED'
                   AND q.record_status='ACTIVE' AND q.admin_area_version=? AND (
                """+access.sql()+") AND r.identity_id IN ("+String.join(",",Collections.nCopies(identities.size(),"?"))+
                ") ORDER BY r.identity_id,r.store_id",(r,n)->new Pair(r.getString(1),r.getString(2)),params.toArray());
        var result=new HashMap<String,List<Store>>();
        var byId=new HashMap<String,Store>();
        for(var row:rows){
            var shop=byId.computeIfAbsent(row.store(),id->{
                var detail=pools.detail(library,id);
                return new Store(id,detail.name(),"",null,address(detail));
            });
            result.computeIfAbsent(row.identity(),k->new ArrayList<>()).add(shop);
        }
        return result;
    }
    /** One bounded lookup for this page. No status is exposed outside the applicant's current library. */
    @Override @Transactional(readOnly=true)
    public Set<String> pending(StoreScope library,List<String> identities){
        require("crm:store:library-read".equals(library.access().action()));
        if(identities.isEmpty())return Set.of();
        var access=StoreScopeSql.compile(library);
        var params=new ArrayList<Object>(List.of(library.access().tenantId(),library.access().userId(),
                library.access().employeeId(),library.catalog().version()));
        params.addAll(access.args());params.addAll(identities);
        return Set.copyOf(db.queryForList("""
                SELECT DISTINCT r.identity_id
                  FROM crm_wecom_store_request r
                  JOIN crm_store_summary q ON q.tenant_id=r.tenant_id AND q.store_id=r.store_id
                 WHERE r.tenant_id=? AND r.actor_id=? AND r.employee_id=? AND r.state_code='PENDING'
                   AND q.record_status='ACTIVE' AND q.admin_area_version=? AND (
                """+access.sql()+") AND r.identity_id IN ("+String.join(",",Collections.nCopies(identities.size(),"?"))+
                ")",String.class,params.toArray()));
    }
    private Row shop(Rights a,String id,boolean review,boolean write){
        if(write){
            require(db.queryForList("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",a.tenant(),id).size()==1);
            require(db.queryForList("SELECT store_id FROM crm_store_summary WHERE tenant_id=? AND store_id=? FOR UPDATE",a.tenant(),id).size()==1);
        }
        var row=pools.detail(library(a),id);
        if(review || a.employee().equals(row.ownerEmployeeId())){
            var p=visible(a,true);var args=new ArrayList<Object>(List.of(a.tenant(),id));args.addAll(p.args());
            require(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM crm_store_summary q WHERE q.tenant_id=?"
                    +" AND q.store_id=? AND "+p.sql()+")",Boolean.class,args.toArray())));
        }
        return row;
    }
    private static String address(Row r){
        var parts=new LinkedHashSet<String>();
        for(String p:Arrays.asList(r.provinceName(),r.cityName(),r.countyName()))if(p!=null && !p.isBlank())parts.add(p.strip());
        String street=Objects.toString(r.address(),"").strip();
        for(String part:parts)if(street.startsWith(part))street=street.substring(part.length()).strip();
        if(!street.isEmpty())parts.add(street);
        return String.join(" · ",parts);
    }
    private static void usable(Row row,Instant now){
        if(!"ACTIVE".equals(row.recordStatus()) || "CLOSED".equals(row.businessStatus()) || "TEMP_CLOSED".equals(row.businessStatus())
                || row.address()==null || row.address().isBlank() || row.countyName()==null || row.countyName().isBlank())
            throw new StateConflictException("门店已停业或地址资料不完整，请核实后再关联");
        if("PRIVATE".equals(row.poolType())){
            check(row.currentOwnershipId()!=null && row.ownerEmployeeId()!=null && row.holdReason()==null
                    && row.deadlineAt()!=null && now.isBefore(row.deadlineAt()));
        }else check("PUBLIC".equals(row.poolType()) && row.currentOwnershipId()==null && row.ownerEmployeeId()==null);
    }
    private Friend friend(Rights a,WecomDirectory.Head head,String employee,String identity,boolean review,boolean write){
        var matches=Arrays.stream(head.accounts()).filter(u->u.enabled() && employee.equals(u.employee())
                && employee.equals(u.key()) && u.code()!=null && !u.code().isBlank()).toList();
        require(matches.size()==1);
        var account=matches.getFirst();
        if(!review)require(employee.equals(a.employee()) && account.code().equals(a.writer().access().employeeCode()));
        String scope=JdbcWecomDeltaStore.hash("directory/"+head.company());
        var rows=db.query("""
                SELECT i.identity_key, i.display_name, i.contact_id, p.name, r.added_at, r.directory_digest
                FROM crm_wecom_identity i
                JOIN crm_wecom_relation r ON i.tenant_id=r.tenant_id AND r.identity_id=i.id
                LEFT JOIN crm_contact_person p ON i.tenant_id=p.tenant_id AND i.contact_id=p.id
                WHERE i.tenant_id=? AND i.id=? AND i.identity_scope_bytes=CAST(? AS BINARY) AND i.external_userid IS NOT NULL
                  AND r.scope_key=? AND r.active=1 AND r.employee_id=? AND r.source_type='DIRECTORY_SALES'
                  AND r.directory_digest IS NOT NULL AND r.ended_at IS NULL
                """+(write?" FOR UPDATE":""),(r,n)->new Friend(identity,r.getString(1),r.getString(2),r.getString(3),
                r.getString(4),employee,scope,r.getTimestamp(5).getTime(),hash(List.of(account.uid(),account.code(),r.getString(6)))),
                a.tenant(),identity,head.company(),scope,employee);
        require(rows.size()==1);
        return rows.getFirst();
    }
    private void free(String tenant,String store,Friend f){
        check(!CorrectionGuard.blocked(db,tenant,f.id(),store,f.person(),f.added()));
        check(db.queryForList("""
                SELECT 1 FROM crm_match_case WHERE tenant_id=? AND store_id=? AND identity_id=? AND from_ms=?
                AND (candidate_id<=>?) AND state IN ('OPEN','HELD','OPERATIONS','EXCLUDED','REPLACED') LIMIT 1
                """,tenant,store,f.id(),f.added(),f.person()).isEmpty());
    }
    private List<Option> options(String t,String store,WecomDirectory.Head h){
        return db.query("""
                SELECT p.id,p.name,c.role_name,p.revision,c.revision FROM crm_store_contact c
                JOIN crm_contact_person p ON p.tenant_id=c.tenant_id AND p.id=c.contact_id
                WHERE c.tenant_id=? AND c.store_id=? AND c.status_code='ACTIVE'
                AND NOT EXISTS (SELECT 1 FROM crm_wecom_identity i WHERE i.tenant_id=p.tenant_id AND i.contact_id=p.id
                  AND i.identity_scope_bytes=CAST(? AS BINARY)) ORDER BY p.name,p.id
                """,(r,n)->new Option(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5)),t,store,h.company());
    }
    private Selection select(Rights a,WecomDirectory.Head head,String employee,Target target,boolean review,boolean write,Instant now){
        String t=a.tenant(),id=target.identityId(),store=target.storeId();
        if(write)CorrectionGuard.checkFree(db,t,id);
        var f=friend(a,head,employee,id,review,write);
        var row=shop(a,store,review,write);
        usable(row,now);
        boolean own=employee.equals(row.ownerEmployeeId()) && "PRIVATE".equals(row.poolType());
        if(review)check(!own);
        if(write && "PRIVATE".equals(row.poolType())){
            check(db.queryForList("""
                     SELECT id FROM crm_store_ownership WHERE tenant_id=? AND store_id=? AND id=? AND owner_employee_id=?
                       AND ended_at IS NULL AND hold_reason IS NULL AND deadline_at>? FOR SHARE
                     """,t,store,row.currentOwnershipId(),row.ownerEmployeeId(),Timestamp.from(now)).size()==1);
        }
        free(t,store,f);
        String mode=own?"DIRECT":"REVIEW";
        if(f.person()!=null && Boolean.TRUE.equals(db.queryForObject("""
             SELECT EXISTS(SELECT 1 FROM crm_store_contact WHERE tenant_id=? AND contact_id=? AND store_id=? AND status_code='ACTIVE')
             """,Boolean.class,t,f.person(),store)))mode="LINKED";
        if(!review && !"LINKED".equals(mode) && Boolean.TRUE.equals(db.queryForObject("""
             SELECT EXISTS(SELECT 1 FROM crm_wecom_store_request WHERE tenant_id=? AND store_id=? AND pending_identity=?)
             """,Boolean.class,t,store,id)))mode="PENDING";
        var options=List.<Option>of();
        if((own || review) && f.person()==null && !"PENDING".equals(mode)){
            contacts.access(a.writer(),store,true);
            options=options(t,store,head);
        }
        // Bind user confirmation to the exact store location, ownership and official follow.
        // A completed sync of unchanged data must not invalidate an outstanding review.
        String version=hash(Arrays.asList(t,id,store,employee,f.key(),f.added(),f.scope(),f.fingerprint(),f.person(),
                row.name(),address(row),row.areaCode(),row.masterRevision(),row.poolType(),row.ownerEmployeeId(),
                row.currentOwnershipId(),row.ownershipRevision(),row.businessStatus()));
        var preview=new Preview(id,f.nickname(),store,row.name(),address(row),mode,version,f.person()!=null,options);
        return new Selection(row,f,preview);
    }
    @Override @Transactional(readOnly=true)
    public Preview preview(Rights a,Target target,Instant now){
        return select(a,directory(a.tenant(),now,false),a.employee(),target,false,false,now).preview();
    }

    private String attach(Rights a,WecomDirectory.Head head,Selection selection,Choice choice,String name,
                          String role,String evidence,String ticket,Instant now){
        String t=a.tenant(),store=selection.row().id();
        var f=selection.friend();
        contacts.access(a.writer(),store,true);
        String key=UUID.nameUUIDFromBytes(("directory-link/"+t+"/"+ticket).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        String person=f.person();
        if(person!=null){
            check(choice==null);
            CorrectionGuard.requireAvailable(db,t,person);
            contacts.linkWecom(a.writer(),store,person,role,evidence,key,now);
        }else if(choice!=null){
            var existing=selection.preview().contacts().stream().filter(o->o.id().equals(choice.id())
                    && o.personRevision()==choice.personRevision() && o.relationRevision()==choice.relationRevision()).findFirst();
            check(existing.isPresent());
            person=choice.id();
            CorrectionGuard.requireAvailable(db,t,person);
            check(db.queryForList("""
                SELECT p.id FROM crm_contact_person p JOIN crm_store_contact c ON c.tenant_id=p.tenant_id AND p.id=c.contact_id
                WHERE p.tenant_id=? AND p.id=? AND c.store_id=? AND p.revision=? AND c.revision=? AND c.status_code='ACTIVE'
                FOR UPDATE
                """,t,person,store,choice.personRevision(),choice.relationRevision()).size()==1);
        }else{
            person=contacts.create(a.writer(),store,new Create(key,name,role,false,null,null),now).id();
        }
        check(db.queryForList("""
             SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND contact_id=? AND id<>?
             AND identity_scope_bytes=CAST(? AS BINARY) FOR SHARE
             """,t,person,f.id(),head.company()).isEmpty());
        if(f.person()==null)check(db.update("UPDATE crm_wecom_identity SET contact_id=? WHERE tenant_id=? AND id=? AND contact_id IS NULL",
                person,t,f.id())==1);
        var history=db.queryForList("""
                SELECT contact_id FROM crm_match_identity_history WHERE tenant_id=? AND current_identity=? FOR UPDATE
                """,String.class,t,f.id());
        if(history.isEmpty())db.update("""
                INSERT INTO crm_match_identity_history(tenant_id,id,identity_id,identity_scope,identity_key,contact_id,started_at)
                VALUES(?,UUID(),?,CAST(? AS BINARY),?,?,?)
                """,t,f.id(),head.company(),f.key(),person,Timestamp.from(now));
        else check(history.getFirst().equals(person));
        contacts.openAssignment(t,person,store,now);
        cache.changed(t);
        return person;
    }
    private static final String REQUEST="""
            SELECT id,actor_id,employee_id,identity_id,store_id,command_hash,version_hash,state_code,
                   contact_name,role_name,evidence,decided_by,decision_hash
            FROM crm_wecom_store_request WHERE tenant_id=?
            """;
    private List<Request> records(String suffix,Object... args){
        return db.query(REQUEST+suffix,(r,n)->new Request(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                r.getString(11),r.getString(12),r.getString(13)),args);
    }
    private Request ticket(Rights a,String id,boolean review,boolean lock){
        var found=records(" AND id=?"+(lock?" FOR UPDATE":""),a.tenant(),id);
        require(found.size()==1);
        var record=found.getFirst();
        boolean sameUser=a.actor().equals(record.actor());
        boolean sameEmployee=a.employee().equals(record.employee());
        require(review?!sameUser && !sameEmployee:sameUser && sameEmployee);
        shop(a,record.store(),review,false);
        return record;
    }
    @Override @Transactional
    public Receipt submit(Rights a,Submit c,Instant now){
        var head=directory(a.tenant(),now,true);
        var digest=hash(List.of(a.tenant(),a.actor(),a.employee(),c));
        var prior=records(" AND actor_id=? AND request_key=? FOR UPDATE",a.tenant(),a.actor(),c.requestId());
        if(!prior.isEmpty()){
            var old=prior.getFirst();
            check(old.employee().equals(a.employee()) && old.command().equals(digest));
            shop(a,old.store(),false,false);
            return new Receipt(old.id(),old.state());
        }
        var picked=select(a,head,a.employee(),new Target(c.identityId(),c.storeId()),false,true,now);
        check(c.version().equals(picked.preview().version()) && c.mode().equals(picked.preview().mode()));
        boolean direct="DIRECT".equals(c.mode());
        check(direct || "REVIEW".equals(c.mode()) && c.contact()==null);
        String id=Long.toString(IdWorker.getId());
        var person=direct?attach(a,head,picked,c.contact(),c.name().strip(),c.role().strip(),c.reason().strip(),id,now):null;
        String state=direct?"CONFIRMED":"PENDING";
        db.update("""
                INSERT INTO crm_wecom_store_request(tenant_id,id,request_key,command_hash,actor_id,employee_id,identity_id,store_id,
                    mode_code,state_code,version_hash,role_name,contact_name,evidence,created_at,decided_at,decided_by,contact_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,a.tenant(),id,c.requestId(),digest,a.actor(),a.employee(),c.identityId(),c.storeId(),c.mode(),state,
                c.version(),c.role().strip(),c.name().strip(),c.reason().strip(),Timestamp.from(now),
                direct?Timestamp.from(now):null,direct?a.actor():null,person);
        return new Receipt(id,state);
    }
    @Override @Transactional(readOnly=true)
    public Requests requests(Rights a,boolean review,String cursor,int size,String identityId){
        require(!review || identityId==null);
        var scope=visible(a,review);
        var params=new ArrayList<Object>(List.of(a.tenant(),a.actor(),a.employee()));
        params.addAll(scope.args());
        String actor=review?"r.actor_id<>? AND r.employee_id<>? AND r.state_code='PENDING'":"r.actor_id=? AND r.employee_id=?";
        String page="";
        if(identityId!=null){page+=" AND r.identity_id=?";params.add(identityId);}
        if(cursor!=null && !cursor.isBlank()){page+=" AND r.id<?";params.add(cursor);}
        params.add(size+1);
        var rows=db.query("""
                SELECT r.id,r.identity_id,i.display_name,r.store_id,r.state_code,r.mode_code,r.contact_name,
                       r.role_name,r.evidence,r.decision_reason,r.created_at
                  FROM crm_wecom_store_request r
                  JOIN crm_store_summary q ON q.tenant_id=r.tenant_id AND q.store_id=r.store_id
                  JOIN crm_wecom_identity i ON i.tenant_id=r.tenant_id AND i.id=r.identity_id
                 WHERE r.tenant_id=? AND
                """+actor+" AND "+scope.sql()+page+" ORDER BY r.id DESC LIMIT ?",(r,n)->{
                    var store=pools.detail(library(a),r.getString(4));
                    return new Item(r.getString(1),r.getString(2),r.getString(3),store.id(),store.name(),address(store),
                            r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                            r.getTimestamp(11).toInstant());
                },params.toArray());
        if(rows.size()<=size)return new Requests(List.copyOf(rows),null);
        return new Requests(List.copyOf(rows.subList(0,size)),rows.get(size-1).id());
    }
    private Selection reassess(Rights a,Request r,WecomDirectory.Head h,boolean write,Instant now){
        check("PENDING".equals(r.state()));
        var picked=select(a,h,r.employee(),new Target(r.identity(),r.store()),true,write,now);
        check("REVIEW".equals(picked.preview().mode()) && picked.preview().version().equals(r.version()));
        return picked;
    }
    @Override @Transactional(readOnly=true)
    public Preview review(Rights a,String id,Instant now){
        var record=ticket(a,id,true,false);
        return reassess(a,record,directory(a.tenant(),now,false),false,now).preview();
    }
    @Override @Transactional
    public Receipt decide(Rights a,String id,Decision c,Instant now){
        var head=c.approve()?directory(a.tenant(),now,true):null;
        var r=ticket(a,id,true,true);
        var digest=hash(List.of(a.tenant(),a.actor(),a.employee(),id,c));
        if(!"PENDING".equals(r.state())){
            check(a.actor().equals(r.reviewer()) && digest.equals(r.decision()));
            return new Receipt(id,r.state());
        }
        String person=null;
        if(c.approve()){
            var selected=reassess(a,r,head,true,now);
            check(selected.preview().version().equals(c.version()));
            person=attach(a,head,selected,c.contact(),r.name(),r.role(),c.reason().strip(),id,now);
        }
        String state=c.approve()?"CONFIRMED":"REJECTED";
        check(db.update("""
                UPDATE crm_wecom_store_request SET state_code=?,decided_at=?,decided_by=?,decision_hash=?,decision_reason=?,contact_id=?
                WHERE tenant_id=? AND id=? AND state_code='PENDING'
                """,state,Timestamp.from(now),a.actor(),digest,c.reason().strip(),person,a.tenant(),id)==1);
        return new Receipt(id,state);
    }
    @Override @Transactional
    public Receipt cancel(Rights a,String id,Instant now){
        var record=ticket(a,id,false,true);
        if(!"CANCELLED".equals(record.state())){
            check("PENDING".equals(record.state()));
            check(db.update("""
                   UPDATE crm_wecom_store_request SET state_code='CANCELLED',decided_at=?,decided_by=?
                    WHERE tenant_id=? AND id=? AND state_code='PENDING'
                   """,Timestamp.from(now),a.actor(),a.tenant(),id)==1);
        }
        return new Receipt(id,"CANCELLED");
    }
}
