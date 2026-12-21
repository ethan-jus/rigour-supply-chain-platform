package com.rigour.hr.infrastructure.persistence.repository;

import static com.rigour.hr.infrastructure.persistence.repository.HrPayrollPersistenceSupport.*;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrPayrollStore;
import com.rigour.hr.application.port.out.PayrollPaymentAttachmentStore;
import com.rigour.hr.infrastructure.persistence.entity.*;
import com.rigour.hr.infrastructure.persistence.mapper.*;
import com.rigour.shared.core.api.ErrorCode;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 工资规则及月度核算仓储；所有更新均带租户和版本条件。 */
@Repository
public class MybatisPlusHrPayrollRepository implements HrPayrollStore {
    private static final int PAYROLL_READ_BATCH_SIZE = 200;
    private static final String WORKSPACE_CALCULATION = """
            JSON_OBJECT(
                'calculation', JSON_OBJECT(
                    'baseSalary', JSON_EXTRACT(calculation_json, '$.baseSalary'),
                    'performance', JSON_EXTRACT(calculation_json, '$.performance'),
                    'commission', JSON_EXTRACT(calculation_json, '$.commission'),
                    'allowance', JSON_EXTRACT(calculation_json, '$.allowance'),
                    'deduction', JSON_EXTRACT(calculation_json, '$.deduction'),
                    'grossPay', JSON_EXTRACT(calculation_json, '$.grossPay'),
                    'netPay', JSON_EXTRACT(calculation_json, '$.netPay'),
                    'correctionAmount', JSON_EXTRACT(calculation_json, '$.correctionAmount'),
                    'issues', JSON_EXTRACT(calculation_json, '$.issues')
                ),
                'payrollRole', JSON_EXTRACT(calculation_json, '$.scheme.scheme.definition.role'),
                'formerSettlement', JSON_EXTRACT(calculation_json, '$.formerSettlement'),
                'released', IF(JSON_EXTRACT(calculation_json, '$.formerSettlement') = CAST('true' AS JSON),
                    JSON_EXTRACT(calculation_json, '$.details[*].released'), NULL),
                'corrections', IF(JSON_EXTRACT(calculation_json, '$.formerSettlement') = CAST('true' AS JSON),
                    JSON_EXTRACT(calculation_json, '$.corrections'), NULL)
            ) AS calculation_json
            """;

    private record WorkspaceCalculation(
            PayrollListItemView.Calculation calculation, String payrollRole, Boolean formerSettlement,
            List<BigDecimal> released, List<WorkspaceCorrection> corrections) {
        private boolean exemptAttendance() {
            return Boolean.TRUE.equals(formerSettlement)
                    && ((released != null && released.stream().anyMatch(amount -> amount != null && amount.signum() != 0))
                    || (corrections != null && corrections.stream().anyMatch(c -> "ACTIVE".equals(c.statusCode())
                            && c.amount() != null && c.amount().signum() != 0)));
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record WorkspaceCorrection(String statusCode, BigDecimal amount) {}

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.hr.application.port.out.HrAuditActorNameResolver auditNames;
    private String creationActorName(String tenant, String actor) {
        return auditNames == null ? null : auditNames.resolve(tenant, actor);
    }
    private final HrPayrollMapper mapper;
    private final HrPayrollRuleMapper ruleMapper;
    private final HrPayrollReferenceMapper references;
    private final HrPayrollPersistenceSupport support;
    private final ObjectMapper json;
    private final HrDataScope scope;
    private final HrPayrollPaymentMapper paymentMapper;
    private final HrPayrollCorrectionMapper correctionMapper;
    private final HrPayrollCommissionReleaseMapper releaseMapper;
    private PayrollPaymentAttachmentStore paymentAttachments;

    @org.springframework.beans.factory.annotation.Autowired
    void setPaymentAttachments(PayrollPaymentAttachmentStore attachments) {
        this.paymentAttachments = attachments;
    }

    public MybatisPlusHrPayrollRepository(
            HrPayrollMapper mapper,
            HrPayrollRuleMapper ruleMapper,
            HrPayrollReferenceMapper references,
            HrPayrollPersistenceSupport support,
            ObjectMapper json,
            HrDataScope scope,
            HrPayrollPaymentMapper paymentMapper,
            HrPayrollCorrectionMapper correctionMapper,
            HrPayrollCommissionReleaseMapper releaseMapper) {
        this.mapper = mapper;
        this.ruleMapper = ruleMapper;
        this.references = references;
        this.support = support;
        this.json = json;
        this.scope = scope;
        this.paymentMapper = paymentMapper;
        this.correctionMapper = correctionMapper;
        this.releaseMapper = releaseMapper;
    }

    @Override
    public void lock(String tenant) {
        support.lock(tenant);
    }

    private QueryWrapper<HrEmployeeEntity> employeeQuery(String tenant, String action) {
        var q = new QueryWrapper<HrEmployeeEntity>().eq("e.tenant_id", tenant).eq("e.deleted", 0);
        var p = scope.employeePredicate(action, "e.");
        bind(q, p.sql(), p.args());
        return q;
    }

    @Override
    public List<PayrollEmployeeView> employees(String tenant, String action) {
        var rows =
                references.employees(
                        employeeQuery(tenant, action)
                                .orderByAsc("e.employee_code")
                                .last("LIMIT 20001"));
        if (rows.size() > 20000) throw error(ErrorCode.BAD_REQUEST, "员工数量超过上限，请缩小权限范围");
        return rows;
    }

    @Override
    public List<PayrollEmployeeView> expenseEmployees(
            String tenant, String action, String cityCode, String cityName, LocalDate at) {
        // 费用选人取经营部门及下级部门，另保留有有效管辖记录的负责人。
        var managers =
                ruleMapper
                        .selectList(
                                new QueryWrapper<HrPayrollRuleEntity>()
                                        .eq("tenant_id", tenant)
                                        .eq("kind_code", "CITY_MANAGER")
                                        .eq("enabled", true)
                                        .le("effective_from", at)
                                        .and(
                                                q ->
                                                        q.isNull("effective_to")
                                                                .or()
                                                                .ge("effective_to", at)))
                        .stream()
                        .filter(
                                r ->
                                        cityCode.equals(
                                                json.readTree(r.getDataJson())
                                                        .path("cityCode")
                                                        .asText()))
                        .map(HrPayrollRuleEntity::getEmployeeCode)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
        var query = employeeQuery(tenant, action);
        query.and(
                q -> {
                    q.isNotNull("expense_scope.descendant_id");
                    if (!managers.isEmpty()) q.or().in("e.employee_code", managers);
                });
        var rows = references.expenseEmployees(
                query.orderByAsc("e.employee_code").last("LIMIT 20001"), cityCode);
        if (rows.size() > 20000) throw error(ErrorCode.BAD_REQUEST, "员工数量超过上限，请缩小权限范围");
        return rows;
    }

    @Override
    public PayrollEmployeeView employee(String tenant, String code, String action) {
        return references
                .employees(employeeQuery(tenant, action).eq("e.employee_code", code))
                .stream()
                .findFirst()
                .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "员工不存在或无权限"));
    }

