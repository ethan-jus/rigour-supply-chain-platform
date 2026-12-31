package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import com.rigour.merchant.application.service.StoreScope;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

/** Compute the visible state before filtering, counting or paging. Never return a partial candidate set. */
final class MatchPageReader {
    private final JdbcTemplate db;
    private final List<StoreScope> extra;
    MatchPageReader(JdbcTemplate db){this(db,List.of());}
    MatchPageReader(JdbcTemplate db,List<StoreScope> extra){this.db=db;this.extra=extra;}
    private record Visibility(boolean hidden,boolean changed){}
    private Map<String,Visibility> permissions(StoreScope match,StoreScope library,String run){
        var first=StoreScopeSql.compile(match);
        var second=StoreScopeSql.compile(library);
        var args=new ArrayList<Object>();
        args.add(match.catalog().version());
        args.addAll(first.args());
        args.addAll(second.args());
        var clauses=new StringBuilder(second.sql());
        for(var scope:extra){
            var rule=StoreScopeSql.compile(scope);
            clauses.append(" AND (").append(rule.sql()).append(")");
            args.addAll(rule.args());
        }
        args.add(match.access().tenantId());
        args.add(run);
        var result=new HashMap<String,Visibility>();
        db.query("""
                SELECT c.source_id,MAX(IF(q.store_id IS NOT NULL AND q.admin_area_version=? AND q.admin_area_code=s.admin_area_code
                     AND q.admin_area_version=s.admin_area_version AND q.pool_type IN ('PUBLIC','PRIVATE')
                     AND s.record_status<>'DELETED' AND (%s) AND (%s),0,1)),
                     MAX(IF(s.revision=c.store_revision,0,1))
                FROM crm_match_source x JOIN crm_match_candidate c ON c.tenant_id=x.tenant_id AND c.source_id=x.id
                LEFT JOIN crm_store_master s ON s.tenant_id=c.tenant_id AND s.id=c.store_id
                LEFT JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id
                WHERE x.tenant_id=? AND x.run_id=? GROUP BY c.source_id
                """.formatted(first.sql(),clauses.toString()),(RowCallbackHandler)r->
                result.put(r.getString(1),new Visibility(r.getBoolean(2),r.getBoolean(3))),args.toArray());
        var revisions=new HashMap<Long,List<String>>();
        var expected=new HashMap<Long,String>();
        var affected=new HashMap<Long,Set<String>>();
        db.query("""
                SELECT k.store_id,k.source_id,k.phone_version,m.id,CONCAT_WS('/',c.contact_id,c.revision,m.id,m.revision)
                FROM crm_match_source x JOIN crm_match_candidate k ON k.tenant_id=x.tenant_id AND k.source_id=x.id
                LEFT JOIN crm_store_contact c ON c.tenant_id=k.tenant_id AND c.store_id=k.store_id AND c.status_code='ACTIVE'
                LEFT JOIN crm_contact_method m ON m.tenant_id=c.tenant_id AND m.contact_id=c.contact_id
                    AND m.method_type='PHONE' AND m.status_code='VERIFIED'
                WHERE x.tenant_id=? AND x.run_id=? AND k.phone_version IS NOT NULL ORDER BY k.store_id,m.id
                """,(RowCallbackHandler)r->{
            long store=r.getLong(1);
            expected.put(store,r.getString(3));
            affected.computeIfAbsent(store,k->new HashSet<>()).add(r.getString(2));
            if(r.getObject(4)!=null){
                var list=revisions.computeIfAbsent(store,k->new ArrayList<>());
                if(list.isEmpty() || !list.getLast().equals(r.getString(5)))list.add(r.getString(5));
            }
        },match.access().tenantId(),run);
        expected.forEach((store,version)->{
            if(!version.equals(MatchIndexReader.phoneVersion(revisions.getOrDefault(store,List.of()))))
                for(String id:affected.get(store))result.computeIfPresent(id,(key,right)->new Visibility(right.hidden(),true));
        });
        return result;
    }
    Page read(StoreScope match,StoreScope library,String city,String state,int page,int size){
        return read(match,library,city,state,page,size,null);
    }
    Page read(StoreScope match,StoreScope library,String city,String state,int page,int size,Set<String> selected){
        String tenant=match.access().tenantId();
        var latest=db.queryForList("""
                SELECT id,watermark,area_version FROM crm_match_run
                WHERE tenant_id=? AND city=? AND source_code=? AND rule_version=? AND state='COMPLETE'
                ORDER BY watermark DESC LIMIT 1
                """,tenant,city,SOURCE,RULE);
        if(latest.isEmpty() || !match.catalog().version().equals(latest.getFirst().get("area_version")))
            return new Page(RULE,null,0,List.of());
        String run=(String)latest.getFirst().get("id");
        var visibility=permissions(match,library,run);
        var visible=new ArrayList<Row>();
        db.query("""
                SELECT x.id,x.area_code,x.state,x.reason,x.from_ms,x.until_ms,x.order_count,x.evidence_version,
                       IF(%s AND (x.state<>'REUSE' OR EXISTS (
                           SELECT 1 FROM crm_source_store_link l JOIN crm_match_candidate k
                              ON k.tenant_id=l.tenant_id AND k.store_id=l.store_id AND k.source_id=x.id
                              AND FIND_IN_SET('LINK',k.reasons)>0
                           WHERE l.tenant_id=x.tenant_id AND l.status='ACTIVE'
                             AND (l.binding_id=x.binding_id OR (l.match_source_id IS NULL AND EXISTS (
                                 SELECT 1 FROM crm_source_binding p JOIN crm_customer h
                                   ON h.tenant_id=l.tenant_id COLLATE utf8mb4_0900_ai_ci AND h.id=l.customer_id
                                   AND h.party_id=b.target_id AND h.deleted=0
                                 WHERE p.tenant_id=b.tenant_id AND p.id=l.binding_id AND p.target_id=b.target_id
                                   AND p.connector_id=b.connector_id AND l.connector_id=p.connector_id
                                   AND p.deleted=0 AND p.binding_status='RESOLVED' AND p.source_presence='PRESENT'
                                   AND p.primary_customer_source_id IS NULL AND BINARY p.source_object_id=BINARY l.source_object_id
                                   AND BINARY b.primary_customer_source_id=BINARY p.source_object_id AND b.source_status IN ('A','T')
                                   AND BINARY b.source_object_id=BINARY COALESCE(b.source_fields_json->>'$.clientGUID',b.source_fields_json->>'$.clientGuid')
                             )))
                             AND (l.branch_key='' OR l.branch_key=x.branch_key)
                             AND l.effective_from<=x.transaction_ms AND l.effective_to>x.transaction_ms
                       )),1,0) current_source
                FROM crm_match_source x LEFT JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id
                WHERE x.tenant_id=? AND x.run_id=? ORDER BY x.id
                """.formatted(JdbcStoreMatchStore.CURRENT),(RowCallbackHandler)r->{
            String area=r.getString("area_code"),id=r.getString("id");
            if(selected!=null && !selected.contains(id))return;
            if(!match.permitsArea(area) || !library.permitsArea(area) || extra.stream().anyMatch(s->!s.permitsArea(area)))return;
            var rights=visibility.getOrDefault(id,new Visibility(false,false));
            Row row;
            if(!extra.isEmpty() && (rights.hidden() || rights.changed() || !r.getBoolean("current_source")))return;
            if(rights.hidden())row=new Row(id,"REVIEW","RESTRICTED",null,null,null,null,List.of());
            else if(!r.getBoolean("current_source") || rights.changed())
                row=new Row(id,"STALE","RECALCULATE",null,null,null,null,List.of());
            else row=new Row(id,r.getString("state"),r.getString("reason"),r.getLong("from_ms"),
                        r.getLong("until_ms"),r.getInt("order_count"),r.getString("evidence_version"),new ArrayList<>());
            visible.add(row);
        },tenant,run);
        if(visible.isEmpty())return new Page(RULE,null,0,List.of());
        var filtered=visible.stream().filter(r->"ALL".equals(state) || state.equals(r.state())).toList();
        var items=filtered.stream().skip((long)(page-1)*size).limit(size).toList();
        var details=new LinkedHashMap<String,List<Candidate>>();
        for(var row:items)if(row.version()!=null)details.put(row.id(),row.candidates());
        if(!details.isEmpty()){
            var args=new ArrayList<Object>();
            args.add(tenant);
            args.addAll(details.keySet());
            db.query("""
                    SELECT c.source_id,c.store_id,s.name,s.address,c.reasons,c.evidence_version FROM crm_match_candidate c
                    JOIN crm_store_master s ON s.tenant_id=c.tenant_id AND s.id=c.store_id
                    WHERE c.tenant_id=? AND c.source_id IN (%s) ORDER BY c.source_id,c.position_no
                    """.formatted(String.join(",",Collections.nCopies(details.size(),"?"))),(RowCallbackHandler)r->
                    details.get(r.getString(1)).add(new Candidate(r.getString(2),mask(r.getString(3)),mask(r.getString(4)),
                            List.of(r.getString(5).split(",")),r.getString(6))),args.toArray());
        }
        return new Page(RULE,latest.getFirst().get("watermark").toString(),filtered.size(),items);
    }
    private static String mask(String text){return text.replaceAll("(?:[\\p{Nd}][\\s-]*){7,}|\\S+@\\S+","***");}
}
