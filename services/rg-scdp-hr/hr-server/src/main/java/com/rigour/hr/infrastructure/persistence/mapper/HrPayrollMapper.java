package com.rigour.hr.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.rigour.hr.api.v1.model.PayrollInputCommand;
import com.rigour.hr.infrastructure.persistence.entity.HrPayrollEntity;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;

@Mapper
public interface HrPayrollMapper extends BaseMapper<HrPayrollEntity> {
    @Insert("INSERT IGNORE INTO hr_payroll_guard(tenant_id,version) VALUES(#{tenant},0)")
    void ensureGuard(@Param("tenant") String tenant);

    @Select("SELECT version FROM hr_payroll_guard WHERE tenant_id=#{tenant} FOR UPDATE")
    Long lock(@Param("tenant") String tenant);

    @Select("SELECT COALESCE((SELECT version FROM hr_payroll_guard WHERE tenant_id=#{tenant}),0)")
    String analyticsVersion(@Param("tenant") String tenant);

    @Update("UPDATE hr_payroll_guard SET version=version+1 WHERE tenant_id=#{tenant}")
    int advanceAnalyticsVersion(@Param("tenant") String tenant);

    @Select(
            "SELECT revision,base_override baseOverride,performance_override"
                + " performanceOverride,deduction,reason,allowance_override allowanceOverride,"
                + " department_override_id departmentOverrideId FROM hr_payroll_input WHERE"
                + " tenant_id=#{tenant} AND employee_code=#{employee} AND payroll_month=#{month}")
    PayrollInputCommand input(
            @Param("tenant") String tenant,
            @Param("employee") String employee,
            @Param("month") String month);

    @Insert(
            """
INSERT INTO hr_payroll_input(tenant_id,employee_code,payroll_month,base_override,performance_override,deduction,reason,allowance_override,department_override_id,updated_by)
VALUES(#{tenant},#{employee},#{month},#{command.baseOverride},#{command.performanceOverride},#{command.deduction},#{command.reason},#{command.allowanceOverride},#{command.departmentOverrideId},#{actor})
ON DUPLICATE KEY UPDATE base_override=VALUES(base_override),performance_override=VALUES(performance_override),deduction=VALUES(deduction),
reason=VALUES(reason),allowance_override=VALUES(allowance_override),department_override_id=VALUES(department_override_id),revision=revision+1,updated_by=VALUES(updated_by),updated_time=UTC_TIMESTAMP(6)
""")
    void saveInput(
            @Param("tenant") String tenant,
            @Param("employee") String employee,
            @Param("month") String month,
            @Param("command") PayrollInputCommand command,
            @Param("actor") String actor);

    @Select(
            "SELECT CONCAT(source_line_id,'|',recipient_role_code) FROM"
                    + " hr_payroll_commission_release WHERE tenant_id=#{tenant}")
    List<String> released(@Param("tenant") String tenant);

    @Select("""
            SELECT CONCAT(r.source_line_id,'|',r.recipient_role_code)
            FROM hr_payroll_commission_release r
            WHERE r.tenant_id=#{tenant}
              AND NOT EXISTS (
                SELECT 1 FROM hr_payroll p
                WHERE p.tenant_id=r.tenant_id AND p.id=r.payroll_id
                  AND p.employee_code=#{employee} AND p.payroll_month=#{month}
                  AND p.status_code IN ('CONFIRMED','PAID')
              )
            """)
    List<String> releasedForCalculation(
            @Param("tenant") String tenant,
            @Param("employee") String employee,
            @Param("month") String month);

    @Select("""
            <script>
            SELECT DISTINCT settlement.source_id
            FROM hr_payroll p
            JOIN JSON_TABLE(
                CASE WHEN JSON_TYPE(JSON_EXTRACT(p.calculation_json, '$.settledOrders'))='ARRAY'
                     THEN JSON_EXTRACT(p.calculation_json, '$.settledOrders')
                     ELSE COALESCE(JSON_EXTRACT(p.calculation_json, '$.performanceDetail.sources'), JSON_ARRAY())
                END, '$[*]' COLUMNS (
                source_id VARCHAR(80) PATH '$.sourceId',
                evidence_kind VARCHAR(24) PATH '$.kind',
                payment_owner_code VARCHAR(64) PATH '$.paymentOwnerCode'
            )) settlement ON settlement.evidence_kind='FULLY_PAID'
            WHERE p.tenant_id=#{tenant} AND p.status_code IN ('CONFIRMED','PAID')
              AND (p.employee_code != #{employee} OR p.payroll_month != #{month})
              AND (JSON_UNQUOTE(JSON_EXTRACT(p.calculation_json, '$.scheme.scheme.definition.role'))='SALES'
                   OR NULLIF(TRIM(settlement.payment_owner_code),'') IS NOT NULL)
              AND settlement.source_id IN
              <foreach collection="collectionSourceIds" item="id" open="(" separator="," close=")">
                  #{id}
              </foreach>
            </script>
            """)
    List<String> lockedSalesSettlementIds(
            @Param("tenant") String tenant,
            @Param("employee") String employee,
            @Param("month") String month,
            @Param("collectionSourceIds") List<String> collectionSourceIds);

