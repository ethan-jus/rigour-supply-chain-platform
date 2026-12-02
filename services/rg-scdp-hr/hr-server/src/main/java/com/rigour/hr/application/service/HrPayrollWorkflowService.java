package com.rigour.hr.application.service;

import static com.rigour.hr.application.service.HrPayrollService.*;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrEmployeePayrollProfileStore;
import com.rigour.hr.application.port.out.HrPayrollStore;
import com.rigour.hr.domain.payroll.PayrollEmployment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 核算前检查、人员准备与确认后的处理；所有工资变化经仓储事务和审计。 */
@Service
public class HrPayrollWorkflowService {
    private static final Logger log = LoggerFactory.getLogger(HrPayrollWorkflowService.class);
    private final HrPayrollStore store;
    private final HrPayrollService payroll;
    private final HrEmployeePayrollProfileStore profiles;

    private final com.rigour.hr.application.port.out.HrPayrollSchemeStore schemes;

    @org.springframework.beans.factory.annotation.Autowired
    public HrPayrollWorkflowService(
            HrPayrollStore store,
            HrPayrollService payroll,
            HrEmployeePayrollProfileStore profiles,
            com.rigour.hr.application.port.out.HrPayrollSchemeStore schemes) {
        this.store = store;
        this.payroll = payroll;
        this.profiles = profiles;
        this.schemes = schemes;
    }

    public HrPayrollWorkflowService(
            HrPayrollStore store,
            HrPayrollService payroll,
            HrEmployeePayrollProfileStore profiles) {
        this.store = store;
        this.payroll = payroll;
        this.profiles = profiles;
        this.schemes = null;
    }

    private HrPayrollComponentService components;
    private PayrollAttendanceGate attendanceGate;

    @org.springframework.beans.factory.annotation.Autowired
    void setAttendanceGate(PayrollAttendanceGate gate) {
        this.attendanceGate = gate;
    }

    private PayrollRuleResolver ruleResolver;
    private com.rigour.hr.application.port.out.HrPayrollComponentLifecycleStore ruleReviews;