    @Override
    public Map<String, PayrollEmployeeView> employees(
            String tenant, Collection<String> codes, String action) {
        var requested = Set.copyOf(codes);
        var result = employeesInScope(tenant, requested, action);
        if (!result.keySet().equals(requested)) throw error(ErrorCode.NOT_FOUND, "员工不存在或无权限");
        return result;
    }

    @Override
    public Map<String, PayrollEmployeeView> employeesInScope(
            String tenant, Collection<String> codes, String action) {
        if (codes.isEmpty()) return Map.of();
        return references.employees(employeeQuery(tenant, action).in("e.employee_code", codes))
                .stream().collect(Collectors.toUnmodifiableMap(PayrollEmployeeView::employeeCode, e -> e));
    }

    @Override
    public String employeePositionName(String tenant, String code, String action) {
        // 与保存处于同一事务，避免核验后员工岗位被并发改成普通销售。
        return references.employeePositionName(
                employeeQuery(tenant, action).eq("e.employee_code", code).last("FOR UPDATE"));
    }

    @Override
    public com.rigour.hr.api.v1.model.PayrollSalarySourceView salarySource(
            String tenant, String employee) {
        // 调用前已通过 employee(tenant, employee, action) 校验该员工的数据范围。
        return references.salarySource(tenant, employee);
    }

    @Override
    public Long departmentAt(String tenant, String employee, LocalDate date) {
        var rows =
                references.departmentsAt(
                        tenant,
                        employee,
                        date.atStartOfDay().minusHours(8),
                        date.plusDays(1).atStartOfDay().minusHours(8));
        return rows.size() == 1 ? rows.getFirst() : null;
    }

    @Override
    public Set<Long> departmentsDuring(
            String tenant, String employee, LocalDate from, LocalDate to) {
        return new HashSet<>(
                references.departmentsAt(
                        tenant,
                        employee,
                        from.atStartOfDay().minusHours(8),
                        to.plusDays(1).atStartOfDay().minusHours(8)));
    }

    @Override
    public Long payrollDepartmentAt(String tenant, String employee, LocalDate date) {
        var departments = payrollDepartmentsDuring(tenant, employee, date, date);
        return departments.size() == 1 ? departments.iterator().next() : null;
    }

