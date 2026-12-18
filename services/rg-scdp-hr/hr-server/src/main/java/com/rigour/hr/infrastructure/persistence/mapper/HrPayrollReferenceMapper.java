package com.rigour.hr.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import com.rigour.hr.api.v1.model.PayrollCommissionPolicyView;
import com.rigour.hr.api.v1.model.PayrollDepartmentView;
import com.rigour.hr.api.v1.model.PayrollEmployeeView;
import com.rigour.hr.application.port.out.HrPayrollStore.SalaryTemplateAssignment;
import com.rigour.hr.infrastructure.persistence.entity.HrEmployeeEntity;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface HrPayrollReferenceMapper extends BaseMapper<HrEmployeeEntity> {
    // 只补齐有组织审计佐证的首任空窗。后续任职继续使用实际生效时间。
    String PAYROLL_ENTRY_DAY_START =
            "CONVERT_TZ(DATE(CONVERT_TZ(e.entry_date,'+00:00','+08:00')),'+08:00','+00:00')";

    String FIRST_ASSIGNMENT = """
NOT EXISTS (
    SELECT 1 FROM hr_employee_assignment earlier
    WHERE earlier.tenant_id=a.tenant_id AND earlier.employee_code=a.employee_code
      AND earlier.id != a.id AND a.effective_from >= earlier.effective_from
)
""";

    String REGISTRATION_TIME_UTC = """
registration.created_time BETWEEN a.effective_from AND TIMESTAMPADD(SECOND,10,a.effective_from)
""";

    // 这批历史名册的审计时间存为上海本地时间，任职记录仍按 UTC 存储。
    String LEGACY_ROSTER_REGISTRATION_TIME = """
(registration.event_type='EMPLOYEE_ROSTER_IMPORT'
 AND DATE(registration.created_time)='2026-09-16'
 AND DATE(registration.created_time)=DATE(TIMESTAMPADD(HOUR,8,a.effective_from))
 AND registration.created_time BETWEEN TIMESTAMPADD(HOUR,8,a.effective_from)
                                  AND TIMESTAMPADD(SECOND,10,TIMESTAMPADD(HOUR,8,a.effective_from)))
""";

    String PAYROLL_ASSIGNMENT_START_BEFORE_REGISTRATION = "CASE WHEN a.effective_from > " + PAYROLL_ENTRY_DAY_START + """

  AND (a.effective_to IS NOT NULL OR (e.employment_status='ACTIVE' AND a.department_id=e.department_id
       AND a.position_code=e.primary_position_code COLLATE utf8mb4_general_ci))
  AND
""" + FIRST_ASSIGNMENT + """
  AND 1 = (
      SELECT COUNT(*) FROM hr_organization_change registration
      WHERE registration.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
        AND registration.object_ref=e.employee_code COLLATE utf8mb4_general_ci
        AND registration.actor_id=a.actor_id COLLATE utf8mb4_general_ci
        AND registration.event_type IN ('EMPLOYEE_CREATE','EMPLOYEE_SOURCE_CREATE',
                                        'EMPLOYEE_ROSTER_IMPORT','EMPLOYEE_UPDATE')
        AND
""";

    String PAYROLL_ASSIGNMENT_START_BEFORE_CREATION = """
  )
  AND EXISTS (
      SELECT 1 FROM hr_organization_change creation
      JOIN hr_organization_change registration
        ON registration.tenant_id=creation.tenant_id AND registration.object_ref=creation.object_ref
      WHERE creation.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
        AND creation.object_ref=e.employee_code COLLATE utf8mb4_general_ci
        AND creation.event_type IN ('EMPLOYEE_CREATE','EMPLOYEE_SOURCE_CREATE','EMPLOYEE_ROSTER_IMPORT')
        AND registration.event_type IN ('EMPLOYEE_CREATE','EMPLOYEE_SOURCE_CREATE',
                                        'EMPLOYEE_ROSTER_IMPORT','EMPLOYEE_UPDATE')
        AND registration.actor_id=a.actor_id COLLATE utf8mb4_general_ci
        AND registration.version >= creation.version
        AND registration.created_time >= creation.created_time
        AND
""";

    String PAYROLL_ASSIGNMENT_START_AFTER_CREATION = """
        AND NOT EXISTS (
            SELECT 1 FROM hr_organization_change other
            WHERE other.tenant_id=creation.tenant_id AND other.object_ref=creation.object_ref
              AND other.id != creation.id
              AND (other.event_type IN ('EMPLOYEE_CREATE','EMPLOYEE_SOURCE_CREATE','EMPLOYEE_ROSTER_IMPORT')
                   OR (registration.version > other.version AND other.event_type LIKE 'EMPLOYEE%'))
        )
  )
THEN
""" + PAYROLL_ENTRY_DAY_START + " ELSE a.effective_from END";

    String PAYROLL_ASSIGNMENT_START_FOR_WRITE = PAYROLL_ASSIGNMENT_START_BEFORE_REGISTRATION
            + REGISTRATION_TIME_UTC + PAYROLL_ASSIGNMENT_START_BEFORE_CREATION
            + REGISTRATION_TIME_UTC + PAYROLL_ASSIGNMENT_START_AFTER_CREATION;

    String PAYROLL_ASSIGNMENT_START = PAYROLL_ASSIGNMENT_START_BEFORE_REGISTRATION
            + "(" + REGISTRATION_TIME_UTC + " OR " + LEGACY_ROSTER_REGISTRATION_TIME + ")\n"
            + PAYROLL_ASSIGNMENT_START_BEFORE_CREATION
            + "(" + REGISTRATION_TIME_UTC + " OR (registration.id=creation.id AND " + LEGACY_ROSTER_REGISTRATION_TIME + "))\n"
            + PAYROLL_ASSIGNMENT_START_AFTER_CREATION;

    String PAYROLL_ASSIGNMENT_OVERLAP = """
 AND (a.effective_to IS NULL OR a.effective_to > #{from})
 AND (#{until} > a.effective_from
      OR (#{until} > e.entry_date AND #{until} >
""" + PAYROLL_ASSIGNMENT_START + "))\n";

    String EMPLOYEE_SELECT = """
SELECT e.employee_code employeeCode,e.employee_name employeeName,e.department_id departmentId,d.department_name departmentName,
""";
    String EMPLOYEE_DETAILS = """
DATE(CONVERT_TZ(e.entry_date,'+00:00','+08:00')) entryDate,DATE(CONVERT_TZ(e.leave_date,'+00:00','+08:00')) leaveDate,e.payroll_category payrollCategory, e.revision, e.id, e.employment_status employmentStatus
FROM hr_employee e LEFT JOIN hr_department d ON d.tenant_id=e.tenant_id AND d.id=e.department_id
""";

    @Select(EMPLOYEE_SELECT + """
CASE WHEN d.deleted=0 AND d.status_code='ACTIVE' AND EXISTS (
    SELECT 1 FROM hr_department_closure c JOIN hr_department root
      ON root.tenant_id=c.tenant_id AND root.id=c.ancestor_id
    WHERE c.tenant_id=d.tenant_id AND c.descendant_id=d.id AND root.id<>d.id
      AND root.department_name='销售部' AND root.status_code='ACTIVE' AND root.deleted=0
) THEN d.department_name END cityName,
""" + EMPLOYEE_DETAILS + "${ew.customSqlSegment}")
    List<PayrollEmployeeView> employees(@Param(Constants.WRAPPER) Wrapper<?> query);

    // 下级部门员工也属于所选费用归属。仅通过管辖规则入选的负责人不匹配此关联。
    @Select(EMPLOYEE_SELECT + "expense_scope.department_name cityName, " + EMPLOYEE_DETAILS + """
LEFT JOIN (
    SELECT dc.tenant_id,dc.descendant_id,scope_dept.department_name
      FROM hr_department_closure dc JOIN hr_department scope_dept
        ON scope_dept.tenant_id=dc.tenant_id AND scope_dept.id=dc.ancestor_id
     WHERE scope_dept.department_code=#{cityCode} AND scope_dept.deleted=0 AND scope_dept.status_code='ACTIVE'
) expense_scope ON expense_scope.tenant_id=e.tenant_id AND expense_scope.descendant_id=e.department_id
${ew.customSqlSegment}
""")
    List<PayrollEmployeeView> expenseEmployees(
            @Param(Constants.WRAPPER) Wrapper<?> query, @Param("cityCode") String cityCode);

    @Select("SELECT e.primary_position_name_snapshot FROM hr_employee e ${ew.customSqlSegment}")
    String employeePositionName(@Param(Constants.WRAPPER) Wrapper<?> query);

    @Select(
            """
SELECT e.payroll_category payrollCategory,e.regularized,e.regularization_date regularizationDate,
       p.regular_salary regularSalary,p.probation_salary probationSalary,e.salary_effective_from effectiveFrom
FROM hr_employee e LEFT JOIN hr_employee_profile p ON p.tenant_id=e.tenant_id AND p.employee_id=e.id
WHERE e.tenant_id=#{tenant} AND e.employee_code=#{employee} AND e.deleted=0
""")
    com.rigour.hr.api.v1.model.PayrollSalarySourceView salarySource(
            @Param("tenant") String tenant, @Param("employee") String employee);

    @Select(
            "SELECT DISTINCT department_id FROM hr_employee_assignment WHERE tenant_id=#{tenant} AND"
                + " employee_code=#{employee} AND effective_from<#{until} AND (effective_to IS NULL"
                + " OR effective_to>#{from})")
    List<Long> departmentsAt(
            @Param("tenant") String tenant,
            @Param("employee") String employee,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    @Select(
            """
SELECT DISTINCT a.department_id
FROM hr_employee e
JOIN hr_employee_assignment a ON a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
 AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
WHERE e.tenant_id=#{tenant} AND e.employee_code=#{employee} AND e.deleted=0
""" + PAYROLL_ASSIGNMENT_OVERLAP)
    List<Long> payrollDepartmentsAt(
            @Param("tenant") String tenant,
            @Param("employee") String employee,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    record DepartmentOnDate(String employeeCode, LocalDate businessDate, Long departmentId,
                            int departmentCount, boolean leftBeforeDate, boolean beforeEntryDate) {}

    @Select("""
            SELECT requested.employee_code AS employeeCode, requested.business_date AS businessDate,
                   CASE WHEN COUNT(DISTINCT a.department_id)=1 THEN MAX(a.department_id) END AS departmentId,
                   COUNT(DISTINCT a.department_id) AS departmentCount,
                   IF(e.employment_status='LEFT' AND e.leave_date < TIMESTAMPADD(HOUR,-8,requested.business_date),
                      TRUE, FALSE) AS leftBeforeDate,
                   IF(e.entry_date >= TIMESTAMPADD(HOUR,16,requested.business_date),TRUE,FALSE) AS beforeEntryDate
            FROM JSON_TABLE(#{requestedJson}, '$[*]' COLUMNS (
                employee_code VARCHAR(64) PATH '$.employeeCode',
                business_date DATE PATH '$.date'
            )) requested
            JOIN hr_employee e ON e.tenant_id=#{tenant} AND e.deleted=0
              AND e.employee_code=CONVERT(requested.employee_code USING utf8mb4) COLLATE utf8mb4_general_ci
            LEFT JOIN hr_employee_assignment a ON a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
              AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
              AND (a.effective_to IS NULL OR a.effective_to > TIMESTAMPADD(HOUR,-8,requested.business_date))
              AND (TIMESTAMPADD(HOUR,16,requested.business_date) > a.effective_from
                OR (TIMESTAMPADD(HOUR,16,requested.business_date) > e.entry_date
                  AND TIMESTAMPADD(HOUR,16,requested.business_date) >
            """ + PAYROLL_ASSIGNMENT_START + """
                ))
            GROUP BY requested.employee_code, requested.business_date, e.employment_status, e.leave_date, e.entry_date
            """)
    List<DepartmentOnDate> payrollDepartmentsOnDates(
            @Param("tenant") String tenant, @Param("requestedJson") String requestedJson);

    record DepartmentOnInstant(String employeeCode, LocalDateTime orderAtUtc, long departmentId) {}

    /** 与订单登记归属一致，只允许一个覆盖准确下单时刻的任职区间。 */
    @Select("""
            SELECT requested.employee_code AS employeeCode,requested.order_at_utc AS orderAtUtc,
                   MIN(a.department_id) AS departmentId
            FROM JSON_TABLE(#{requestedJson}, '$[*]' COLUMNS (
                employee_code VARCHAR(64) PATH '$.employeeCode',
                order_at_utc DATETIME(6) PATH '$.orderAtUtc'
            )) requested
            JOIN hr_employee e ON e.tenant_id=#{tenant} AND e.deleted=0
              AND e.employee_code=CONVERT(requested.employee_code USING utf8mb4) COLLATE utf8mb4_general_ci
            JOIN hr_employee_assignment a ON a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
              AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
              AND a.effective_from <= requested.order_at_utc
              AND (a.effective_to IS NULL OR a.effective_to > requested.order_at_utc)
            GROUP BY requested.employee_code,requested.order_at_utc
            HAVING COUNT(*)=1
            """)
    List<DepartmentOnInstant> payrollDepartmentsOnInstants(
            @Param("tenant") String tenant, @Param("requestedJson") String requestedJson);

    record CommissionRosterDepartmentOnDate(String employeeCode, LocalDate businessDate, long departmentId,
                                           String sourceCity) {}

    /** 历史提成专用。原名册城市待订单城市独立校验，无任职员工的其他人事查询不采用此结果。 */
    @Select("""
            WITH roster AS (
                SELECT request.employee_code, request.business_date, e.tenant_id,
                       DATE(CONVERT_TZ(e.entry_date,'+00:00','+08:00')) AS entry_day,
                       DATE(CONVERT_TZ(e.leave_date,'+00:00','+08:00')) AS leave_day,
                       DATE(CONVERT_TZ(e.source_created_at,'+00:00','+08:00')) AS source_entry_day,
                       NULLIF(TRIM(JSON_UNQUOTE(JSON_EXTRACT(e.source_payload_json,'$."城市"'))),'') AS source_city,
                       TRIM(JSON_UNQUOTE(JSON_EXTRACT(e.source_payload_json,'$."入职日期"'))) AS hire_serial,
                       NULLIF(NULLIF(TRIM(JSON_UNQUOTE(JSON_EXTRACT(e.source_payload_json,'$."离职日期"'))),''),'null') AS leave_serial
                FROM JSON_TABLE(#{requestedJson}, '$[*]' COLUMNS (
                    employee_code VARCHAR(64) PATH '$.employeeCode',
                    business_date DATE PATH '$.date'
                )) request
                JOIN hr_employee e ON e.tenant_id=#{tenant} AND e.deleted=0
                  AND e.employee_code=CONVERT(request.employee_code USING utf8mb4) COLLATE utf8mb4_general_ci
                WHERE e.source_system='FEISHU' AND e.employment_status='LEFT'
                  AND JSON_TYPE(JSON_EXTRACT(e.source_payload_json,'$."城市"'))='STRING'
                  AND NOT EXISTS (
                    SELECT 1 FROM hr_employee_assignment a WHERE a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
                      AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
                  )
                  AND EXISTS (
                    SELECT 1 FROM hr_organization_change creation
                    WHERE creation.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
                      AND creation.object_ref=e.employee_code COLLATE utf8mb4_general_ci
                      AND creation.event_type='EMPLOYEE_ROSTER_IMPORT' AND DATE(creation.created_time)='2026-09-16'
                      AND NOT EXISTS (
                        SELECT 1 FROM hr_organization_change other
                        WHERE other.tenant_id=creation.tenant_id AND other.object_ref=creation.object_ref
                          AND other.id<>creation.id
                          AND (other.event_type IN ('EMPLOYEE_CREATE','EMPLOYEE_SOURCE_CREATE',
                                                    'EMPLOYEE_ROSTER_IMPORT','EMPLOYEE_SOURCE_UPDATE')
                               OR (other.version < creation.version AND other.event_type LIKE 'EMPLOYEE%'))
                      )
                  )
            )
            SELECT roster.employee_code AS employeeCode, roster.business_date AS businessDate,
                   MIN(d.id) AS departmentId, MIN(roster.source_city) AS sourceCity
            FROM roster JOIN hr_department d ON d.tenant_id=roster.tenant_id COLLATE utf8mb4_general_ci
              AND TRIM(TRAILING '市' FROM TRIM(d.department_name))=
                  TRIM(TRAILING '市' FROM roster.source_city) COLLATE utf8mb4_general_ci
            WHERE roster.entry_day=roster.source_entry_day
              AND roster.business_date BETWEEN roster.entry_day AND roster.leave_day
              AND roster.entry_day <= '2026-09-16'
              AND DATEDIFF(roster.entry_day,'1899-12-30')=CASE
                  WHEN REGEXP_LIKE(roster.hire_serial,'^[0-9]{1,5}([.]0{1,6})?$','c')
                  THEN CAST(roster.hire_serial AS DECIMAL(12,6)) END
              AND (roster.leave_serial IS NULL OR DATEDIFF(roster.leave_day,'1899-12-30')=CASE
                  WHEN REGEXP_LIKE(roster.leave_serial,'^[0-9]{1,5}([.]0{1,6})?$','c')
                  THEN CAST(roster.leave_serial AS DECIMAL(12,6)) END)
            GROUP BY roster.employee_code, roster.business_date
            HAVING COUNT(*)=1 AND MAX(d.deleted)=0 AND MAX(d.status_code)='ACTIVE'
            """)
    List<CommissionRosterDepartmentOnDate> commissionRosterDepartmentDates(
            @Param("tenant") String tenant, @Param("requestedJson") String requestedJson);

    @Select(
            """
<script>
SELECT e.employee_code employeeCode,
       COALESCE(i.department_override_id, CASE WHEN COUNT(DISTINCT a.department_id)=1 THEN MAX(a.department_id) ELSE NULL END) departmentId
FROM hr_employee e
LEFT JOIN hr_payroll_input i ON i.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci AND i.employee_code=e.employee_code COLLATE utf8mb4_general_ci AND i.payroll_month=#{month}
LEFT JOIN hr_employee_assignment a ON a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
""" + PAYROLL_ASSIGNMENT_OVERLAP + """
WHERE e.tenant_id=#{tenant} AND e.deleted=0 AND e.employee_code IN
<foreach collection="employees" item="code" open="(" separator="," close=")">#{code}</foreach>
GROUP BY e.employee_code,i.department_override_id
</script>
""")
    List<com.rigour.hr.application.model.PayrollPreparationDepartment> preparationDepartments(
            @Param("tenant") String tenant,
            @Param("employees") List<String> employees,
            @Param("month") String month,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    @Select("""
<script>
SELECT a.employee_code employeeCode, a.department_id departmentId,
       a.position_name_snapshot positionName,
""" + PAYROLL_ASSIGNMENT_START + """
       payrollFromUtc, a.effective_to untilUtc
FROM hr_employee e
JOIN hr_employee_assignment a ON a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
 AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
WHERE e.tenant_id=#{tenant} AND e.deleted=0 AND e.employee_code IN
<foreach collection="employees" item="code" open="(" separator="," close=")">#{code}</foreach>
""" + PAYROLL_ASSIGNMENT_OVERLAP + """
ORDER BY a.employee_code, payrollFromUtc, a.id
</script>
""")
    List<SalaryTemplateAssignment> salaryTemplateAssignments(
            @Param("tenant") String tenant,
            @Param("employees") List<String> employees,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    @Select(
            "SELECT id,parent_id parentId,department_name name,sort_order sortOrder FROM"
                + " hr_department WHERE tenant_id=#{tenant} AND deleted=0 AND status_code='ACTIVE'"
                + " ORDER BY sort_order,id")
    List<PayrollDepartmentView> departments(@Param("tenant") String tenant);

    @Select(
            "SELECT policy_code code,policy_name name,method_code methodCode,sales_rate"
                + " salesRate,manager_rate managerRate FROM hr_commission_policy ORDER BY ordinal")
    List<PayrollCommissionPolicyView> policies();
}
