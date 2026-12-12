package com.rigour.sales.infrastructure.persistence;

import com.rigour.merchant.api.v1.model.StoreHistoryFact;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.*;
import com.rigour.merchant.api.v1.model.TemporaryCheckinHistoryModels.*;
import com.rigour.sales.application.port.out.FieldworkFacts;
import com.rigour.sales.application.port.out.SalesManagementDirectory.Access;
import java.util.*;
import java.sql.Timestamp;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(readOnly=true)
public class JdbcStoreHistoryReader {
    private final NamedParameterJdbcTemplate jdbc;
    private final FieldworkFacts facts;
    private final ObjectMapper json;
    public JdbcStoreHistoryReader(NamedParameterJdbcTemplate jdbc, FieldworkFacts facts,ObjectMapper json) {
        this.jdbc=jdbc;this.facts=facts;this.json=json;
    }
    private MapSqlParameterSource params(UUID tenant,long store) {
        return new MapSqlParameterSource("tenant",SalesUuidCodec.encode(tenant)).addValue("store",store);
    }
    public List<StoreHistoryFact> history(UUID tenant,long store) {
        var rows=jdbc.query("""
                SELECT v.crm_visit_id,BIN_TO_UUID(v.id) capture,p.hr_employee_id,v.historical_employee_name,
                       v.checked_in_at,v.result_submitted_at,v.final_reason_code,v.contact_outcome,v.kp_name,v.kp_phone,
                       v.intention_level,v.result_note,v.crm_fieldwork_json,v.status
                  FROM sales_visit v JOIN sales_profile p ON p.tenant_id=v.tenant_id AND p.id=v.sales_profile_id
                 WHERE v.tenant_id=:tenant AND v.crm_store_id=:store AND v.checked_in_at IS NOT NULL
                 ORDER BY v.checked_in_at DESC,v.id DESC LIMIT 100
                """,params(tenant,store),(r,n)->{
            Timestamp submitted=r.getTimestamp("result_submitted_at");String note=r.getString("result_note");
            String structured=r.getString("crm_fieldwork_json");
            String result=submitted==null?null:"TEMPORARY_H5".equals(r.getString("final_reason_code"))?note:
                    SalesVisitSummary.format(r.getString("contact_outcome"),r.getString("kp_name"),r.getString("kp_phone"),
                            r.getString("intention_level"),note,structured==null?null:json.readValue(structured,Accepted.class));
            return new StoreHistoryFact(r.getString("crm_visit_id"),r.getString("capture"),r.getString("hr_employee_id"),
                    r.getString("historical_employee_name"),r.getTimestamp("checked_in_at").toInstant(),
                    submitted==null?null:submitted.toInstant(),result,r.getString("status"),null,null);
        });
        var captures=rows.stream().filter(r->r.submitted()!=null && !"CANCELLED".equals(r.captureStatus())).map(r->UUID.fromString(r.captureRef())).toList();
        var counts=facts.storeVisitCounts(tenant,new Access(true,Set.of()),captures);
        return rows.stream().map(r->{
            var c=counts.get(UUID.fromString(r.captureRef()));
            return new StoreHistoryFact(r.visitId(),r.captureRef(),r.employeeId(),r.employeeName(),r.arrived(),r.submitted(),
                    r.result(),r.captureStatus(),c==null?null:c.storeVisits(),c==null?null:c.salespersonVisits());
        }).toList();
    }
    public Draft draft(UUID tenant,long store,long visit) {
        return jdbc.query("SELECT crm_fieldwork_json FROM sales_visit WHERE tenant_id=:tenant AND crm_store_id=:store AND crm_visit_id=:visit AND crm_fieldwork_json IS NOT NULL",
                params(tenant,store).addValue("visit",visit),(r,n)->json.readValue(r.getString(1),Accepted.class).draft())
                .stream().findFirst().orElse(null);
    }
    public List<Entry> historicalFiles(UUID tenant,long store) {
        var entries=new LinkedHashMap<String,Entry>();
        jdbc.query("""
                SELECT HEX(v.id) id,p.hr_employee_id,v.historical_employee_name,v.crm_employee_code,
                       v.result_submitted_at,v.checked_in_at,v.result_note,e.client_evidence_id,e.evidence_type
                  FROM sales_visit v JOIN sales_profile p ON p.tenant_id=v.tenant_id AND p.id=v.sales_profile_id
                  LEFT JOIN sales_visit_evidence e ON e.tenant_id=v.tenant_id AND e.visit_id=v.id AND e.evidence_status<>'WITHDRAWN'
                 WHERE v.tenant_id=:tenant AND v.crm_store_id=:store AND v.final_reason_code='TEMPORARY_H5'
                 ORDER BY v.result_submitted_at DESC,v.id,e.client_evidence_id
                """,params(tenant,store),r->{
            var id=r.getString("id");var entry=entries.get(id);
            if(entry==null) {
                entry=new Entry(id,r.getString("hr_employee_id"),r.getString("historical_employee_name"),r.getString("crm_employee_code"),
                        r.getTimestamp("result_submitted_at").toInstant(),r.getTimestamp("checked_in_at").toInstant(),r.getString("result_note"),new ArrayList<>());
                entries.put(id,entry);
            }
            if(r.getString("client_evidence_id")!=null) entry.attachments().add(new Attachment(r.getString("client_evidence_id"),r.getString("evidence_type")));
        });
        return List.copyOf(entries.values());
    }
    public MediaSource media(UUID tenant,long store,String submission,String attachment) {
        return jdbc.query("""
                SELECT v.crm_employee_code,e.evidence_type,e.object_key FROM sales_visit v
                JOIN sales_visit_evidence e ON e.tenant_id=v.tenant_id AND e.visit_id=v.id AND e.evidence_status<>'WITHDRAWN'
                WHERE v.tenant_id=:tenant AND v.crm_store_id=:store AND v.id=UNHEX(:submission) AND v.final_reason_code='TEMPORARY_H5'
                  AND e.client_evidence_id=:attachment
                """,params(tenant,store).addValue("submission",submission).addValue("attachment",attachment),
                (r,n)->new MediaSource(r.getString(1),r.getString(2),r.getString(3))).stream().findFirst()
                .orElseThrow(()->new com.rigour.shared.context.AuthorizationDeniedException("historical-evidence"));
    }
}
