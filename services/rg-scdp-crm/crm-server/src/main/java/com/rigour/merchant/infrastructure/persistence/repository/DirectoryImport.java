package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomDeltaStore.hash;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.shared.core.sync.RecordEnvelope;
import com.rigour.integration.api.v1.model.WecomDelta;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.slf4j.LoggerFactory;

/** The host collector can only deliver a file. CRM is the sole writer. */
@Component
@EnableScheduling
@ConditionalOnProperty("crm.directory.inbox")
public class DirectoryImport {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String tenant,company,secret;
    private final Path inbox;
    private long imported;
    public DirectoryImport(JdbcTemplate db,TransactionTemplate tx,@Value("${crm.directory.tenant}") String tenant,
            @Value("${crm.directory.company}") String company,@Value("${CRM_DIRECTORY_KEY}") String secret,
            @Value("${crm.directory.inbox}") String path){
        this.db=db;this.tx=tx;this.tenant=UUID.fromString(tenant).toString();this.company=company;
        this.secret=secret;this.inbox=Path.of(path);
    }
    @Scheduled(fixedDelay=15000,initialDelay=5000)
    public void poll(){
        try{
            if(!Files.isRegularFile(inbox) || Files.getLastModifiedTime(inbox).toMillis()==imported)return;
            long modified=Files.getLastModifiedTime(inbox).toMillis();
            accept(JSON.readValue(inbox.toFile(),Batch.class));
            imported=modified;
        }catch(Exception e){
            LoggerFactory.getLogger(getClass()).error("CRM directory import rejected ({})",e.getClass().getSimpleName());
        }
    }
    private static void check(boolean ok){if(!ok)throw new IllegalArgumentException("Incomplete directory");}
    static String display(String value,String fallback){
        if(value==null || value.isBlank())return fallback;
        return value.codePointCount(0,value.length())>100?value.substring(0,value.offsetByCodePoints(0,100)):value;
    }
    // The customer directory still returns HTTP links for some official avatar hosts.
    // Upgrade the scheme before validation. Neither the browser nor CRM should load HTTP.
    static String directoryAvatar(String raw){
        if(raw==null)return null;
        String url=raw.regionMatches(true,0,"http://",0,7)?"https://"+raw.substring(7):raw;
        return WecomDelta.avatarAllowed(url)?url:null;
    }
    private record Profile(long id,String nickname,String avatar){}
    private record Key(long id,String employee,long added){}
    private record Pending(long id,String uid,long leftAt){}
    private static Timestamp time(long seconds){return Timestamp.from(Instant.ofEpochSecond(seconds));}
    private void write(String sql,List<Object[]> args){
        for(int start=0;start<args.size();start+=300)
            db.batchUpdate(sql,args.subList(start,Math.min(start+300,args.size())));
    }
    void accept(Batch b){
        long age=Instant.now().getEpochSecond()-b.observed();
        check(tenant.equals(b.tenant()) && company.equals(b.company()) && age>=0 && age<TTL);
        tx.executeWithoutResult(status->{
            Head old=head(db,tenant,true);
            if(old!=null){
                check(company.equals(old.company()) && b.observed()>=old.generation());
                if(b.observed()==old.generation())return;
            }
            merge(b,old);
        });
    }
    private void merge(Batch b,Head old){
        long gen=b.observed();
        String scope=hash("directory/"+company);
        var users=b.accounts().stream().collect(Collectors.toMap(Account::uid,Function.identity()));
        check(users.values().stream().map(Account::key).distinct().count()==users.size());
        check(users.values().stream().anyMatch(a->a.employee()!=null));
        if(old!=null)check(users.size()*10>=old.accounts().length*9);
        Map<String,Profile> profiles=new HashMap<>();
        db.query("SELECT external_userid,id,display_name,avatar_url FROM crm_wecom_identity WHERE tenant_id=? AND identity_scope=?",
                r->{profiles.put(r.getString(1),new Profile(r.getLong(2),r.getString(3),r.getString(4)));},tenant,company);
        Map<Key,String> previous=new HashMap<>();
        db.query("SELECT identity_id,employee_id,added_at,directory_digest FROM crm_wecom_relation WHERE tenant_id=? AND active=1 AND scope_key=?",
                r->{previous.put(new Key(r.getLong(1),r.getString(2),r.getTimestamp(3).toInstant().getEpochSecond()),r.getString(4));},tenant,scope);
        check(!b.follows().isEmpty() && b.follows().size()*10>=previous.size()*9);
        var inserts=new ArrayList<Object[]>();
        var updates=new ArrayList<Object[]>();
        Map<String,Contact> facts=new LinkedHashMap<>();
        for(var c:b.follows())facts.put(c.external(),c);
        for(var h:b.pending())facts.putIfAbsent(h.external(),null);
        facts.forEach((external,c)->{
            check(external!=null && !external.isBlank());
            Profile p=profiles.get(external);
            String name=c==null?"待分配客户":display(c.nickname(),"企微客户");
            String avatar=c==null?null:directoryAvatar(c.avatar());
            if(p==null){
                long id=IdWorker.getId();
                profiles.put(external,new Profile(id,name,avatar));
                inserts.add(new Object[]{id,tenant,hash(JSON.writeValueAsString(List.of(company,external))),name,
                        time(gen),company,external,avatar,time(gen)});
            }else if(c!=null){
                String effectiveName = "企微客户".equals(name) && p.nickname()!=null && !p.nickname().isBlank()
                        && !"待分配客户".equals(p.nickname()) && !"企微客户".equals(p.nickname())
                        ? p.nickname() : name;
                String effectiveAvatar = avatar != null ? avatar : p.avatar();
                if(!effectiveName.equals(p.nickname()) || !Objects.equals(effectiveAvatar,p.avatar())){
                    updates.add(new Object[]{effectiveName,effectiveAvatar,time(gen),tenant,p.id()});
                }
            }
        });
        write("INSERT INTO crm_wecom_identity(id,tenant_id,identity_key,display_name,created_at,identity_scope,external_userid,avatar_url,observed_at) VALUES(?,?,?,?,?,?,?,?,?)",inserts);
        write("UPDATE crm_wecom_identity SET display_name=?,avatar_url=?,observed_at=? WHERE tenant_id=? AND id=?",updates);
        var relations=new ArrayList<Object[]>();
        var details=new ArrayList<Object[]>();
        Set<Long> sales=new HashSet<>(),other=new HashSet<>(),pending=new HashSet<>();
        var seen=new HashSet<Key>();
        int matched=0;
        for(var c:b.follows()){
            var a=users.get(c.uid());
            long id=profiles.get(c.external()).id();
            boolean seller=a.employee()!=null;
            if(seller){check(a.enabled() && a.code()!=null && a.department()!=null);sales.add(id);matched++;}
            else other.add(id);
            var key=new Key(id,a.key(),c.added());
            check(seen.add(key) && c.added()>1250000000 && c.added()<=gen+1800);
            String digest=hash(JSON.writeValueAsString(List.of(a,c)));
            if(digest.equals(previous.remove(key)))continue;
            relations.add(new Object[]{tenant,id,scope,a.key(),display(a.name(),"企微成员"),time(c.added()),time(gen),seller?"DIRECTORY_SALES":"DIRECTORY_OTHER",digest});
            byte[] sealed=RecordEnvelope.seal(secret,context(tenant,id,a.key(),c.added()),JSON.writeValueAsBytes(c));
            details.add(new Object[]{tenant,id,a.key(),time(c.added()),sealed});
        }
        check(previous.size()*10<=Math.max(10,seen.size()));
        var ended=new ArrayList<Object[]>();
        previous.keySet().forEach(k->ended.add(new Object[]{time(gen),time(gen),tenant,k.id(),k.employee(),time(k.added()),scope}));
        write("UPDATE crm_wecom_relation SET active=0,ended_at=?,end_basis='SNAPSHOT_DELETE',lost_reason=COALESCE(lost_reason,'SNAPSHOT_MISSING'),lost_at=COALESCE(lost_at,?) WHERE tenant_id=? AND identity_id=? AND employee_id=? AND added_at=? AND scope_key=?",ended);
        write("""
                INSERT INTO crm_wecom_relation(tenant_id,identity_id,scope_key,employee_id,employee_name,added_at,observed_at,source_type,directory_digest,active,acquisition)
                VALUES(?,?,?,?,?,?,?,?,?,1,0) AS incoming ON DUPLICATE KEY UPDATE employee_name=incoming.employee_name,
                observed_at=incoming.observed_at,source_type=incoming.source_type,directory_digest=incoming.directory_digest,
                active=1,ended_at=NULL,end_basis=NULL,lost_reason=NULL,lost_at=NULL
                """,relations);
        write("""
                INSERT INTO crm_wecom_relation_detail(tenant_id,identity_id,employee_id,added_at,ciphertext,key_version)
                VALUES(?,?,?,?,?,'dir1') AS incoming ON DUPLICATE KEY UPDATE ciphertext=incoming.ciphertext
                """,details);
        var open=new HashSet<Pending>();
        var existingMeta=new HashMap<Pending,String>();
        db.query("SELECT identity_id,handover_userid,dimission_time,handover_name FROM crm_wecom_unassigned WHERE tenant_id=? AND resolved IS NULL",
                r->{
                    var key=new Pending(r.getLong(1),r.getString(2),r.getTimestamp(3).toInstant().getEpochSecond());
                    open.add(key);
                    existingMeta.put(key,r.getString(4));
                },tenant);
        var departedOwners=WecomDepartedMatcher.resolveAll(b.pending(),old==null?null:old.accounts(),b.departedStaff());
        var handovers=new ArrayList<Object[]>();
        var ownerMetaUpdates=new ArrayList<Object[]>();
        var owners=new HashSet<String>();
        for(var h:b.pending()){
            long id=profiles.get(h.external()).id();
            owners.add(h.uid());pending.add(id);
            var key=new Pending(id,h.uid(),h.leftAt());
            var info=departedOwners.get(h.uid());
            if(!open.remove(key)){
                handovers.add(new Object[]{tenant,id,h.uid(),time(h.leftAt()),gen,
                        info==null?null:info.employeeCode(),info==null?null:info.name(),
                        info==null?null:info.departmentId(),info==null?null:info.departmentName()});
            } else if(info!=null && existingMeta.get(key)==null){
                ownerMetaUpdates.add(new Object[]{info.employeeCode(),info.name(),info.departmentId(),info.departmentName(),
                        tenant,id,h.uid(),time(h.leftAt())});
            }
        }
        // A fully assigned roster is valid. The collector requires two complete, identical handover scans.
        write("""
                INSERT INTO crm_wecom_unassigned(tenant_id,identity_id,handover_userid,dimission_time,first_seen,resolved,
                    handover_employee_code,handover_name,handover_department_id,handover_department_name)
                VALUES(?,?,?,?,?,NULL,?,?,?,?)
                ON DUPLICATE KEY UPDATE resolved=NULL,
                    handover_employee_code=COALESCE(VALUES(handover_employee_code),handover_employee_code),
                    handover_name=COALESCE(VALUES(handover_name),handover_name),
                    handover_department_id=COALESCE(VALUES(handover_department_id),handover_department_id),
                    handover_department_name=COALESCE(VALUES(handover_department_name),handover_department_name)
                """,handovers);
        write("""
                UPDATE crm_wecom_unassigned
                SET handover_employee_code=?,handover_name=?,handover_department_id=?,handover_department_name=?
                WHERE tenant_id=? AND identity_id=? AND handover_userid=? AND dimission_time=?
                """,ownerMetaUpdates);
        var resolved=new ArrayList<Object[]>();
        open.forEach(h->resolved.add(new Object[]{gen,tenant,h.id(),h.uid(),time(h.leftAt())}));
        write("UPDATE crm_wecom_unassigned SET resolved=? WHERE tenant_id=? AND identity_id=? AND handover_userid=? AND dimission_time=?",resolved);
        var sync=new ArrayList<Object[]>();
        for(var a:b.accounts())sync.add(new Object[]{tenant,scope,a.key(),gen,time(gen),hash(JSON.writeValueAsString(a))});
        write("""
            INSERT INTO crm_wecom_sync(tenant_id,scope_key,employee_id,sequence_no,observed_at,payload_hash)
            VALUES(?,?,?,?,?,?) AS incoming ON DUPLICATE KEY UPDATE sequence_no=incoming.sequence_no,
            observed_at=incoming.observed_at,payload_hash=incoming.payload_hash
            """,sync);
        var current=new HashSet<>(sales);current.addAll(other);
        var summary=Map.of("enterprise",facts.size(),"sales",sales.size(),"other",other.size(),
                "otherNet",current.size()-sales.size(),"pending",pending.size(),"pendingNet",facts.size()-current.size(),
                "departed",owners.size(),"salesPairs",matched,"otherPairs",seen.size()-matched,"pendingPairs",b.pending().size());
        db.update("""
             INSERT INTO crm_wecom_directory VALUES(?,?,?,?,?,?) AS incoming ON DUPLICATE KEY UPDATE
             generation=incoming.generation,roster=incoming.roster,excluded_test_code=incoming.excluded_test_code,summary=incoming.summary
             """,tenant,gen,JSON.writeValueAsString(b.accounts()),b.excludedTestCode(),JSON.writeValueAsString(summary),company);
    }
}
