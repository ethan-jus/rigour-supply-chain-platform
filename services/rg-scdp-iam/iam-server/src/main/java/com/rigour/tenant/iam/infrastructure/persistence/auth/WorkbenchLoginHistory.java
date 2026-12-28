package com.rigour.tenant.iam.infrastructure.persistence.auth;

import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation;
import com.rigour.tenant.iam.application.port.out.WorkbenchLoginReader;
import java.time.LocalDate;
import com.rigour.tenant.iam.infrastructure.persistence.UuidBinaryCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@Repository
public class WorkbenchLoginHistory implements WorkbenchLoginReader {
    private final JdbcTemplate jdbc;
    public WorkbenchLoginHistory(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public List<Login> read(UUID tenant, String employeeCode, LocalDate date) {
        var midnight = date.atStartOfDay(ZoneId.of("Asia/Shanghai"));
        return jdbc.query("""
                SELECT s.issued_at,s.client_fingerprint_hash
                FROM iam_auth_session s JOIN iam_application a ON a.app_code='SUPPLY_CHAIN'
                WHERE s.tenant_id=? AND s.principal_scope='TENANT' AND s.client_type='NATIVE_APP'
                  AND s.issued_at>=? AND s.issued_at<?
                  AND (EXISTS (SELECT 1 FROM iam_app_employee_binding_history h
                         WHERE h.tenant_id=s.tenant_id AND h.user_id=s.principal_id AND h.application_id=a.id
                           AND h.employee_code=? AND h.effective_from<=s.issued_at AND (h.effective_to IS NULL OR h.effective_to>s.issued_at))
                    OR EXISTS (SELECT 1 FROM iam_app_employee_binding b
                         WHERE b.tenant_id=s.tenant_id AND b.user_id=s.principal_id AND b.application_id=a.id
                           AND b.employee_code=? AND b.updated_at<=s.issued_at))
                ORDER BY s.issued_at DESC,s.id
                """, (r,n)->new Login(r.getTimestamp(1).toInstant(),WorkbenchInstallation.number(tenant,r.getBytes(2))),
                UuidBinaryCodec.encode(tenant),Timestamp.from(midnight.toInstant()),Timestamp.from(midnight.plusDays(1).toInstant()),
                employeeCode,employeeCode);
    }
}