    record LockedSettlementReference(String employeeCode, String sourceId) {}

    @Select("""
            SELECT DISTINCT requested.employee_code AS employeeCode, requested.source_id AS sourceId
            FROM hr_payroll p
            JOIN JSON_TABLE(
                CASE WHEN JSON_TYPE(JSON_EXTRACT(p.calculation_json, '$.settledOrders'))='ARRAY'
                     THEN JSON_EXTRACT(p.calculation_json, '$.settledOrders')
                     ELSE COALESCE(JSON_EXTRACT(p.calculation_json, '$.performanceDetail.sources'), JSON_ARRAY())
                END, '$[*]' COLUMNS (
                source_id VARCHAR(80) PATH '$.sourceId',
                evidence_kind VARCHAR(24) PATH '$.kind',
                payment_owner_code VARCHAR(64) PATH '$.paymentOwnerCode'
            )) settlement ON settlement.evidence_kind='FULLY_PAID'
            JOIN JSON_TABLE(#{requestedJson}, '$[*]' COLUMNS (
                employee_code VARCHAR(64) PATH '$.employeeCode',
                source_id VARCHAR(200) PATH '$.sourceId'
            )) requested ON requested.source_id = settlement.source_id
                AND (p.employee_code != CONVERT(requested.employee_code USING utf8mb4) COLLATE utf8mb4_general_ci
                    OR p.payroll_month != #{month})
            WHERE p.tenant_id=#{tenant} AND p.status_code IN ('CONFIRMED','PAID')
              AND (JSON_UNQUOTE(JSON_EXTRACT(p.calculation_json, '$.scheme.scheme.definition.role'))='SALES'
                   OR NULLIF(TRIM(settlement.payment_owner_code),'') IS NOT NULL)
            """)
    List<LockedSettlementReference> lockedSalesSettlementBatch(
            @Param("tenant") String tenant, @Param("month") String month,
            @Param("requestedJson") String requestedJson);

    @Select("""
            SELECT DISTINCT requested.employee_code AS employeeCode,
                            CONCAT(r.source_line_id,'|',r.recipient_role_code) AS sourceId
            FROM JSON_TABLE(#{requestedJson}, '$[*]' COLUMNS (
                employee_code VARCHAR(64) PATH '$.employeeCode',
                source_id VARCHAR(200) PATH '$.sourceId'
            )) requested
            JOIN hr_payroll_commission_release r
              ON r.tenant_id=#{tenant}
              AND r.source_line_id = CONVERT(requested.source_id USING utf8mb4) COLLATE utf8mb4_general_ci
            WHERE NOT EXISTS (
                SELECT 1 FROM hr_payroll p
                WHERE p.tenant_id=r.tenant_id AND p.id=r.payroll_id
                  AND p.employee_code=CONVERT(requested.employee_code USING utf8mb4) COLLATE utf8mb4_general_ci
                  AND p.payroll_month=#{month} AND p.status_code IN ('CONFIRMED','PAID')
            )
            """)
    List<LockedSettlementReference> releasedForCalculationBatch(
            @Param("tenant") String tenant, @Param("month") String month,
            @Param("requestedJson") String requestedJson);

    @Insert(
            "INSERT INTO"
                + " hr_payroll_commission_release(tenant_id,source_line_id,recipient_role_code,payroll_id,amount)"
                + " VALUES(#{tenant},#{line},#{role},#{payroll},#{amount})")
    void release(
            @Param("tenant") String tenant,
            @Param("line") String line,
            @Param("role") String role,
            @Param("payroll") String payroll,
            @Param("amount") BigDecimal amount);
}
