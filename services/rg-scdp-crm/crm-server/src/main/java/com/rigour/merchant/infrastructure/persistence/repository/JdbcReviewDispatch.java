package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.integration.api.v1.model.WecomRead.Employee;
import com.rigour.merchant.application.port.out.ReviewDispatch;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcReviewDispatch implements ReviewDispatch {
    private final JdbcTemplate db;
    private final PersonSelectionInbox inbox;
    private final ObjectMapper json=new ObjectMapper();
    public JdbcReviewDispatch(JdbcTemplate db){this.db=db;this.inbox=new PersonSelectionInbox(db);}
    public List<UUID> pending(String tenant,String cursor){
        return db.query("""
                SELECT i.selection_id FROM crm_match_selection_inbox i JOIN crm_match_selection_head h
                USING(tenant_id,selection_id,revision) WHERE i.tenant_id=? AND i.state='PENDING' AND h.blocked=0
                AND i.selection_id>? ORDER BY i.selection_id LIMIT 100
                """,(r,n)->UUID.fromString(r.getString(1)),tenant,cursor);
    }
    static String group(String domain,String key,String store,long from){
        return hash(List.of("PERSON","WECOM",domain,key,List.of(store),store,from,Long.MAX_VALUE));
    }
    static String evidence(String domain,String key,String name,String contact,String store,String shop,String address,long from){
        return hash(Arrays.asList(domain,key,name,contact,store,shop,address,from));
    }
    public Seed load(String tenant,UUID id){
        var selection=inbox.find(tenant,id.toString());
        if(selection==null || !inbox.eligible(selection))return null;
        var v=selection.visit();
        var rows=db.queryForList("""
                SELECT m.name,m.address,q.province_code,q.city_code,q.admin_area_code,q.admin_area_version,q.owner_employee_code,
                    i.identity_scope,i.identity_key,i.contact_id,i.display_name,
                    EXISTS(SELECT 1 FROM crm_wecom_identity x WHERE x.tenant_id=i.tenant_id AND x.contact_id=i.contact_id
                           AND x.identity_scope_bytes=i.identity_scope_bytes AND x.id<>i.id) conflict
                FROM crm_store_master m JOIN crm_store_summary q ON q.tenant_id=m.tenant_id AND q.store_id=m.id
                JOIN crm_wecom_identity i ON i.tenant_id=m.tenant_id AND i.id=?
                LEFT JOIN crm_store_contact c ON c.tenant_id=m.tenant_id AND c.store_id=m.id AND c.contact_id=i.contact_id
                WHERE m.tenant_id=? AND m.id=? AND m.record_status='ACTIVE' AND m.business_status<>'CLOSED'
                AND q.pool_type='PRIVATE' AND q.owner_employee_id=? AND i.identity_scope IS NOT NULL
                AND (c.status_code IS NULL OR c.status_code<>'ACTIVE') FOR SHARE
                """,selection.identity(),tenant,v.store(),v.employee());
        if(rows.size()!=1)return null;
        var row=rows.getFirst();
        String province=(String)row.get("province_code"),area=(String)row.get("admin_area_code");
        String city=Set.of("110000","120000","310000","500000").contains(province)?province:Objects.toString(row.get("city_code"),area);
        String domain=(String)row.get("identity_scope"),key=(String)row.get("identity_key"),person=Objects.toString(row.get("contact_id"),null);
        var adders=adders(tenant,selection.identity(),domain,key,null);
        String fp=evidence(domain,key,(String)row.get("display_name"),person,v.store(),(String)row.get("name"),(String)row.get("address"),selection.added());
        boolean expired=db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_match_case c JOIN crm_match_case_assignment a
                 ON a.tenant_id=c.tenant_id AND a.current_case=c.id WHERE c.tenant_id=? AND c.group_key=? AND c.fingerprint=?
                 AND (a.route IN ('CITY','OPERATIONS','ESCALATE') OR a.started_at<UTC_TIMESTAMP(6)-INTERVAL 48 HOUR))
                """,Boolean.class,tenant,group(domain,key,v.store(),selection.added()),fp);
        return new Seed(tenant,city,(String)row.get("admin_area_version"),List.of(province,city,area),v.store(),v.employee(),
                (String)row.get("owner_employee_code"),selection.identity(),domain,key,person,selection.source(),selection.added(),
                id,selection.revision(),fp,((Number)row.get("conflict")).intValue()!=0,expired,adders);
    }
    private List<Adder> adders(String tenant,String identity,String domain,String key,java.sql.Timestamp added){
        return db.query("""
                SELECT e.evidence FROM crm_wecom_relation r JOIN crm_wecom_fence f
                ON f.tenant_id=r.tenant_id AND f.scope_key=r.auth_scope
                JOIN crm_wecom_read_head h ON h.tenant_id=f.tenant_id AND h.scope_key=f.scope_key AND h.generation=f.generation
                JOIN crm_wecom_read_employee e ON e.tenant_id=h.tenant_id AND e.scope_key=h.scope_key
                    AND e.employee_id=r.employee_id AND e.binding_revision=r.binding_revision
                WHERE r.tenant_id=? AND r.identity_id=? AND r.active=1 AND r.ended_at IS NULL AND f.paused=0
                    AND h.expires_ms>? AND CAST(h.identity_scope AS BINARY)=CAST(? AS BINARY)
                    AND (? IS NULL OR (r.added_at>=? AND r.added_at<TIMESTAMPADD(MICROSECOND,1000,?))) ORDER BY r.employee_id
                """,(r,n)->json.readValue(r.getString(1),Employee.class),tenant,identity,System.currentTimeMillis(),domain,added,added,added)
                .stream().filter(e->e.employed() && e.visible() && !e.pendingDelete() && !JdbcWecomReadStore.blocked(e,key))
                .map(e->new Adder(e.id(),e.code())).distinct().toList();
    }
    // A changed store has no visit in the selection inbox. Revalidate it independently.
    public List<UUID> children(String tenant,String cursor){
        return db.query("""
                SELECT id FROM crm_match_case WHERE tenant_id=? AND parent_id IS NOT NULL AND selection_id IS NULL
                    AND state NOT IN ('CONFIRMED','REPLACED') AND id>? ORDER BY id LIMIT 100
                """,(r,n)->UUID.fromString(r.getString(1)),tenant,cursor);
    }
    public Seed child(String tenant,UUID id){
        var rows=db.queryForList("""
                SELECT c.*,q.province_code,q.city_code,q.admin_area_code,q.admin_area_version,q.owner_employee_id,
                    q.owner_employee_code,m.name,m.address,i.identity_scope,i.identity_key,i.display_name,i.contact_id,
                    (a.route IN ('CITY','OPERATIONS','ESCALATE') OR a.started_at<UTC_TIMESTAMP(6)-INTERVAL 48 HOUR) expired,
                    EXISTS(SELECT 1 FROM crm_wecom_identity x WHERE x.tenant_id=i.tenant_id AND x.contact_id=i.contact_id
                        AND x.identity_scope_bytes=i.identity_scope_bytes AND x.id<>i.id) conflict
                FROM crm_match_case c JOIN crm_match_case_assignment a ON a.tenant_id=c.tenant_id AND a.current_case=c.id
                JOIN crm_store_master m ON m.tenant_id=c.tenant_id AND m.id=c.store_id
                JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                JOIN crm_wecom_identity i ON i.tenant_id=c.tenant_id AND i.id=c.identity_id
                WHERE c.tenant_id=? AND c.id=? AND c.parent_id IS NOT NULL AND c.selection_id IS NULL
                  AND c.state NOT IN ('CONFIRMED','REPLACED') AND q.pool_type='PRIVATE'
                  AND m.record_status='ACTIVE' AND m.business_status<>'CLOSED'
                  AND NOT EXISTS(SELECT 1 FROM crm_store_contact x WHERE x.tenant_id=c.tenant_id AND x.store_id=c.store_id
                      AND x.contact_id=i.contact_id AND x.status_code='ACTIVE') FOR SHARE
                """,tenant,id.toString());
        if(rows.size()!=1)return null;
        var r=rows.getFirst();
        String province=(String)r.get("province_code"),area=(String)r.get("admin_area_code");
        String city=Set.of("110000","120000","310000","500000").contains(province)?province:Objects.toString(r.get("city_code"),area);
        String domain=(String)r.get("identity_scope"),key=(String)r.get("identity_key"),person=Objects.toString(r.get("contact_id"),null);
        String identity=r.get("identity_id").toString(),store=r.get("store_id").toString();
        long from=((Number)r.get("from_ms")).longValue();
        if(!city.equals(r.get("city")) || !group(domain,key,store,from).equals(r.get("group_key")))return null;
        var candidates=adders(tenant,identity,domain,key,new java.sql.Timestamp(from));
        if(candidates.isEmpty())return null;
        String fp=evidence(domain,key,(String)r.get("display_name"),person,store,(String)r.get("name"),(String)r.get("address"),from);
        return new Seed(tenant,city,(String)r.get("admin_area_version"),List.of(province,city,area),store,
                r.get("owner_employee_id").toString(),(String)r.get("owner_employee_code"),identity,domain,key,person,"FRIENDS",from,
                null,((Number)r.get("revision")).longValue(),fp,((Number)r.get("conflict")).intValue()!=0,
                fp.equals(r.get("fingerprint")) && ((Number)r.get("expired")).intValue()!=0,candidates);
    }
    public void assignChild(UUID id,Seed s,Route route,long deadline){
        if(!s.equals(child(s.tenant(),id)) || System.currentTimeMillis()>=deadline)return;
        if(!CorrectionGuard.blocked(db,s.tenant(),s.identity(),s.store(),s.contact(),s.added()))persist(s,route,null);
    }
    public void assign(Seed s,Route route,long deadline){
        if(!s.equals(load(s.tenant(),s.selection())) || System.currentTimeMillis()>=deadline)return;
        persist(s,route,null);
    }
    UUID persist(Seed s,Route route,UUID parent){
        CorrectionGuard.checkFree(db,s.tenant(),s.identity());
        CorrectionGuard.check(!CorrectionGuard.blocked(db,s.tenant(),s.identity(),s.store(),s.contact(),s.added()));
        String t=s.tenant(),group=group(s.domain(),s.key(),s.store(),s.added());
        db.update("""
                INSERT INTO crm_match_case(tenant_id,id,group_key,kind,city,source_code,store_id,identity_id,candidate_id,
                    selection_id,selection_revision,parent_id,from_ms,until_ms,fingerprint,state,reason,revision,created_at)
                VALUES(?,UUID(),?,'PERSON',?,?,?,?,?,?,?,?,?,?,?,'OPEN',?,0,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id=id
                """,t,group,s.city(),s.source(),s.store(),s.identity(),s.contact(),Objects.toString(s.selection(),null),
                s.selection()==null?null:s.revision(),Objects.toString(parent,null),s.added(),Long.MAX_VALUE,s.fingerprint(),
                s.conflict()?"IDENTITY_CONFLICT":s.selection()!=null?"VISIT":"RECHECK");
        var c=db.queryForMap("SELECT * FROM crm_match_case WHERE tenant_id=? AND group_key=? FOR UPDATE",t,group);
        var id=UUID.fromString((String)c.get("id"));
        long rev=((Number)c.get("revision")).longValue();
        boolean changed=!s.fingerprint().equals(c.get("fingerprint"));
        String ref=hash(Arrays.asList(s.selection(),s.revision(),parent));
        db.update("""
                INSERT INTO crm_match_case_evidence(tenant_id,case_id,reference_key,selection_id,selection_revision,fingerprint,recorded_at)
                VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE reference_key=reference_key
                """,t,id.toString(),ref,Objects.toString(s.selection(),null),s.selection()==null?null:s.revision(),s.fingerprint());
        if(parent!=null && rev!=0){
            db.update("""
                    INSERT INTO crm_match_case_parent(tenant_id,child_id,parent_id) VALUES(?,?,?)
                    ON DUPLICATE KEY UPDATE parent_id=parent_id
                    """,t,id.toString(),parent.toString());
            return id;
        }
        if(!changed && Set.of("EXCLUDED","CONFIRMED","REPLACED").contains(c.get("state")))return id;
        var a=db.queryForList("SELECT * FROM crm_match_case_assignment WHERE tenant_id=? AND current_case=? FOR UPDATE",t,id.toString());
        boolean newVersion=s.selection()!=null && s.selection().toString().equals(c.get("selection_id"))
                && s.revision()>((Number)c.get("selection_revision")).longValue();
        if(s.selection()!=null && !s.selection().toString().equals(c.get("selection_id"))){
            var previous=c.get("selection_id")==null?null:inbox.find(t,c.get("selection_id").toString());
            newVersion=previous==null || !inbox.eligible(previous);
        }
        if(!changed && !newVersion && !a.isEmpty()){
            var active=a.getFirst();
            if(!s.expired() && ("CLAIMED".equals(active.get("route")) ||
                    "RECHECK".equals(active.get("route")) && Objects.equals(route.employee(),active.get("employee_id"))))return id;
            if(Objects.equals(route.employee(),active.get("employee_id")) && route.reason().equals(active.get("route")))return id;
        }
        if(changed)db.update("""
                UPDATE crm_match_case_negative SET released_at=UTC_TIMESTAMP(6),release_reason='EVIDENCE_CHANGED'
                WHERE tenant_id=? AND case_id=? AND released_at IS NULL
                """,t,id.toString());
        reassign(t,id,rev+1,route);
        db.update("""
                UPDATE crm_match_case SET revision=revision+1,state=?,source_code=?,city=?,fingerprint=?,candidate_id=?,selection_id=?,selection_revision=?,
                reason=?,decided_at=NULL WHERE tenant_id=? AND id=?
                """,route.employee()==null?"OPERATIONS":"OPEN",s.source(),s.city(),s.fingerprint(),s.contact(),Objects.toString(s.selection(),null),
                s.selection()==null?null:s.revision(),s.conflict()?"IDENTITY_CONFLICT":s.selection()!=null?"VISIT":"RECHECK",t,id.toString());
        return id;
    }
    void reassign(String t,UUID id,long rev,Route route){
        db.update("UPDATE crm_match_case_assignment SET ended_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND current_case=?",t,id.toString());
        db.update("""
                INSERT INTO crm_match_case_assignment(tenant_id,case_id,revision,employee_id,route,started_at)
                VALUES(?,?,?,?,?,UTC_TIMESTAMP(6))
                """,t,id.toString(),rev,route.employee(),route.reason());
    }
}
