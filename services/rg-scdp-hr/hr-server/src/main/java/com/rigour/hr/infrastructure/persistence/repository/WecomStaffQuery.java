package com.rigour.hr.infrastructure.persistence.repository;

import com.rigour.hr.api.v1.model.WecomStaff.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(readOnly=true)
public class WecomStaffQuery implements com.rigour.hr.application.port.WecomStaffReader {
    private final JdbcTemplate db;
    public WecomStaffQuery(JdbcTemplate db) { this.db = db; }

    // An assignment is evidence about one employee, never a source of extra cursor rows.
    private static final String ASSIGNED = """
            EXISTS (SELECT 1 FROM hr_employee_assignment a
                WHERE a.tenant_id=e.tenant_id AND a.employee_code=e.employee_code
                  AND a.department_id=d.id AND a.effective_to IS NULL AND a.effective_from<=UTC_TIMESTAMP(6))
            """;
    private static final String ACTIVE = """
            FROM hr_employee e JOIN hr_department d ON d.tenant_id=e.tenant_id AND d.id=e.department_id
            WHERE e.tenant_id=? AND d.id=? AND e.deleted=0 AND e.employment_status='ACTIVE'
              AND d.deleted=0 AND d.status_code='ACTIVE'
              AND (e.entry_date IS NULL OR e.entry_date<=UTC_TIMESTAMP(6))
              AND (e.leave_date IS NULL OR e.leave_date>UTC_TIMESTAMP(6))
              AND NOT EXISTS (SELECT 1 FROM hr_department_closure c JOIN hr_department p
                ON p.tenant_id=c.tenant_id AND p.id=c.ancestor_id
                WHERE c.tenant_id=e.tenant_id AND c.descendant_id=d.id AND (p.deleted<>0 OR p.status_code<>'ACTIVE'))
            """;

    private long check(String tenant,String department,Long expected) {
        if (department==null || !department.matches("[1-9][0-9]{0,18}")) throw conflict();
        var versions=db.queryForList("SELECT version FROM hr_organization_state WHERE tenant_id=?",Long.class,tenant);
        if (versions.size()!=1 || expected!=null && !expected.equals(versions.getFirst())) throw conflict();
        return versions.getFirst();
    }
    private static StateConflictException conflict() { return new StateConflictException("员工范围或版本已变化，请重新核对"); }

    @Override public Page staff(String tenant,String department,long after,Long expected) {
        if (after<0 || after>0 && expected==null) throw conflict();
        long version=check(tenant,department,expected);
        var rows=db.query("""
                SELECT e.id,e.employee_code,e.employee_name,d.id,d.department_name,e.revision,
                """+ASSIGNED+ACTIVE+" AND e.id>? ORDER BY e.id LIMIT 101",
                (r,n)->new Staff(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),r.getBoolean(7)),
                tenant,department,after);
        boolean end=rows.size()<=100;
        return new Page(version,end ? rows : rows.subList(0,100),end ? null : rows.get(99).employeeId(),end);
    }

    @Override public Numbers numbers(String tenant,Verify request) {
        var now=Instant.now();
        if (request==null || request.runId()==null || request.revisions()==null || request.revisions().isEmpty()
                || request.revisions().size()>100 || request.expiresAt()==null || !request.expiresAt().isAfter(now)
                || request.expiresAt().isAfter(now.plusSeconds(60))) throw conflict();
        check(tenant,request.departmentId(),request.version());
        List<Object> args=new ArrayList<>(List.of(tenant,request.departmentId()));
        for (var id:request.revisions().keySet()) {
            if (!id.matches("[1-9][0-9]{0,18}")) throw conflict();
            args.add(id);
        }
        Map<String,String> numbers=new HashMap<>();
        db.query("SELECT e.id,e.revision,e.mobile "+ACTIVE+" AND "+ASSIGNED+" AND e.id IN ("+
                String.join(",",Collections.nCopies(args.size()-2,"?"))+")",r->{
            if (!Objects.equals(request.revisions().get(r.getString(1)),r.getLong(2))) throw conflict();
            numbers.put(r.getString(1),Objects.toString(r.getString(3),""));
        },args.toArray());
        if (!numbers.keySet().equals(request.revisions().keySet())) throw conflict();
        return new Numbers(numbers);
    }
}
