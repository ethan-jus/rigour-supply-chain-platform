package com.rigour.hr.infrastructure.persistence.repository;

import com.rigour.hr.api.v1.model.PayrollProrationPolicy;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.ApplyResult;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.SaveCommand;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.Template;
import com.rigour.hr.api.v1.model.PayrollSchemeBaseSalary;
import com.rigour.hr.application.port.out.HrPayrollSalaryTemplateStore;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcHrPayrollSalaryTemplateStore implements HrPayrollSalaryTemplateStore {
    private static final String SELECT_TEMPLATE = """
            SELECT t.id, t.family_id, t.version_no, t.department_id, t.name, t.role_code, t.salary_json
              FROM hr_payroll_salary_template_version t
            """;

    private static final String LATEST_VERSION = """
            NOT EXISTS (
                SELECT 1 FROM hr_payroll_salary_template_version newer
                 WHERE newer.tenant_id=t.tenant_id AND newer.family_id=t.family_id
                   AND newer.version_no>t.version_no
            )
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public JdbcHrPayrollSalaryTemplateStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public List<Template> list(String tenant, long departmentId) {
        return jdbc.query(
                SELECT_TEMPLATE + "WHERE t.tenant_id=? AND t.department_id=? AND " + LATEST_VERSION
                        + "ORDER BY t.role_code,t.name,t.id",
                (row, index) -> version(row).template(), tenant, departmentId);
    }

    @Override
    public Optional<Template> find(String tenant, String id) {
        return findVersion(tenant, id, false).map(Version::template);
    }

    private Optional<Version> findVersion(String tenant, String id, boolean latestOnly) {
        return jdbc.query(
                SELECT_TEMPLATE + "WHERE t.tenant_id=? AND t.id=?"
                        + (latestOnly ? " AND " + LATEST_VERSION : ""),
                (row, index) -> version(row), tenant, id).stream().findFirst();
    }

    @Override
    public Template save(String tenant, SaveCommand command, String actor) {
        String id = UUID.randomUUID().toString();
        String family = id;
        int version = 1;
        if (command.previousId() != null) {
            Version previous = findVersion(tenant, command.previousId(), true)
                    .orElseThrow(() -> conflict("薪资模板版本已变更，请刷新后重试"));
            if (!previous.template().departmentId().equals(command.departmentId())
                    || !previous.template().role().equals(command.role())) {
                throw new BusinessException(
                        ErrorCode.BAD_REQUEST, "新版本须保留模板的部门和人员身份", List.of());
            }
            family = previous.family();
            version = previous.template().version() + 1;
        }
        boolean duplicate = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM hr_payroll_salary_template_version t
                     WHERE t.tenant_id=? AND t.department_id=? AND t.role_code=? AND t.name=?
                       AND t.family_id<>? AND
                """ + LATEST_VERSION + ")", Boolean.class,
                tenant, command.departmentId(), command.role(), command.name(), family));
        if (duplicate) {
            throw conflict("该部门和人员身份已存在同名薪资模板");
        }

        var salary = new SharedSalary(command.baseSalary(), command.performanceBase(), command.proration(),
                command.allowanceVersionId());
        try {
            jdbc.update("""
                    INSERT INTO hr_payroll_salary_template_version
                        (tenant_id,id,family_id,version_no,department_id,name,role_code,salary_json,
                         created_by,created_time)
                    VALUES(?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))
                    """, tenant, id, family, version, command.departmentId(), command.name(),
                    command.role(), json.writeValueAsString(salary), actor);
        } catch (DuplicateKeyException e) {
            throw conflict("薪资模板已更新，请刷新后重试");
        }
        return new Template(id, command.departmentId(), command.name(), command.role(), version,
                command.baseSalary(), command.performanceBase(), command.proration(), command.allowanceVersionId());
    }

    @Override
    public Optional<Application> findApplication(String tenant, String requestId) {
        return jdbc.query("""
                SELECT request_digest, created_count, updated_count
                  FROM hr_payroll_salary_template_application
                 WHERE tenant_id=? AND request_id=?
                """, (row, index) -> new Application(row.getString("request_digest"),
                        new ApplyResult(row.getInt("created_count"), row.getInt("updated_count"))),
                tenant, requestId).stream().findFirst();
    }

    @Override
    public void saveApplication(
            String tenant, String requestId, String templateId, String month, String digest,
            ApplyResult result, String actor) {
        jdbc.update("""
                INSERT INTO hr_payroll_salary_template_application
                    (tenant_id,request_id,template_version_id,payroll_month,request_digest,
                     created_count,updated_count,created_by,created_time)
                VALUES(?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))
                """, tenant, requestId, templateId, month, digest, result.created(), result.updated(), actor);
    }

    private Version version(ResultSet row) throws SQLException {
        SharedSalary salary = json.readValue(row.getString("salary_json"), SharedSalary.class);
        var template = new Template(row.getString("id"), row.getLong("department_id"),
                row.getString("name"), row.getString("role_code"), row.getInt("version_no"),
                salary.baseSalary(), salary.performanceBase(), salary.proration(), salary.allowanceVersionId());
        return new Version(row.getString("family_id"), template);
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message, List.of());
    }

    private record SharedSalary(
            PayrollSchemeBaseSalary baseSalary, BigDecimal performanceBase,
            PayrollProrationPolicy proration, String allowanceVersionId) {}

    private record Version(String family, Template template) {}
}