    @Override
    public Map<DepartmentDate, Long> payrollDepartmentsAt(String tenant, Collection<DepartmentDate> dates) {
        return payrollDepartmentEvidenceAt(tenant, dates).entrySet().stream()
                .filter(entry -> entry.getValue().departmentId() != null)
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().departmentId()));
    }

    @Override
    public Map<DepartmentDate, DepartmentEvidence> payrollDepartmentEvidenceAt(
            String tenant, Collection<DepartmentDate> dates) {
        if (dates.isEmpty()) return Map.of();
        return references.payrollDepartmentsOnDates(tenant, departmentDatesJson(dates)).stream()
                .collect(Collectors.toUnmodifiableMap(
                        row -> new DepartmentDate(row.employeeCode(), row.businessDate()),
                        row -> new DepartmentEvidence(row.departmentId(), row.departmentCount(), row.leftBeforeDate(),
                                row.beforeEntryDate())));
    }

    private static final java.time.format.DateTimeFormatter ORDER_TIMESTAMP_SQL =
            java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS");

    @Override
    public Map<DepartmentInstant, Long> payrollDepartmentsAtOrderTime(String tenant, Collection<DepartmentInstant> instants) {
        if (instants.isEmpty()) return Map.of();
        var requested = instants.stream().distinct()
                .map(key -> Map.of("employeeCode", key.employeeCode(), "orderAtUtc", key.orderAtUtc().format(ORDER_TIMESTAMP_SQL)))
                .toList();
        return references.payrollDepartmentsOnInstants(tenant, json.writeValueAsString(requested)).stream()
                .collect(Collectors.toUnmodifiableMap(row -> new DepartmentInstant(row.employeeCode(), row.orderAtUtc()),
                        HrPayrollReferenceMapper.DepartmentOnInstant::departmentId));
    }

    @Override
    public Map<DepartmentDate, CommissionRosterDepartment> commissionRosterDepartments(
            String tenant, Collection<DepartmentDate> orderDates) {
        if (orderDates.isEmpty()) return Map.of();
        return references.commissionRosterDepartmentDates(tenant, departmentDatesJson(orderDates)).stream()
                .collect(Collectors.toUnmodifiableMap(
                        row -> new DepartmentDate(row.employeeCode(), row.businessDate()),
                        row -> new CommissionRosterDepartment(row.departmentId(), row.sourceCity())));
    }

    private String departmentDatesJson(Collection<DepartmentDate> dates) {
        return json.writeValueAsString(dates.stream().distinct()
                .map(date -> Map.of("employeeCode", date.employeeCode(), "date", date.date().toString()))
                .toList());
    }

    @Override
    public List<SalaryTemplateAssignment> salaryTemplateAssignments(
            String tenant, List<String> codes, LocalDate from, LocalDate until) {
        if (codes.isEmpty()) return List.of();
        return references.salaryTemplateAssignments(
                tenant, codes, from.atStartOfDay().minusHours(8), until.atStartOfDay().minusHours(8));
    }

    @Override
    public Set<String> lockedSalaryTemplateEmployees(String tenant, String month, List<String> codes) {
        if (codes.isEmpty()) return Set.of();
        return Set.copyOf(mapper.<String>selectObjs(new QueryWrapper<HrPayrollEntity>()
                .select("employee_code")
                .eq("tenant_id", tenant)
                .eq("payroll_month", month)
                .in("employee_code", codes)
                .in("status_code", "CONFIRMED", "PAID")));
    }

    @Override
    public Set<Long> payrollDepartmentsDuring(
            String tenant, String employee, LocalDate from, LocalDate to) {
        return Set.copyOf(
                references.payrollDepartmentsAt(
                        tenant,
                        employee,
                        from.atStartOfDay().minusHours(8),
                        to.plusDays(1).atStartOfDay().minusHours(8)));
    }

    @Override
    public Map<String, Long> preparationDepartments(
            String tenant, List<String> employees, String month, LocalDate date) {
        if (employees.isEmpty()) return Map.of();
        Map<String, Long> result = new java.util.HashMap<>();
        for (var row :
                references.preparationDepartments(
                        tenant,
                        employees,
                        month,
                        date.atStartOfDay().minusHours(8),
                        date.plusDays(1).atStartOfDay().minusHours(8)))
            if (row.departmentId() != null) result.put(row.employeeCode(), row.departmentId());
        return Map.copyOf(result);
    }

    @Override
    public List<PayrollDepartmentView> departments(String tenant, String action) {
        return references.departments(tenant).stream()
                .filter(
                        d -> {
                            try {
                                scope.requireDepartment(tenant, d.id(), action);
                                return true;
                            } catch (com.rigour.shared.context.AuthorizationDeniedException ex) {
                                return false;
                            }
                        })
                .toList();
    }

    @Override
    public List<PayrollCommissionPolicyView> policies() {
        return references.policies();
    }

    @Override
    public List<PayrollRuleView> rules(String tenant) {
        return ruleMapper
                .selectList(
                        new QueryWrapper<HrPayrollRuleEntity>()
                                .eq("tenant_id", tenant)
                                .orderByDesc("effective_from")
                                .orderByAsc("id"))
                .stream()
                .map(this::rule)
                .toList();
    }

    private PayrollRuleView rule(HrPayrollRuleEntity r) {
        return new PayrollRuleView(
                r.getId(),
                r.getRevision(),
                json.readValue(r.getDataJson(), PayrollRuleCommand.class),
                r.getUpdatedTime().toInstant(ZoneOffset.UTC), r.getCreatedBy(), r.getCreatedTime() == null ? null : r.getCreatedTime().toInstant(ZoneOffset.UTC));
    }

    @Override
    public void requireRuleScope(String tenant, PayrollRuleCommand c, String action) {
        if (Set.of("BASE", "CITY_MANAGER").contains(c.kindCode()))
            employee(tenant, c.employeeCode(), action);
        if (!"BASE".equals(c.kindCode()))
            for (var department : c.departmentIds())
                scope.requireDepartment(tenant, department, action);
    }

    @Override
    @Transactional
    public PayrollRuleView saveRule(String tenant, String id, PayrollRuleCommand c, String actor) {
        lock(tenant);
        String body = json.writeValueAsString(c);
        if (id == null) {
            var old =
                    ruleMapper.selectOne(
                            new QueryWrapper<HrPayrollRuleEntity>()
                                    .eq("tenant_id", tenant)
                                    .eq("request_id", c.requestId()));
            if (old != null) {
                var previous = rule(old);
                requireRuleScope(tenant, previous.data(), "hr:payroll-rule:write");
                if (!json.writeValueAsString(previous.data()).equals(body))
                    throw error(ErrorCode.CONFLICT, "请求编号已使用");
                return previous;
            }
            var row = new HrPayrollRuleEntity();
            row.setId(UUID.randomUUID().toString());
            row.setTenantId(tenant);
            row.setRequestId(c.requestId());
            row.setKindCode(c.kindCode());
            row.setName(c.name());
            row.setEmployeeCode(c.employeeCode());
            row.setEffectiveFrom(c.effectiveFrom());
            row.setEffectiveTo(c.effectiveTo());
            row.setEnabled(c.enabled());
            row.setDataJson(body);
            row.setCreatedBy(actor);
            row.setUpdatedBy(actor);
            ruleMapper.insert(row);
            id = row.getId();
        } else {
            var old =
                    ruleMapper.selectOne(
                            new QueryWrapper<HrPayrollRuleEntity>()
                                    .eq("tenant_id", tenant)
                                    .eq("id", id));
            if (old == null) throw error(ErrorCode.NOT_FOUND, "规则不存在");
            var previous = rule(old);
            requireRuleScope(tenant, previous.data(), "hr:payroll-rule:write");
            int changed =
                    ruleMapper.update(
                            null,
                            new UpdateWrapper<HrPayrollRuleEntity>()
                                    .eq("tenant_id", tenant)
                                    .eq("id", id)
                                    .eq("revision", c.revision())
                                    .eq("kind_code", c.kindCode())
                                    .set("name", c.name())
                                    .set("employee_code", c.employeeCode())
                                    .set("effective_from", c.effectiveFrom())
                                    .set("effective_to", c.effectiveTo())
                                    .set("enabled", c.enabled())
                                    .set("data_json", body)
                                    .set("updated_by", actor)
                                    .set("updated_time", LocalDateTime.now(ZoneOffset.UTC))
                                    .setSql("revision=revision+1"));
            if (changed != 1) throw error(ErrorCode.CONFLICT, "规则已变更或类型不一致");
            support.audit(tenant, id, "BEFORE_RULE_UPDATE", actor, c.remark(), previous);
        }
        ruleMapper.clearDepartments(tenant, id);
        for (Long department : c.departmentIds()) ruleMapper.addDepartment(tenant, id, department);
        var saved =
                rule(
                        ruleMapper.selectOne(
                                new QueryWrapper<HrPayrollRuleEntity>()
                                        .eq("tenant_id", tenant)
                                        .eq("id", id)));
        support.audit(tenant, id, "RULE_SAVE", actor, c.remark(), saved);
        return saved;
    }

    @Override
    public PayrollInputCommand input(String tenant, String employee, String month) {
        var value = mapper.input(tenant, employee, month);
        return value == null ? new PayrollInputCommand(0, null, null, BigDecimal.ZERO, "") : value;
    }

    @Override
    @Transactional
    public PayrollInputCommand saveInput(
            String tenant, String employee, String month, PayrollInputCommand c, String actor) {
        lock(tenant);
        byMonth(tenant, employee, month).ifPresent(p -> unlocked(p.statusCode()));
        var before = input(tenant, employee, month);
        if (!Objects.equals(before.revision(), c.revision()))
            throw error(ErrorCode.CONFLICT, "月度输入已被修改");
        mapper.saveInput(tenant, employee, month, c, actor);
        support.audit(tenant, employee + ":" + month, "INPUT_BEFORE", actor, c.reason(), before);
        var saved = input(tenant, employee, month);
        support.audit(tenant, employee + ":" + month, "INPUT_SAVE", actor, c.reason(), saved);
        // 月度调整使旧结果失效，必须重新核算后才能确认。
        mapper.update(
                null,
                new UpdateWrapper<HrPayrollEntity>()
                        .eq("tenant_id", tenant)
                        .eq("employee_code", employee)
                        .eq("payroll_month", month)
                        .set("status_code", "REVIEW")
                        .setSql("revision=revision+1")
                        .set("updated_by", actor)
                        .set("updated_time", LocalDateTime.now(ZoneOffset.UTC)));
        return saved;
    }

    @Override
    public java.util.Map<String, PayrollCommissionDetailView> confirmedSalesCommissions(
            String tenant, Set<String> employees, Set<String> lineIds, String throughMonth) {
        if (employees.isEmpty() || lineIds.isEmpty()) return java.util.Map.of();
        var result = new java.util.LinkedHashMap<String, PayrollCommissionDetailView>();
        // 已确认销售提成使用其工资快照；未全额回款的挂账明细尚未结算，不作为已结算金额。
        var snapshots =
                mapper.selectList(
                        new QueryWrapper<HrPayrollEntity>()
                                .eq("tenant_id", tenant)
                                .in("employee_code", employees)
                                .in("status_code", List.of("CONFIRMED", "PAID"))
                                .le("payroll_month", throughMonth)
                                .select("employee_code", "calculation_json")
                                .orderByAsc("payroll_month", "id"));
        for (var snapshot : snapshots) {
            var calculation =
                    json.readValue(snapshot.getCalculationJson(), PayrollCalculationView.class);
            for (var detail : calculation.details()) {
                if ("SALES".equals(detail.recipientRoleCode())
                        && lineIds.contains(detail.sourceLineId())
                        && detail.accrued() != null
                        && detail.released() != null
                        && detail.accrued().compareTo(detail.released()) == 0)
                    result.put(detail.sourceLineId(), detail);
            }
        }
        return java.util.Map.copyOf(result);
    }

    @Override
    public Set<String> lockedSalesSettlementIds(
            String tenant, String employee, String month, List<String> collectionSourceIds) {
        if (collectionSourceIds.isEmpty()) return Set.of();
        return Set.copyOf(mapper.lockedSalesSettlementIds(tenant, employee, month, collectionSourceIds));
    }

    @Override
    public Map<String, Set<String>> lockedSalesSettlementIds(
            String tenant, String month, Map<String, List<String>> sourcesByEmployee) {
        var requested = settlementRequests(sourcesByEmployee);
        return requested.isEmpty() ? Map.of()
                : settlementReferences(mapper.lockedSalesSettlementBatch(tenant, month, json.writeValueAsString(requested)));
    }

    private List<HrPayrollMapper.LockedSettlementReference> settlementRequests(
            Map<String, List<String>> sourcesByEmployee) {
        return sourcesByEmployee.entrySet().stream()
                .flatMap(entry -> entry.getValue().stream().filter(Objects::nonNull).distinct()
                        .map(source -> new HrPayrollMapper.LockedSettlementReference(entry.getKey(), source)))
                .toList();
    }

    private Map<String, Set<String>> settlementReferences(List<HrPayrollMapper.LockedSettlementReference> rows) {
        return Map.copyOf(rows.stream().collect(Collectors.groupingBy(HrPayrollMapper.LockedSettlementReference::employeeCode,
                        Collectors.mapping(HrPayrollMapper.LockedSettlementReference::sourceId,
                                Collectors.toUnmodifiableSet()))));
    }

    @Override
    public Set<String> released(String tenant) {
        return new HashSet<>(mapper.released(tenant));
    }

    @Override
    public Set<String> releasedForCalculation(String tenant, String employee, String month) {
        return new HashSet<>(mapper.releasedForCalculation(tenant, employee, month));
    }

    @Override
    public Map<String, Set<String>> releasedForCalculation(
            String tenant, Map<String, List<String>> lineIdsByEmployee, String month) {
        var requested = settlementRequests(lineIdsByEmployee);
        return requested.isEmpty() ? Map.of()
                : settlementReferences(mapper.releasedForCalculationBatch(tenant, month, json.writeValueAsString(requested)));
    }

    @Override
    public Optional<PayrollDetailView> byMonth(String tenant, String employee, String month) {
        return Optional.ofNullable(
                        mapper.selectOne(
                                new QueryWrapper<HrPayrollEntity>()
                                        .eq("tenant_id", tenant)
                                        .eq("employee_code", employee)
                                        .eq("payroll_month", month)))
                .map(this::payrollView);
    }

    @Override
    @Transactional
    public PayrollDetailView saveCalculation(
            String tenant,
            String employee,
            String month,
            PayrollEmployeeView e,
            PayrollCalculationView result,
            String actor) {
        lock(tenant);
        var old = byMonth(tenant, employee, month);
        old.ifPresent(p -> unlocked(p.statusCode()));
        String id = old.map(PayrollDetailView::id).orElseGet(() -> UUID.randomUUID().toString());
        String status = result.issues().isEmpty() ? "READY" : "REVIEW";
        String body = json.writeValueAsString(result);
        if (old.isEmpty()) {
            var row = new HrPayrollEntity();
            row.setId(id);
            row.setTenantId(tenant);
            row.setEmployeeCode(employee);
            row.setEmployeeName(e.employeeName());
            row.setDepartmentId(e.departmentId());
            row.setDepartmentName(e.departmentName());
            row.setCityName(e.cityName());
            row.setPayrollMonth(month);
            row.setCreatedByName(creationActorName(tenant, actor));
            row.setStatusCode(status);
            row.setCalculationJson(body);
            row.setCreatedBy(actor);
            row.setUpdatedBy(actor);
            mapper.insert(row);
        } else {
            int changed =
                    mapper.update(
                            null,
                            new UpdateWrapper<HrPayrollEntity>()
                                    .eq("tenant_id", tenant)
                                    .eq("id", id)
                                    .eq("revision", old.get().revision())
                                    .notIn("status_code", "CONFIRMED", "PAID")
                                    .set("employee_name", e.employeeName())
                                    .set("department_id", e.departmentId())
                                    .set("department_name", e.departmentName())
                                    .set("city_name", e.cityName())
                                    .set("status_code", status)
                                    .set("calculation_json", body)
                                    .setSql("revision=revision+1")
                                    .set("updated_by", actor)
                                    .set("updated_time", LocalDateTime.now(ZoneOffset.UTC)));
            if (changed != 1) throw error(ErrorCode.CONFLICT, "工资已变更，请重新核算");
            support.audit(tenant, id, "BEFORE_CALCULATE", actor, null, old.get());
        }
        var saved = byMonth(tenant, employee, month).orElseThrow();
        support.audit(tenant, id, "CALCULATE", actor, null, saved);
        return saved;
    }

    private QueryWrapper<HrPayrollEntity> payrollQuery(String tenant, String action) {
        return scope.apply(new QueryWrapper<HrPayrollEntity>().eq("tenant_id", tenant), action);
    }

    @Override
    public PayrollDetailView detail(String tenant, String id, String action) {
        var row = mapper.selectOne(payrollQuery(tenant, action).eq("id", id));
        if (row == null) throw error(ErrorCode.NOT_FOUND, "工资单不存在或无权限");
        return payrollView(row);
    }

    @Override
    public HrPageView<PayrollDetailView> payroll(String tenant, PayrollQuery c, String action) {
        var q = filteredQuery(tenant, c, action);
        long total = mapper.selectCount(q);
        int begin = Math.max(0, c.begin()), step = pageSize(c.step());
        var rows = mapper.selectList(orderPage(q, begin, step));
        return new HrPageView<>(total, begin, step, payrollViews(tenant, rows));
    }

    @Override
    public Workspace workspace(String tenant, PayrollQuery c, boolean includeSummary, String action) {
        var allStages = filteredQueryAcrossStages(tenant, c, action);
        var q = atStage(allStages.clone(), c);
        var summary = includeSummary ? summarize(allStages, c.statusCode()) : null;
        long total = summary == null ? mapper.selectCount(q) : summary.total();
        int begin = Math.max(0, c.begin()), step = pageSize(c.step());
        if (begin >= total) return new Workspace(new HrPageView<>(total, begin, step, List.of()), summary);
        var rows = mapper.selectList(orderPage(q.select("id", "payroll_month", "employee_code",
                "employee_name", "department_id", "department_name", "city_name", "status_code",
                "revision", "updated_time", "created_by", "created_by_name", "created_time",
                WORKSPACE_CALCULATION), begin, step));
        var paymentAmounts = paymentAmounts(tenant, rows.stream().map(HrPayrollEntity::getId).toList());
        var items = rows.stream().map(row -> {
            var facts = json.readValue(row.getCalculationJson(), WorkspaceCalculation.class);
            var paid = paymentAmounts.get(row.getId());
            boolean hasPayments = paid != null;
            if (!hasPayments && "PAID".equals(row.getStatusCode())) paid = facts.calculation().netPay();
            return new WorkspaceRow(new PayrollListItemView(row.getId(), row.getPayrollMonth(),
                    row.getEmployeeCode(), row.getEmployeeName(), row.getDepartmentId(),
                    row.getDepartmentName(), row.getCityName(), row.getStatusCode(), row.getRevision(),
                    row.getUpdatedTime().toInstant(ZoneOffset.UTC), row.getCreatedBy(),
                    row.getCreatedByName(), row.getCreatedTime() == null
                            ? null : row.getCreatedTime().toInstant(ZoneOffset.UTC),
                    facts.payrollRole(), paid == null ? BigDecimal.ZERO : paid,
                    hasPayments, null, facts.calculation()), facts.exemptAttendance());
        }).toList();
        return new Workspace(new HrPageView<>(total, begin, step, items), summary);
    }

    private Map<String, BigDecimal> paymentAmounts(String tenant, List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return paymentMapper.selectMaps(new QueryWrapper<HrPayrollPaymentEntity>()
                        .select("payroll_id", "SUM(amount) AS actual_paid")
                        .eq("tenant_id", tenant).in("payroll_id", ids).groupBy("payroll_id"))
                .stream().collect(Collectors.toMap(
                        row -> (String) row.get("payroll_id"), row -> (BigDecimal) row.get("actual_paid")));
    }

    private QueryWrapper<HrPayrollEntity> orderPage(QueryWrapper<HrPayrollEntity> q, int begin, int step) {
        return q.orderByDesc("payroll_month").orderByAsc("employee_code")
                .last("LIMIT " + step + " OFFSET " + begin);
    }

    private QueryWrapper<HrPayrollEntity> filteredQuery(
            String tenant, PayrollQuery c, String action) {
        return atStage(filteredQueryAcrossStages(tenant, c, action), c);
    }

    private QueryWrapper<HrPayrollEntity> atStage(QueryWrapper<HrPayrollEntity> query, PayrollQuery c) {
        return query.eq(text(c.statusCode()), "status_code", c.statusCode());
    }

    private QueryWrapper<HrPayrollEntity> filteredQueryAcrossStages(
            String tenant, PayrollQuery c, String action) {
        var q =
                payrollQuery(tenant, action)
                        .eq(text(c.month()), "payroll_month", c.month())
                        .eq(c.departmentId() != null, "department_id", c.departmentId());
        // 按工资核算快照筛选，员工后续转岗不能改变历史工资的归类。参数由 MyBatis 绑定。
        if (text(c.payrollCategory()))
            q.apply(
                    "COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(calculation_json,"
                            + " '$.scheme.scheme.definition.role')), 'null'),"
                            + " NULLIF(JSON_UNQUOTE(JSON_EXTRACT(calculation_json,"
                            + " '$.salarySource.payrollCategory')), 'null')) = {0}",
                    c.payrollCategory());
        if (text(c.keyword()))
            q.and(
                    w ->
                            w.like("employee_code", c.keyword())
                                    .or()
                                    .like("employee_name", c.keyword()));
        // 姓名和编号是独立条件，组合查询采用 AND；keyword 保留给已有调用方。
        if (text(c.employeeName())) q.like("employee_name", c.employeeName().trim());
        if (text(c.employeeCode())) q.like("employee_code", c.employeeCode().trim());
        if (c.payrollIds() != null) {
            if (c.payrollIds().isEmpty()) q.apply("1=0");
            else q.in("id", c.payrollIds());
        }
        return q;
    }

    @Override
    public PayrollSummaryView summary(String tenant, PayrollQuery query, String action) {
        // 与列表复用租户、历史部门、员工搜索和数据权限；数据库聚合，不加载工资明细或逐人查付款。
        var allStages =
                new PayrollQuery(
                        0,
                        0,
                        query.month(),
                        query.keyword(),
                        query.departmentId(),
                        null,
                        query.payrollCategory(),
                        query.employeeName(),
                        query.employeeCode());
        return summarize(filteredQueryAcrossStages(tenant, allStages, action), query.statusCode());
    }

    private PayrollSummaryView summarize(QueryWrapper<HrPayrollEntity> query, String statusCode) {
        String complete =
                "status_code IN ('READY','CONFIRMED','PAID') AND"
                    + " JSON_TYPE(JSON_EXTRACT(calculation_json, '$.grossPay')) IN"
                    + " ('INTEGER','DOUBLE','DECIMAL') AND JSON_TYPE(JSON_EXTRACT(calculation_json,"
                    + " '$.netPay')) IN ('INTEGER','DOUBLE','DECIMAL')";
        var grouped =
                mapper.selectMaps(
                        query
                                .select(
                                        "status_code AS stage",
                                        "COUNT(*) AS total",
                                        "SUM(CASE WHEN "
                                                + complete
                                                + " THEN 1 ELSE 0 END) AS complete_count",
                                        "SUM(CASE WHEN "
                                                + complete
                                                + " THEN"
                                                + " CAST(JSON_UNQUOTE(JSON_EXTRACT(calculation_json,"
                                                + " '$.grossPay')) AS DECIMAL(20,2)) ELSE 0 END) AS"
                                                + " gross_pay",
                                        "SUM(CASE WHEN "
                                                + complete
                                                + " THEN"
                                                + " CAST(JSON_UNQUOTE(JSON_EXTRACT(calculation_json,"
                                                + " '$.netPay')) AS DECIMAL(20,2)) ELSE 0 END) AS"
                                                + " net_pay")
                                .groupBy("status_code"));
        long total = 0, count = 0;
        BigDecimal gross = BigDecimal.ZERO, net = BigDecimal.ZERO;
        var statuses = new LinkedHashMap<String, Long>();
        for (var group : grouped) {
            String stage = (String) group.get("stage");
            long stageCount = ((Number) group.get("total")).longValue();
            statuses.put(stage, stageCount);
            if (text(statusCode) && !statusCode.equals(stage)) continue;
            total += stageCount;
            count += ((Number) group.get("complete_count")).longValue();
            gross = gross.add(new BigDecimal(group.get("gross_pay").toString()));
            net = net.add(new BigDecimal(group.get("net_pay").toString()));
        }
        return new PayrollSummaryView(
                total, count, total - count, gross, net, Map.copyOf(statuses));
    }

    private List<HrPayrollEntity> exportRows(QueryWrapper<HrPayrollEntity> query) {
        var rows = mapper.selectList(query.last("LIMIT 2001"));
        if (rows.size() > 2000) throw error(ErrorCode.BAD_REQUEST, "工资明细每次最多导出 2000 条，请缩小范围");
        return rows;
    }

    @Override
    public List<PayrollDetailView> export(String tenant, PayrollQuery query, String action) {
        return payrollViews(tenant,
                exportRows(filteredQuery(tenant, query, action).orderByAsc("employee_code")));
    }

    @Override
    public List<PayrollDetailView> exportSources(String tenant, PayrollQuery query, String action) {
        return exportRows(filteredQuery(tenant, query, action).orderByAsc("employee_code"))
                .stream()
                .map(row -> payrollView(row, List.of(), List.of()))
                .toList();
    }

    @Override
    public List<PayrollExportSelectionView> exportSelection(String tenant, PayrollQuery query, String action) {
        return exportRows(filteredQuery(tenant, query, action)
                        .select("id", "revision", "payroll_month", "employee_code").orderByAsc("employee_code"))
                .stream().map(row -> new PayrollExportSelectionView(row.getId(), row.getRevision(),
                        row.getPayrollMonth(), row.getEmployeeCode()))
                .toList();
    }

    @Override
    @Transactional
    public PayrollDetailView transition(
            String tenant, String id, PayrollActionCommand c, String status, String actor) {
        lock(tenant);
        if (!"CONFIRMED".equals(status)) throw error(ErrorCode.BAD_REQUEST, "发放须使用结构化登记接口");
        String action = "hr:payroll:confirm";
        var old = detail(tenant, id, action);
        String expected = "PAID".equals(status) ? "CONFIRMED" : "READY";
        if (!expected.equals(old.statusCode()) || old.revision() != c.revision())
            throw error(ErrorCode.CONFLICT, "工资单状态或版本已变更");
        if ("CONFIRMED".equals(status))
            for (var d : old.calculation().details())
                if (d.released() != null && d.released().signum() > 0)
                    mapper.release(
                            tenant, d.sourceLineId(), d.recipientRoleCode(), id, d.released());
        int changed =
                mapper.update(
                        null,
                        new UpdateWrapper<HrPayrollEntity>()
                                .eq("tenant_id", tenant)
                                .eq("id", id)
                                .eq("revision", c.revision())
                                .eq("status_code", expected)
                                .set("status_code", status)
                                .setSql("revision=revision+1")
                                .set("updated_by", actor)
                                .set("updated_time", LocalDateTime.now(ZoneOffset.UTC)));
        if (changed != 1) throw error(ErrorCode.CONFLICT, "工资单状态或版本已变更");
        var saved = detail(tenant, id, action);
        support.audit(tenant, id, status, actor, c.reason(), saved);
        return saved;
    }

    private PayrollDetailView payrollView(HrPayrollEntity r) {
        return payrollView(r, payments(r.getTenantId(), r.getId()), correctionsIssued(r.getTenantId(), r.getId()));
    }

    private PayrollDetailView payrollView(HrPayrollEntity r, List<PayrollPaymentView> payments,
            List<PayrollCorrectionView> corrections) {
        return new PayrollDetailView(
                r.getId(),
                r.getPayrollMonth(),
                r.getEmployeeCode(),
                r.getEmployeeName(),
                r.getDepartmentId(),
                r.getDepartmentName(),
                r.getCityName(),
                r.getStatusCode(),
                r.getRevision(),
                json.readValue(r.getCalculationJson(), PayrollCalculationView.class),
                r.getUpdatedTime().toInstant(ZoneOffset.UTC),
                payments, corrections, null, r.getCreatedBy(), r.getCreatedByName(),
                r.getCreatedTime() == null ? null : r.getCreatedTime().toInstant(ZoneOffset.UTC));
    }

    private List<PayrollDetailView> payrollViews(String tenant, List<HrPayrollEntity> rows) {
        var result = new ArrayList<PayrollDetailView>(rows.size());
        for (int offset = 0; offset < rows.size(); offset += PAYROLL_READ_BATCH_SIZE) {
            var batch = rows.subList(offset, Math.min(offset + PAYROLL_READ_BATCH_SIZE, rows.size()));
            var ids = batch.stream().map(HrPayrollEntity::getId).toList();
            var payments = paymentMapper.selectList(new QueryWrapper<HrPayrollPaymentEntity>()
                    .eq("tenant_id", tenant).in("payroll_id", ids).orderByAsc("created_time", "id"));
            var attachments = payments.isEmpty() || paymentAttachments == null
                    ? Map.<String, List<PayrollPaymentAttachmentView>>of()
                    : paymentAttachments.listByPayrolls(tenant, payments.stream()
                            .map(HrPayrollPaymentEntity::getPayrollId).distinct().toList());
            var paymentsById = payments.stream().collect(Collectors.groupingBy(HrPayrollPaymentEntity::getPayrollId,
                    Collectors.mapping(p -> paymentView(p, attachments), Collectors.toUnmodifiableList())));
            var correctionsById = correctionMapper.selectList(new QueryWrapper<HrPayrollCorrectionEntity>()
                            .eq("tenant_id", tenant).in("source_payroll_id", ids).orderByAsc("created_time", "id"))
                    .stream().collect(Collectors.groupingBy(HrPayrollCorrectionEntity::getSourcePayrollId,
                            Collectors.mapping(this::correctionView, Collectors.toUnmodifiableList())));
            for (var row : batch) result.add(payrollView(row, paymentsById.getOrDefault(row.getId(), List.of()),
                    correctionsById.getOrDefault(row.getId(), List.of())));
        }
        return List.copyOf(result);
    }

    @Override
    public List<PayrollAuditView> history(String tenant, String id) {
        // 工资单和员工月份调整的留痕在同一时间线展示。
        var payroll =
                mapper.selectOne(
                        new QueryWrapper<HrPayrollEntity>().eq("tenant_id", tenant).eq("id", id));
        return support.history(
                tenant,
                payroll == null
                        ? List.of(id)
                        : List.of(
                                id,
                                payroll.getEmployeeCode() + ":" + payroll.getPayrollMonth(),
                                "EMPLOYEE:" + payroll.getEmployeeCode()));
    }

    @Override
    public List<PayrollDetailView> monthRecords(String tenant, String month, String action) {
        return payrollViews(tenant, mapper.selectList(
                        payrollQuery(tenant, action)
                                .eq("payroll_month", month)
                                .orderByAsc("employee_code")));
    }

    private List<PayrollPaymentView> payments(String tenant, String id) {
        var payments = paymentMapper
                .selectList(
                        new QueryWrapper<HrPayrollPaymentEntity>()
                                .eq("tenant_id", tenant)
                                .eq("payroll_id", id)
                                .orderByAsc("created_time", "id"));
        var attachments = payments.isEmpty() || paymentAttachments == null
                ? Map.<String, List<PayrollPaymentAttachmentView>>of()
                : paymentAttachments.listByPayroll(tenant, id);
        return payments.stream().map(p -> paymentView(p, attachments)).toList();
    }

    private PayrollPaymentView paymentView(HrPayrollPaymentEntity p,
            Map<String, List<PayrollPaymentAttachmentView>> attachments) {
        return new PayrollPaymentView(p.getId(), p.getRequestId(), p.getPaidDate(), p.getAmount(),
                p.getReferenceNo(), p.getReason(), p.getCreatedTime().toInstant(ZoneOffset.UTC),
                attachments.getOrDefault(p.getId(), List.of()));
    }

    private PayrollCorrectionView correctionView(HrPayrollCorrectionEntity c) {
        return new PayrollCorrectionView(
                c.getId(),
                c.getSourcePayrollId(),
                c.getSourceMonth(),
                c.getTargetMonth(),
                c.getAmount(),
                c.getReason(),
                c.getStatusCode(),
                c.getRevision(),
                c.getCreatedTime().toInstant(ZoneOffset.UTC));
    }

    private List<PayrollCorrectionView> correctionsIssued(String tenant, String id) {
        return correctionMapper
                .selectList(
                        new QueryWrapper<HrPayrollCorrectionEntity>()
                                .eq("tenant_id", tenant)
                                .eq("source_payroll_id", id)
                                .orderByAsc("created_time", "id"))
                .stream()
                .map(this::correctionView)
                .toList();
    }

    @Override
    public List<PayrollCorrectionView> corrections(String tenant, String employee, String month) {
        return correctionMapper
                .selectList(
                        new QueryWrapper<HrPayrollCorrectionEntity>()
                                .eq("tenant_id", tenant)
                                .eq("employee_code", employee)
                                .eq("target_month", month)
                                .eq("status_code", "ACTIVE")
                                .orderByAsc("id"))
                .stream()
                .map(this::correctionView)
                .toList();
    }

    private void updateStatus(String tenant, PayrollDetailView old, String status, String actor) {
        int changed =
                mapper.update(
                        null,
                        new UpdateWrapper<HrPayrollEntity>()
                                .eq("tenant_id", tenant)
                                .eq("id", old.id())
                                .eq("revision", old.revision())
                                .eq("status_code", old.statusCode())
                                .set("status_code", status)
                                .setSql("revision=revision+1")
                                .set("updated_by", actor)
                                .set("updated_time", LocalDateTime.now(ZoneOffset.UTC)));
        if (changed != 1) throw error(ErrorCode.CONFLICT, "工资单已变更，请刷新");
    }

    @Override
    @Transactional
    public PayrollDetailView reopen(
            String tenant, String id, PayrollActionCommand c, String actor) {
        lock(tenant);
        var old = detail(tenant, id, "hr:payroll:confirm");
        if (!"CONFIRMED".equals(old.statusCode()) || old.revision() != c.revision())
            throw error(ErrorCode.CONFLICT, "只能撤回当前版本的已确认工资");
        if (!old.payments().isEmpty()) throw error(ErrorCode.CONFLICT, "已有发放登记，请通过跨月补差或冲回纠错");
        support.audit(tenant, id, "BEFORE_REOPEN", actor, c.reason(), old);
        releaseMapper.delete(
                new QueryWrapper<HrPayrollCommissionReleaseEntity>()
                        .eq("tenant_id", tenant)
                        .eq("payroll_id", id));
        updateStatus(tenant, old, "REVIEW", actor);
        var saved = detail(tenant, id, "hr:payroll:confirm");
        support.audit(tenant, id, "REOPEN", actor, c.reason(), saved);
        return saved;
    }

    @Override
    @Transactional
    public PayrollDetailView pay(String tenant, String id, PayrollPaymentCommand c, String actor) {
        lock(tenant);
        var old = detail(tenant, id, "hr:payroll:paid");
        var previous =
                paymentMapper.selectOne(
                        new QueryWrapper<HrPayrollPaymentEntity>()
                                .eq("tenant_id", tenant)
                                .eq("request_id", c.requestId()));
        if (previous != null) {
            if (!id.equals(previous.getPayrollId())
                    || !c.paidDate().equals(previous.getPaidDate())
                    || c.amount().compareTo(previous.getAmount()) != 0
                    || !c.referenceNo().trim().equals(previous.getReferenceNo())
                    || !c.reason().equals(previous.getReason()))
                throw error(ErrorCode.CONFLICT, "发放请求编号已使用，请刷新核对");
            return old;
        }
        if (!"CONFIRMED".equals(old.statusCode()) || old.revision() != c.revision())
            throw error(ErrorCode.CONFLICT, "请刷新当前已确认的工资单");
        BigDecimal net = old.calculation().netPay();
        if (net == null || net.signum() < 0) throw error(ErrorCode.CONFLICT, "工资金额尚未核定");
        BigDecimal remaining =
                net.subtract(
                        old.payments().stream()
                                .map(PayrollPaymentView::amount)
                                .reduce(BigDecimal.ZERO, BigDecimal::add));
        if (c.amount().compareTo(remaining) > 0
                || (c.amount().signum() == 0 && remaining.signum() != 0))
            throw error(ErrorCode.BAD_REQUEST, "登记金额须大于0且不超过待发金额；零工资可登记0元");
        if (old.payments().stream()
                .anyMatch(p -> p.referenceNo().equalsIgnoreCase(c.referenceNo().trim())))
            throw error(ErrorCode.CONFLICT, "该工资单的凭证号已登记");
        var row = new HrPayrollPaymentEntity();
        row.setId(UUID.randomUUID().toString());
        row.setTenantId(tenant);
        row.setPayrollId(id);
        row.setRequestId(c.requestId());
        row.setPaidDate(c.paidDate());
        row.setAmount(c.amount());
        row.setReferenceNo(c.referenceNo().trim());
        row.setReason(c.reason());
        row.setCreatedBy(actor);
        row.setCreatedTime(LocalDateTime.now(ZoneOffset.UTC));
        paymentMapper.insert(row);
        updateStatus(
                tenant, old, remaining.compareTo(c.amount()) == 0 ? "PAID" : "CONFIRMED", actor);
        var saved = detail(tenant, id, "hr:payroll:paid");
        support.audit(tenant, id, "PAYMENT_REGISTER", actor, c.reason(), saved);
        return saved;
    }

    private void invalidateTarget(String tenant, String employee, String month, String actor) {
        byMonth(tenant, employee, month)
                .ifPresent(
                        target -> {
                            unlocked(target.statusCode());
                            updateStatus(tenant, target, "REVIEW", actor);
                        });
    }

    @Override
    @Transactional
    public PayrollCorrectionView correct(
            String tenant, String id, PayrollCorrectionCommand c, String actor) {
        lock(tenant);
        var old = detail(tenant, id, "hr:payroll:confirm");
        employee(tenant, old.employeeCode(), "hr:payroll:confirm");
        var previous =
                correctionMapper.selectOne(
                        new QueryWrapper<HrPayrollCorrectionEntity>()
                                .eq("tenant_id", tenant)
                                .eq("request_id", c.requestId()));
        if (previous != null) {
            if (!id.equals(previous.getSourcePayrollId())
                    || !c.targetMonth().equals(previous.getTargetMonth())
                    || c.amount().compareTo(previous.getAmount()) != 0
                    || !c.reason().equals(previous.getReason()))
                throw error(ErrorCode.CONFLICT, "补差请求编号已使用");
            return correctionView(previous);
        }
        if ((!"PAID".equals(old.statusCode())
                        && !("CONFIRMED".equals(old.statusCode()) && !old.payments().isEmpty()))
                || old.revision() != c.revision())
            throw error(ErrorCode.CONFLICT, "未发放工资请先撤回确认；工资单已变更时请刷新");
        if (c.targetMonth().compareTo(old.month()) <= 0)
            throw error(ErrorCode.BAD_REQUEST, "补差须计入原工资之后的月份");
        byMonth(tenant, old.employeeCode(), c.targetMonth())
                .ifPresent(p -> unlocked(p.statusCode()));
        var row = new HrPayrollCorrectionEntity();
        row.setId(UUID.randomUUID().toString());
        row.setTenantId(tenant);
        row.setSourcePayrollId(id);
        row.setSourceMonth(old.month());
        row.setEmployeeCode(old.employeeCode());
        row.setTargetMonth(c.targetMonth());
        row.setRequestId(c.requestId());
        row.setAmount(c.amount());
        row.setReason(c.reason());
        row.setStatusCode("ACTIVE");
        row.setRevision(1);
        row.setCreatedBy(actor);
        row.setCreatedTime(LocalDateTime.now(ZoneOffset.UTC));
        correctionMapper.insert(row);
        invalidateTarget(tenant, old.employeeCode(), c.targetMonth(), actor);
        var saved = correctionView(row);
        support.audit(tenant, id, "CORRECTION_CREATE", actor, c.reason(), saved);
        support.audit(
                tenant,
                old.employeeCode() + ":" + c.targetMonth(),
                "CORRECTION_RECEIVE",
                actor,
                c.reason(),
                saved);
        return saved;
    }

    @Override
    @Transactional
    public void cancelCorrection(
            String tenant, String id, String correctionId, PayrollActionCommand c, String actor) {
        lock(tenant);
        var source = detail(tenant, id, "hr:payroll:confirm");
        employee(tenant, source.employeeCode(), "hr:payroll:confirm");
        var row =
                correctionMapper.selectOne(
                        new QueryWrapper<HrPayrollCorrectionEntity>()
                                .eq("tenant_id", tenant)
                                .eq("source_payroll_id", id)
                                .eq("id", correctionId));
        if (row == null) throw error(ErrorCode.NOT_FOUND, "补差记录不存在");
        if (!"ACTIVE".equals(row.getStatusCode()) || row.getRevision() != c.revision())
            throw error(ErrorCode.CONFLICT, "补差已作废或已变更，请刷新");
        byMonth(tenant, row.getEmployeeCode(), row.getTargetMonth())
                .ifPresent(p -> unlocked(p.statusCode()));
        int changed =
                correctionMapper.update(
                        null,
                        new UpdateWrapper<HrPayrollCorrectionEntity>()
                                .eq("tenant_id", tenant)
                                .eq("id", correctionId)
                                .eq("revision", c.revision())
                                .eq("status_code", "ACTIVE")
                                .set("status_code", "VOID")
                                .setSql("revision=revision+1"));
        if (changed != 1) throw error(ErrorCode.CONFLICT, "补差已变更");
        invalidateTarget(tenant, row.getEmployeeCode(), row.getTargetMonth(), actor);
        row.setStatusCode("VOID");
        row.setRevision(row.getRevision() + 1);
        support.audit(tenant, id, "CORRECTION_VOID", actor, c.reason(), correctionView(row));
        support.audit(
                tenant,
                row.getEmployeeCode() + ":" + row.getTargetMonth(),
                "CORRECTION_VOID",
                actor,
                c.reason(),
                correctionView(row));
    }

    private static void unlocked(String status) {
        if (Set.of("CONFIRMED", "PAID").contains(status))
            throw error(ErrorCode.CONFLICT, "已确认工资保持快照，不可覆盖");
    }

    @Override
    public List<PayrollDetailView> commissionHistory(
            String tenant, String employee, String throughMonth) {
        return mapper
                .selectList(
                        new QueryWrapper<HrPayrollEntity>()
                                .eq("tenant_id", tenant)
                                .eq("employee_code", employee)
                                .le("payroll_month", throughMonth)
                                .in("status_code", List.of("CONFIRMED", "PAID")))
                .stream()
                .map(this::payrollView)
                .toList();
    }
}