    @org.springframework.beans.factory.annotation.Autowired
    void setRuleReviews(
            com.rigour.hr.application.port.out.HrPayrollComponentLifecycleStore reviews) {
        this.ruleReviews = reviews;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setRuleResolver(PayrollRuleResolver rules) {
        this.ruleResolver = rules;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setComponents(HrPayrollComponentService components) {
        this.components = components;
    }

    public PayrollPreparationView preparation(String value) {
        var a = actor("hr:payroll:read");
        var m = month(value);
        String tenant = a.tenantId().toString();
        var existing =
                store.monthRecords(tenant, value, "hr:payroll:read").stream()
                        .collect(
                                Collectors.toMap(
                                        PayrollDetailView::employeeCode, Function.identity()));
        var employees = store.employees(tenant, "hr:payroll:read");
        var monthlyEmployees =
                employees.stream()
                        .filter(
                                e -> switch (employmentForMonth(e, m)) {
                                    case NOT_STARTED, LEFT_BEFORE_MONTH -> false;
                                    default -> true;
                                })
                        .toList();
        var regularEmployees = monthlyEmployees.stream()
                .filter(employee -> employmentForMonth(employee, m) == PayrollEmployment.REGULAR)
                .toList();
        var departments = new HashMap<String, Long>();
        if (ruleResolver != null) {
            var employeeCodesByDate = regularEmployees.stream().collect(Collectors.groupingBy(
                    employee -> ConfiguredPayrollService.lastEmploymentDay(employee.leaveDate(), m),
                    Collectors.mapping(PayrollEmployeeView::employeeCode, Collectors.toList())));
            employeeCodesByDate.forEach((date, codes) ->
                    departments.putAll(store.preparationDepartments(tenant, codes, value, date)));
        }
        var matches =
                ruleResolver == null
                        ? Map.<String, PayrollRuleMatch>of()
                        : ruleResolver.prepare(
                                tenant,
                                regularEmployees,
                                m,
                                e -> departments.get(e.employeeCode()));
        boolean hasHistoricalDepartments = monthlyEmployees.stream().anyMatch(employee -> {
            var department = departments.get(employee.employeeCode());
            return department != null && !Objects.equals(department, employee.departmentId());
        });
        var departmentNames = hasHistoricalDepartments
                ? store.departments(tenant, "hr:payroll:read").stream()
                        .collect(Collectors.toMap(PayrollDepartmentView::id, PayrollDepartmentView::name))
                : Map.<Long, String>of();
        var rows = monthlyEmployees.stream()
                .map(employee -> preparationEmployee(
                        employee,
                        m,
                        existing.get(employee.employeeCode()),
                        matches.get(employee.employeeCode()),
                        departments.get(employee.employeeCode()),
                        departmentNames))
                .toList();
        var formerEmployees = employees.stream()
                .filter(employee -> employmentForMonth(employee, m) == PayrollEmployment.LEFT_BEFORE_MONTH)
                .map(employee -> preparationEmployee(
                        employee, m, existing.get(employee.employeeCode()), null, null, Map.of()))
                .toList();
        return new PayrollPreparationView(value, rows, formerEmployees);
    }

    private static PayrollPreparationEmployeeView preparationEmployee(
            PayrollEmployeeView employee,
            YearMonth month,
            PayrollDetailView existing,
            PayrollRuleMatch match,
            Long matchedDepartment,
            Map<Long, String> departmentNames) {
        var employment = employmentForMonth(employee, month);
        var issues = new ArrayList<String>();
        if (employment == PayrollEmployment.MISSING_ENTRY_DATE) issues.add("入职日期未维护");
        if (employment == PayrollEmployment.MISSING_LEAVE_DATE) issues.add("员工已标记离职但离职日期未维护");
        if (employment == PayrollEmployment.INVALID_DATES) issues.add("离职日期早于入职日期");
        var ruleIssues = match == null ? List.<String>of() : match.issues();
        var snapshot = match == null ? null : match.snapshot();
        String salaryRole = snapshot == null ? employee.payrollCategory() : snapshot.definition().role();
        if (salaryRole == null) issues.add("薪资类别未维护，请在员工档案中设置");
        Long departmentId = matchedDepartment == null ? employee.departmentId() : matchedDepartment;
        String departmentName = Objects.equals(departmentId, employee.departmentId())
                ? employee.departmentName()
                : departmentNames.get(departmentId);
        return new PayrollPreparationEmployeeView(
                employee.employeeCode(),
                employee.employeeName(),
                departmentId,
                departmentName,
                salaryRole,
                existing == null ? null : existing.statusCode(),
                existing == null ? null : existing.id(),
                existing != null && Set.of("CONFIRMED", "PAID").contains(existing.statusCode()),
                List.copyOf(issues),
                List.copyOf(ruleIssues),
                employee.revision(),
                employee.id(),
                null,
                null,
                null,
                employment == PayrollEmployment.REGULAR && salaryRole != null && ruleIssues.isEmpty(),
                true,
                snapshot == null ? null : snapshot.definition().name(),
                salaryRole,
                employee.entryDate(),
                employee.leaveDate());
    }

    public List<PayrollPreviewView> preview(PayrollCalculateCommand c) {
        var a = actor("hr:payroll:calculate");
        if (c == null
                || c.employeeCodes() == null
                || c.employeeCodes().isEmpty()
                || c.employeeCodes().size() > 100
                || c.employeeCodes().stream().anyMatch(Objects::isNull))
            throw bad("每批请选择1至100名员工检查");
        var m = month(c.month());
        String tenant = a.tenantId().toString();
        var result = new ArrayList<PayrollPreviewView>();
        for (var code : new LinkedHashSet<>(c.employeeCodes())) {
            var e = store.employee(tenant, code, "hr:payroll:calculate");
            // Read-only comparison also supports confirmed/paid snapshots. No transitions or
            // writes.
            var saved = store.byMonth(tenant, code, c.month()).orElse(null);
            var calculated = payroll.calculation(tenant, e, m);
            var previous = saved == null ? null : saved.calculation();
            boolean canGenerateFormerSettlement =
                    (saved == null || !Set.of("CONFIRMED", "PAID").contains(saved.statusCode()))
                            && employmentForMonth(e, m) == PayrollEmployment.LEFT_BEFORE_MONTH
                            && hasSettlementEvidence(calculated);
            result.add(
                    new PayrollPreviewView(
                            code,
                            e.employeeName(),
                            calculated.issues(),
                            previous != null
                                    && !Objects.equals(
                                            previous.sourceFingerprint(),
                                            calculated.sourceFingerprint()),
                            previous == null ? null : previous.sourceFingerprint(),
                            calculated.sourceFingerprint(),
                            saved == null ? null : saved.statusCode(),
                            calculated,
                            previous,
                            canGenerateFormerSettlement));
        }
        return List.copyOf(result);
    }

    @Transactional
    public void updateProfiles(PayrollBatchProfileCommand c) {
        var a = actor("hr:employee:update");
        if (c == null
                || c.employees() == null
                || c.employees().isEmpty()
                || c.employees().size() > 100) throw bad("每次可维护1至100名员工");
        required(c.reason(), 500, "维护原因");
        var codes = new HashSet<String>();
        for (var p : c.employees()) {
            if (p == null) throw bad("员工信息不能为空");
            required(p.employeeCode(), 50, "员工编号");
            revision(p.revision());
            if (!codes.add(p.employeeCode())) throw bad("同一批次不能重复选择员工");
            if (p.payrollCategory() != null
                    && !Set.of("SALES", "HEADQUARTERS").contains(p.payrollCategory()))
                throw bad("薪酬类别无效");
            if (p.regularized() == null && p.regularizationDate() != null
                    || Boolean.FALSE.equals(p.regularized()) && p.regularizationDate() != null)
                throw bad("仅已转正员工可填写转正日期");
            if (Boolean.TRUE.equals(p.regularized()) && p.regularizationDate() == null)
                throw bad("请填写转正日期");
            if (p.regularizationDate() != null
                    && p.regularizationDate().isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai"))))
                throw bad("转正日期不能晚于今天");
            for (String salary : new String[] {p.probationSalary(), p.regularSalary()}) {
                if (salary != null && !salary.matches("[0-9]{1,14}([.][0-9]{1,2})?"))
                    throw bad("底薪金额须为非负金额，最多两位小数");
            }
            if (p.payrollCategory() == null
                    && p.regularized() == null
                    && p.salaryEffectiveFrom() == null
                    && p.probationSalary() == null
                    && p.regularSalary() == null) throw bad("请选择需要维护的字段");
        }
        String tenant = a.tenantId().toString();
        store.lock(tenant);
        profiles.update(tenant, c, a.principalId().toString());
    }

    @Transactional(
            readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<PayrollDetailView> export(PayrollQuery q) {
        return export(q, true);
    }

    @Transactional(
            readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<PayrollDetailView> exportSources(PayrollQuery q) {
        return export(q, false);
    }

    private List<PayrollDetailView> export(PayrollQuery q, boolean includeRecords) {
        var tenant = exportTenant(q);
        var rows = includeRecords ? store.export(tenant, q, "hr:payroll:read")
                : store.exportSources(tenant, q, "hr:payroll:read");
        requireExportSelection(q, rows, PayrollDetailView::id);
        return rows;
    }

    public List<PayrollExportSelectionView> exportSelection(PayrollQuery q) {
        var rows = store.exportSelection(exportTenant(q), q, "hr:payroll:read");
        requireExportSelection(q, rows, PayrollExportSelectionView::id);
        return rows;
    }

    private static String exportTenant(PayrollQuery q) {
        var a = actor("hr:payroll:read");
        month(q.month());
        var ids = q.payrollIds();
        if (ids != null) {
            if (ids.isEmpty() || ids.size() > 200) throw bad("每次请选择1至200张工资单导出");
            for (var id : ids) required(id, 64, "工资单ID");
            if (new HashSet<>(ids).size() != ids.size()) throw bad("勾选工资单不能重复");
        }
        return a.tenantId().toString();
    }

    private static <T> void requireExportSelection(PayrollQuery q, List<T> rows, Function<T, String> id) {
        var ids = q.payrollIds();
        if (ids != null && !rows.stream().map(id)
                .collect(Collectors.toSet()).equals(new HashSet<>(ids)))
            throw new com.rigour.shared.core.exception.BusinessException(
                    com.rigour.shared.core.api.ErrorCode.NOT_FOUND,
                    "部分勾选工资单已变更或无访问权限，请刷新列表后重新选择", List.of());
    }

    public PayrollDetailView reopen(String id, PayrollActionCommand c) {
        var a = actor("hr:payroll:confirm");
        checkAction(c);
        required(c.reason(), 500, "撤回原因");
        var result = store.reopen(a.tenantId().toString(), id, c, a.principalId().toString());
        log.info(
                "Payroll reopened tenant={} actor={} payrollId={}",
                a.tenantId(),
                a.principalId(),
                id);
        return result;
    }

    @Transactional
    public PayrollDetailView pay(String id, PayrollPaymentCommand c) {
        var a = actor("hr:payroll:paid");
        if (c == null) throw bad("缺少发放信息");
        request(c.requestId());
        revision(c.revision());
        money(c.amount(), true);
        required(c.referenceNo(), 128, "凭证号");
        required(c.reason(), 500, "发放说明");
        if (c.paidDate() == null || c.paidDate().isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai"))))
            throw bad("请填写不晚于今天的实际发放日期");
        String tenant = a.tenantId().toString();
        store.lock(tenant);
        var current = store.detail(tenant, id, "hr:payroll:paid");
        boolean retry =
                current.payments() != null
                        && current.payments().stream()
                                .anyMatch(payment -> c.requestId().equals(payment.requestId()));
        if ("CONFIRMED".equals(current.statusCode()) && !retry) {
            if (attendanceGate == null) throw new IllegalStateException("考勤发薪校验未初始化");
            attendanceGate.require(tenant, current, "hr:payroll:paid");
        }
        if (!retry
                && "CONFIRMED".equals(current.statusCode())
                && ruleReviews != null
                && ruleReviews.reviews(tenant, "PAYROLL", current.month()).stream()
                        .anyMatch(review -> review.subjectId().equals(id)))
            throw bad("该薪酬存在规则变更待复核任务，请先重新核算确认或登记复核说明后再发放");
        var result = store.pay(a.tenantId().toString(), id, c, a.principalId().toString());
        log.info(
                "Payroll payment registered tenant={} actor={} payrollId={}",
                a.tenantId(),
                a.principalId(),
                id);
        return result;
    }

    public PayrollCorrectionView correct(String id, PayrollCorrectionCommand c) {
        var a = actor("hr:payroll:confirm");
        if (c == null) throw bad("缺少补差信息");
        request(c.requestId());
        revision(c.revision());
        month(c.targetMonth());
        if (c.amount() == null || c.amount().signum() == 0) throw bad("补差金额不能为0，正数补发、负数冲回");
        money(c.amount().abs(), true);
        required(c.reason(), 500, "补差原因");
        var result = store.correct(a.tenantId().toString(), id, c, a.principalId().toString());
        log.info(
                "Payroll correction created tenant={} actor={} payrollId={}",
                a.tenantId(),
                a.principalId(),
                id);
        return result;
    }

    public void cancelCorrection(String id, String correctionId, PayrollActionCommand c) {
        var a = actor("hr:payroll:confirm");
        checkAction(c);
        required(c.reason(), 500, "作废原因");
        store.cancelCorrection(
                a.tenantId().toString(), id, correctionId, c, a.principalId().toString());
    }
}
