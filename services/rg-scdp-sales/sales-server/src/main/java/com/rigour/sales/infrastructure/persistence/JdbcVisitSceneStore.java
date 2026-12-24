package com.rigour.sales.infrastructure.persistence;

import com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.sales.application.port.out.VisitSceneStore;
import com.rigour.shared.core.exception.StateConflictException;
import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.*;
import java.util.*;
import java.time.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcVisitSceneStore implements VisitSceneStore {
    private final JdbcTemplate db;
    private final Clock clock;
    public JdbcVisitSceneStore(JdbcTemplate db,Clock clock){this.db=db;this.clock=clock;}
    private static StateConflictException changed(){return new StateConflictException("拜访或选择已变化，请重新核实");}
    @Override public Visit current(Staff staff,UUID capture,boolean watch){
        var t=encode(UUID.fromString(staff.tenant()));
        var rows=db.query("""
                SELECT v.crm_store_id,v.crm_ownership_id,v.crm_visit_id,d.business_date,d.timezone_id,p.business_day_cutoff
                FROM sales_visit v JOIN sales_work_day d ON d.tenant_id=v.tenant_id AND d.id=v.work_day_id
                JOIN sales_field_policy_version p ON p.tenant_id=d.tenant_id AND p.id=d.field_policy_version_id
                WHERE v.tenant_id=? AND v.id=? AND v.sales_profile_id=? AND d.sales_profile_id=v.sales_profile_id
                AND v.status='CHECKED_IN' AND d.status='ACTIVE' AND v.offline_checkout=0 AND v.checked_out_at IS NULL
                AND v.crm_employee_code=? AND v.crm_visit_id IS NOT NULL AND v.crm_ownership_id IS NOT NULL FOR UPDATE
                """,(r,n)->new Visit(staff.tenant(),staff.actor(),staff.employee(),r.getString(1),r.getString(2),r.getString(3),
                        capture,r.getObject(4,LocalDate.class).plusDays(1).atTime(r.getObject(6,LocalTime.class))
                        .atZone(ZoneId.of(r.getString(5))).toInstant().toEpochMilli()),t,encode(capture),encode(staff.profile()),staff.code());
        if(rows.size()!=1 || rows.getFirst().cutoff()<=clock.millis())throw changed();
        var v=rows.getFirst();
        if(watch)db.update("""
                INSERT INTO sales_visit_wecom_watch VALUES(?,?,?) ON DUPLICATE KEY UPDATE cutoff_ms=LEAST(cutoff_ms,VALUES(cutoff_ms))
                """,t,encode(capture),v.cutoff());
        return v;
    }
    @Override public Selected select(Staff staff,Call call,Grant g,Candidate choice,long until){
        var v=call.visit();
        if(!v.equals(current(staff,v.capture(),false)) || clock.millis()>=Math.min(until,g.until()))throw changed();
        byte[] t=encode(UUID.fromString(v.tenant()));
        var old=db.queryForList("""
                SELECT selection_id,evidence_version,request_id,actor_id,capture_id,crm_identity_id FROM sales_visit_wecom_selection
                WHERE tenant_id=? AND ((actor_id=? AND request_id=?) OR (capture_id=? AND visit_id=? AND crm_identity_id=?)) FOR UPDATE
                """,t,v.actor(),call.request().toString(),encode(v.capture()),v.visit(),choice.identity());
        if(!old.isEmpty()){
            var r=old.getFirst();
            if(old.size()!=1 || !choice.version().equals(r.get("evidence_version")) || !v.actor().equals(r.get("actor_id"))
                    || !v.capture().equals(decode((byte[])r.get("capture_id"))) || !choice.identity().equals(r.get("crm_identity_id"))
                    || !call.request().toString().equals(r.get("request_id")))throw changed();
            return new Selected(UUID.fromString((String)r.get("selection_id")));
        }
        UUID id=UUID.randomUUID();
        db.update("""
                INSERT INTO sales_visit_wecom_selection VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),1,?,?,?,?)
                """,t,id.toString(),encode(v.capture()),v.visit(),v.ownership(),v.store(),v.employee(),g.scope(),g.binding(),
                choice.identity(),choice.source(),Objects.toString(choice.candidate(),null),v.actor(),call.request().toString(),choice.version(),g.generation(),g.accountHash(),v.cutoff(),choice.time());
        db.update("INSERT INTO sales_visit_wecom_outbox(tenant_id,selection_id,revision,state) VALUES(?,?,1,'PENDING')",t,id.toString());
        if(clock.millis()>=Math.min(until,g.until()))throw changed();
        return new Selected(id);
    }
    @Override public List<Visit> ended(){
        return db.query("""
                SELECT w.tenant_id,w.capture_id FROM sales_visit_wecom_watch w
                LEFT JOIN sales_visit v ON v.tenant_id=w.tenant_id AND v.id=w.capture_id
                LEFT JOIN sales_work_day d ON d.tenant_id=v.tenant_id AND d.id=v.work_day_id
                WHERE w.cutoff_ms<=? OR v.id IS NULL OR v.status<>'CHECKED_IN' OR d.status<>'ACTIVE'
                OR v.checked_out_at IS NOT NULL ORDER BY w.cutoff_ms LIMIT 100
                """,(r,n)->new Visit(decode(r.getBytes(1)).toString(),null,null,null,null,null,decode(r.getBytes(2)),0),clock.millis());
    }
    @Override public void acknowledged(Visit v){
        db.update("DELETE FROM sales_visit_wecom_watch WHERE tenant_id=? AND capture_id=?",encode(UUID.fromString(v.tenant())),encode(v.capture()));
    }
}
