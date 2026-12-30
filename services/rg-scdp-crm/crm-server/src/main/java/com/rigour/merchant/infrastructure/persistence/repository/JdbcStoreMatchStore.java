package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import com.rigour.merchant.application.port.out.StoreMatchStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.domain.store.StoreMatcher;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcStoreMatchStore implements StoreMatchStore {
    private final JdbcTemplate db;
    private final Environment env;
    private final ObjectMapper json=new ObjectMapper();
    public JdbcStoreMatchStore(JdbcTemplate db,Environment env){this.db=db;this.env=env;}

    private static void check(boolean valid){
        if(!valid)throw new StateConflictException("批次、来源或索引版本已变化，请按新水位重新试算");
    }
    public boolean completed(Batch b,String digest){
        var rows=db.queryForList("SELECT manifest_hash,state FROM crm_match_run WHERE tenant_id=? AND id=?",
                b.tenant().toString(),b.run().toString());
        if(rows.isEmpty())return false;
        check(digest.equals(rows.getFirst().get("manifest_hash")));
        return "COMPLETE".equals(rows.getFirst().get("state"));
    }
    private MatchIndexReader reader(Batch b,AdminDivisionCatalog catalog){
        return new MatchIndexReader(db,b,catalog,env.getRequiredProperty("CRM_MATCH_PHONE_KEY"));
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Index index(Batch b,AdminDivisionCatalog catalog){return reader(b,catalog).build(b);}

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public int advance(Batch b,String digest,Index index,AdminDivisionCatalog catalog){
        String tenant=b.tenant().toString(),run=b.run().toString();
        db.update("""
                INSERT INTO crm_match_run(tenant_id,id,city,source_code,watermark,rule_version,area_version,
                     manifest_hash,index_version,expected,state,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,'STAGING',UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE id=id
                """,tenant,run,b.city(),SOURCE,b.watermark(),RULE,b.areaVersion(),digest,index.version(),b.refs().size());
        var rows=db.queryForList("""
                SELECT manifest_hash,index_version,state,processed FROM crm_match_run WHERE tenant_id=? AND id=? FOR UPDATE
                """,tenant,run);
        check(rows.size()==1 && digest.equals(rows.getFirst().get("manifest_hash")));
        var row=rows.getFirst();
        if("COMPLETE".equals(row.get("state")))return b.refs().size();
        check(index.version().equals(row.get("index_version")));
        int start=((Number)row.get("processed")).intValue(),end=Math.min(b.refs().size(),start+100);
        var reader=reader(b,catalog);
        for(var ref:b.refs().subList(start,end))stage(b,ref,index,reader);
        if(end==b.refs().size()){
            var revisions=db.query("""
                    SELECT IF(%s,1,0) FROM crm_match_source x
                    LEFT JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id
                    WHERE x.tenant_id=? AND x.run_id=? FOR SHARE
                    """.formatted(CURRENT),(r,i)->r.getInt(1),tenant,run);
            check(revisions.size()==end && !revisions.contains(0));
            db.update("""
                    UPDATE crm_match_run SET state='COMPLETE',processed=?,completed_at=UTC_TIMESTAMP(6)
                    WHERE tenant_id=? AND id=?
                    """,end,tenant,run);
        }else db.update("UPDATE crm_match_run SET processed=? WHERE tenant_id=? AND id=?",end,tenant,run);
        return end;
    }
    static final String CURRENT="""
            b.deleted=0 AND b.source_system='DINGHUOBAO' AND b.source_object_type='CUSTOMER'
            AND b.binding_status='RESOLVED' AND b.source_presence='PRESENT'
            AND b.revision=x.binding_revision AND CAST(b.source_payload_hash AS BINARY)=CAST(x.payload_hash AS BINARY)
            """;
    private void stage(Batch b,Ref ref,Index index,MatchIndexReader reader){
        String tenant=b.tenant().toString(),run=b.run().toString();
        var rows=db.queryForList("""
                SELECT HEX(connector_id) connector,source_object_id,source_code,source_name,target_type,HEX(target_id) party,
                       COALESCE(source_fields_json->>'$.clientGuid',source_fields_json->>'$.clientGUID') guid,
                       source_fields_json->>'$.clientNO' client_no,source_fields_json->>'$.clientAreaName' area,source_fields_json->>'$.clientCity' city,
                       source_fields_json->>'$.clientAdd' address,source_fields_json->>'$.clientPhone' phone
                FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND id=UUID_TO_BIN(?)
                AND deleted=0 AND source_system='DINGHUOBAO' AND source_object_type='CUSTOMER'
                AND binding_status='RESOLVED' AND source_presence='PRESENT' AND revision=? AND CAST(source_payload_hash AS BINARY)=CAST(? AS BINARY)
                FOR SHARE
                """,tenant,ref.binding().toString(),ref.revision(),ref.payloadHash());
        check(rows.size()==1);
        var source=rows.getFirst();
        var phones=reader.tokens((String)source.remove("phone"));
        var name=(String)source.get("source_name");
        var address=(String)source.get("address");
        var input=new StoreMatcher.Input(b.city(),ref.district(),name,address,phones,ref.gcjLongitude(),ref.gcjLatitude(),
                ref.transactionMs(),reader.conflict(b.city(),ref.district(),(String)source.get("city"),(String)source.get("area")));
        var links = "610100".equals(b.city()) ? JdbcSourceLinkStore.verified(db, tenant, ref) : List.<StoreMatcher.Link>of();
        var decision=index.matcher().decide(input,links);
        var raw=json.writeValueAsBytes(List.of(tenant,b.source(),b.city(),b.areaVersion(),ref,source,
                StoreMatcher.norm(name),StoreMatcher.norm(address),phones));
        String hash=digest(raw),version=digest(json.writeValueAsBytes(List.of(hash,index.version(),RULE,decision)));
        String id=UUID.nameUUIDFromBytes(json.writeValueAsBytes(List.of(tenant,run,ref.binding(),ref.fromMs(),ref.untilMs(),ref.branch()))).toString();
        byte[] sealed=RecordEnvelope.seal(env.getRequiredProperty("CRM_MATCH_EVIDENCE_KEY"),tenant+"/"+id,raw);
        db.update("""
                INSERT INTO crm_match_source(tenant_id,id,run_id,binding_id,binding_revision,payload_hash,area_code,
                       from_ms,until_ms,transaction_ms,order_count,source_hash,sealed_source,state,reason,evidence_version,branch_key)
                VALUES(?,?,?,UUID_TO_BIN(?),?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,tenant,id,run,ref.binding().toString(),ref.revision(),ref.payloadHash(),Objects.requireNonNullElse(ref.district(),b.city()),
                ref.fromMs(),ref.untilMs(),ref.transactionMs(),ref.orders(),hash,sealed,decision.state(),decision.reason(),version,ref.branch());
        var params=new ArrayList<Object[]>();
        for(var hit:decision.hits())params.add(new Object[]{tenant,id,hit.store(),version,hit.revision(),params.size()+1,
                String.join(",",hit.evidence()),hit.meters(),index.phoneVersions().get(hit.store())});
        if(!params.isEmpty())db.batchUpdate("""
                INSERT INTO crm_match_candidate(tenant_id,source_id,store_id,evidence_version,store_revision,position_no,reasons,distance_m,phone_version)
                VALUES(?,?,?,?,?,?,?,?,?)
                """,params);
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Page read(StoreScope match,StoreScope library,String city,String state,int page,int size){
        return new MatchPageReader(db).read(match,library,city,state,page,size);
    }
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void audit(UUID tenant,UUID actor,String action,UUID run,String outcome){
        db.update("""
                INSERT INTO crm_match_access(tenant_id,id,actor_id,action_code,run_id,outcome,occurred_at)
                VALUES(?,UUID(),?,?,?,?,UTC_TIMESTAMP(6))
                """,tenant.toString(),actor.toString(),action,run==null?null:run.toString(),outcome);
    }
}
