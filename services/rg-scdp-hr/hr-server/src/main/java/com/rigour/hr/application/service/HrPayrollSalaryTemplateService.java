package com.rigour.hr.application.service;

import static com.rigour.hr.application.service.HrPayrollService.actor;
import static com.rigour.hr.application.service.HrPayrollService.bad;
import static com.rigour.hr.application.service.HrPayrollService.month;
import static com.rigour.hr.application.service.HrPayrollService.required;

import com.rigour.hr.api.v1.model.PayrollComponentDefinition;
import com.rigour.hr.api.v1.model.PayrollComponentSaveCommand;
import com.rigour.hr.api.v1.model.PayrollComponentVersionView;
import com.rigour.hr.api.v1.model.PayrollEmployeeView;
import com.rigour.hr.api.v1.model.PayrollPersonalPolicy;
import com.rigour.hr.api.v1.model.PayrollSalaryStandard;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.*;
import com.rigour.hr.application.port.out.HrPayrollComponentStore;
import com.rigour.hr.application.port.out.HrPayrollSalaryTemplateStore;
import com.rigour.hr.application.port.out.HrPayrollStore;
import com.rigour.hr.application.port.out.HrPayrollStore.SalaryTemplateAssignment;
import com.rigour.hr.domain.payroll.PayrollEmployment;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
public class HrPayrollSalaryTemplateService {
    private static final String READ = "hr:payroll-rule:read";
    private static final String WRITE = "hr:payroll-rule:write";
    private static final ZoneId PAYROLL_ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDate LONG_TERM = LocalDate.of(9999, 12, 31);
    private static final BigDecimal FULL_BASE_PERCENT = BigDecimal.valueOf(100);
    private static final Set<String> ROLES = Set.of("SALES", "CITY_MANAGER", "TRAINEE_MANAGER", "HEADQUARTERS");
    private final HrPayrollSalaryTemplateStore templates;
    private final HrPayrollComponentStore catalog;
    private final HrPayrollComponentService components;
    private final HrPayrollStore payroll;

    public HrPayrollSalaryTemplateService(
            HrPayrollSalaryTemplateStore templates,
            HrPayrollComponentStore catalog,
            HrPayrollComponentService components,
            HrPayrollStore payroll) {
        this.templates = templates;
        this.catalog = catalog;
        this.components = components;
        this.payroll = payroll;
    }

    public List<Template> list(Long departmentId) {
        String tenant = actor(READ).tenantId().toString();
        requireDepartment(tenant, departmentId, READ);
        return templates.list(tenant, departmentId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Template save(SaveCommand command) {
        var caller = actor(WRITE);
        if (command == null) throw bad("请填写薪资模板");
        required(command.name(), 120, "模板名称");
        if (command.departmentId() == null || command.role() == null || !ROLES.contains(command.role())) {
            throw bad("请选择部门和有效的薪资身份");
        }
        var salary = new PayrollSalaryStandard(command.baseSalary(), command.performanceBase(), command.proration());
        var definition = new PayrollComponentDefinition(command.name(), "SALARY", command.role(),
                List.of(command.departmentId()), YearMonth.now(PAYROLL_ZONE).atDay(1), LONG_TERM,
                salary, null, null, null);
        requireValidSalary(definition);
        String tenant = caller.tenantId().toString();
        payroll.lock(tenant);
        requireDepartment(tenant, command.departmentId(), WRITE);
        validateTemplateAllowance(tenant, command);
        return templates.save(tenant, command, caller.principalId().toString());
    }

    private void validateTemplateAllowance(String tenant, SaveCommand command) {
        if (command.allowanceVersionId() == null) return;
        if (!"SALES".equals(command.role())) throw bad("仅销售薪资模板可以关联补贴方案");
        required(command.allowanceVersionId(), 36, "关联补贴方案");
        var rules = catalog.versions(tenant);
        var anchor = PayrollRuleResolver.allowanceAnchor(rules, command.allowanceVersionId());
        if (anchor == null) throw bad("关联补贴方案不存在");
        // Templates have no effective month. The chosen month is checked during preview and apply.
        var plan = rules.stream()
                .filter(v -> !v.deleted() && "ALLOWANCE".equals(v.definition().kind())
                        && v.ruleId().equals(anchor.ruleId())
                        && command.role().equals(v.definition().role())
                        && v.definition().departmentIds().contains(command.departmentId()))
                .max(Comparator.comparing((PayrollComponentVersionView v) -> v.id().equals(anchor.id()))
                        .thenComparingInt(PayrollComponentVersionView::version))
                .orElseThrow(() -> bad("关联补贴方案不适用模板的部门或人员身份"));
        if (!components.canReadAllowance(tenant, plan)) throw new AuthorizationDeniedException(READ);
    }

    @Transactional(readOnly = true)
    public Preview preview(String id, PreviewCommand command) {
        String tenant = actor(WRITE).tenantId().toString();
        if (command == null) throw bad("请选择生效月份");
        YearMonth m = month(command.month());
        var template = requireTemplate(tenant, id);
        requireLatest(tenant, template);
        var rows = candidates(tenant, template, m, payroll.employees(tenant, WRITE)).values().stream()
                .map(Candidate::row)
                .toList();
        return new Preview(rows);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApplyResult apply(String id, ApplyCommand command) {
        var caller = actor(WRITE);
        if (command == null) throw bad("请先选择生效月份和员工");
        YearMonth m = month(command.month());
        var picks = validateSelections(command);
        String tenant = caller.tenantId().toString();
        String actorId = caller.principalId().toString();
        payroll.lock(tenant);
        var template = requireTemplate(tenant, id);
        String digest = digest(actorId, template.id(), m, picks);
        var prior = templates.findApplication(tenant, command.requestId());
        if (prior.isPresent()) {
            if (!digest.equals(prior.get().digest())) throw conflict("批次编号已使用，请重新预检");
            for (var selected : picks) payroll.employee(tenant, selected.employeeCode(), WRITE);
            return prior.get().result();
        }
        requireLatest(tenant, template);
        var employees = new ArrayList<PayrollEmployeeView>();
        for (var selected : picks) {
            // Lock the employee row against concurrent assignment/profile writes until the batch commits.
            payroll.employeePositionName(tenant, selected.employeeCode(), WRITE);
            employees.add(payroll.employee(tenant, selected.employeeCode(), WRITE));
        }
        var candidates = candidates(tenant, template, m, employees);
        for (var selected : picks) {
            var candidate = candidates.get(selected.employeeCode());
            if (candidate == null) throw conflict("所选员工已不属于该部门，请重新预检");
            var row = candidate.row();
            if (row.status() == Status.BLOCKED || !Objects.equals(row.currentVersionId(), selected.expectedVersionId())) {
                throw conflict(row.employeeName() + "的预检结果已变化，请刷新后重试"
                        + (row.status() == Status.BLOCKED ? "（" + row.message() + "）" : ""));
            }
        }
        int created = 0;
        for (var selected : picks) {
            var candidate = candidates.get(selected.employeeCode());
            var row = candidate.row();
            String reason = "批量应用城市薪资模板 " + template.name() + " v" + template.version()
                    + "（" + template.id() + "），批次 " + command.requestId();
            components.save(new PayrollComponentSaveCommand(
                    "salary-template-" + digest(command.requestId(), selected.employeeCode()),
                    row.currentVersionId(), candidate.definition(), reason));
            if (row.status() == Status.CREATE) created++;
        }
        var result = new ApplyResult(created, picks.size() - created);
        templates.saveApplication(tenant, command.requestId(), id, m.toString(), digest, result, actorId);
        return result;
    }

    private Map<String, Candidate> candidates(
            String tenant, Template template, YearMonth month, List<PayrollEmployeeView> employees) {
        var today = LocalDate.now(PAYROLL_ZONE);
        var date = month.atDay(1);
        var codes = employees.stream().map(PayrollEmployeeView::employeeCode).toList();
        var assignments = payroll.salaryTemplateAssignments(tenant, codes, date, month.plusMonths(1).atDay(1))
                .stream().collect(Collectors.groupingBy(SalaryTemplateAssignment::employeeCode));
        var locked = payroll.lockedSalaryTemplateEmployees(tenant, month.toString(), codes);
        var rules = catalog.versions(tenant);
        Map<String, List<PayrollComponentVersionView>> salaries = new HashMap<>();
        for (var version : rules) {
            var definition = version.definition();
            if (version.deleted() || !"SALARY".equals(definition.kind()) || definition.employeeCodes() == null) continue;
            for (String code : definition.employeeCodes()) {
                salaries.computeIfAbsent(code, ignored -> new ArrayList<>()).add(version);
            }
        }
        var departmentIssues = PayrollRuleResolver.departmentRuleIssues(rules, template.role(),
                template.departmentId(), month, true);
        var issuesWithPersonalAllowance = "SALES".equals(template.role())
                ? PayrollRuleResolver.departmentRuleIssues(rules, template.role(), template.departmentId(), month, false)
                : departmentIssues;
        var allowanceReadScope = new HashMap<String, Boolean>();
        Predicate<PayrollComponentVersionView> allowanceReadable = plan -> allowanceReadScope.computeIfAbsent(
                plan.id(), ignored -> components.canReadAllowance(tenant, plan));
        Map<String, Candidate> result = new LinkedHashMap<>();
        for (var employee : employees) {
            String code = employee.employeeCode();
            var records = assignments.getOrDefault(code, List.of());
            if (!Objects.equals(template.departmentId(), employee.departmentId())
                    && records.stream().noneMatch(a -> Objects.equals(template.departmentId(), a.departmentId()))) {
                continue;
            }
            var candidate = evaluate(template, month, today, employee, records, locked.contains(code),
                    salaries.getOrDefault(code, List.of()), rules, allowanceReadable,
                    departmentIssues, issuesWithPersonalAllowance);
            result.put(code, candidate);
        }
        return result;
    }

    private Candidate evaluate(
            Template template, YearMonth month, LocalDate today, PayrollEmployeeView employee,
            List<SalaryTemplateAssignment> assignments, boolean locked, List<PayrollComponentVersionView> versions,
            List<PayrollComponentVersionView> rules, Predicate<PayrollComponentVersionView> allowanceReadable,
            List<String> departmentIssues, List<String> personalAllowanceIssues) {
        var employment = PayrollEmployment.forMonth(
                employee.entryDate(), employee.leaveDate(), employee.employmentStatus(), month);
        if (employment != PayrollEmployment.REGULAR) {
            var cause = switch (employment) {
                case NOT_STARTED -> "生效月份尚未入职";
                case LEFT_BEFORE_MONTH -> "生效月份前已离职";
                case MISSING_ENTRY_DATE -> "缺少入职日期";
                case MISSING_LEAVE_DATE -> "缺少离职日期";
                case INVALID_DATES -> "离职日期早于入职日期";
                case REGULAR -> throw new IllegalStateException("已在职");
            };
            return blocked(employee, cause, null);
        }

        var date = month.atDay(1);
        var salaryIssues = new ArrayList<String>();
        var current = PayrollRuleResolver.salaryVersion(versions, employee.employeeCode(), date, salaryIssues);
        if (locked) return blocked(employee, "当月工资已确认或发放", current);
        var appointment = appointment(template.departmentId(), employee, month, assignments);
        if (appointment.issue() != null) return blocked(employee, appointment.issue(), current);

        if (versions.stream().anyMatch(v -> v.definition().effectiveFrom().isAfter(today)
                || v.definition().effectiveFrom().isAfter(date))) {
            return blocked(employee, "已有后续生效的薪资标准，请在员工档案核对", current);
        }
        if (current == null && !versions.isEmpty()) {
            return blocked(employee, String.join("；", salaryIssues) + "，请在员工档案核对历史或停用版本", null);
        }
        if (current != null && (current.retired() || !current.enabledAt(today))) {
            return blocked(employee, "原标准已停用或废弃，请先在员工档案核对", current);
        }
        if (current != null && !date.isAfter(today)) {
            return blocked(employee, "已有个人薪资标准，修订须从未来月份生效", current);
        }

        var roles = appointment.roles();
        var oldRole = current == null ? null : current.definition().role();
        if (!roles.isEmpty() && (roles.size() != 1 || !roles.contains(template.role()))
                || oldRole != null && !Objects.equals(oldRole, template.role())) {
            return blocked(employee, "薪资身份不匹配，请核对员工任职和原标准", current);
        }
        if (roles.isEmpty() && oldRole == null) {
            return blocked(employee, "无法确认员工薪资身份，请先完善档案薪资类别", null);
        }

        PayrollPersonalPolicy personal = current == null ? null : current.definition().salary().personalPolicy();
        boolean personalLinked = personal != null && personal.allowanceVersionId() != null
                && !personal.allowanceVersionId().isBlank();
        String allowanceId = personalLinked ? personal.allowanceVersionId() : template.allowanceVersionId();
        List<String> messages = new ArrayList<>();
        if (allowanceId != null) {
            var plan = PayrollRuleResolver.linkedAllowance(rules, allowanceId, template.role(),
                    template.departmentId(), month);
            if (plan == null) {
                var reason = personalLinked ? "个人关联的补贴方案在所选部门、身份和月份没有有效版本，请在员工档案核对"
                        : "模板关联的补贴方案在所选部门、身份和月份没有有效版本，请核对模板";
                return blocked(employee, reason, current);
            }
            if (!allowanceReadable.test(plan)) {
                var reason = personalLinked ? "无权核对个人关联的补贴方案，请由有权限的人员维护"
                        : "无权核对模板关联的补贴方案，请由有权限的人员维护";
                return blocked(employee, reason, current);
            }
            messages.add((personalLinked ? "保留个人补贴：" : "使用模板补贴：")
                    + plan.definition().name() + " · v" + plan.version());
        }

        boolean sales = "SALES".equals(template.role());
        var appliedPolicy = templatePersonalPolicy(personal, allowanceId, sales);
        if (sales) messages.add("销售底薪在试用期及结束后均按100%设置，仍按出勤折算");
        var salary = new PayrollSalaryStandard(template.baseSalary(), template.performanceBase(),
                template.proration(), appliedPolicy);
        var definition = new PayrollComponentDefinition(
                current == null ? template.name() : current.definition().name(),
                "SALARY", template.role(), List.of(), date,
                current == null ? LONG_TERM : current.definition().effectiveTo(),
                salary, null, null, null, null, List.of(employee.employeeCode()));
        var validation = PayrollSchemeValidator.component(definition);
        if (!validation.errors().isEmpty()) return blocked(employee, String.join("；", validation.errors()), current);
        var ruleIssues = allowanceId == null ? departmentIssues : personalAllowanceIssues;
        if (!ruleIssues.isEmpty()) messages.add("部门规则待完善：" + String.join("；", ruleIssues));
        var message = messages.isEmpty() ? null : String.join("。", messages);
        return new Candidate(row(employee, current == null ? Status.CREATE : Status.UPDATE, message, current), definition);
    }

    private static PayrollPersonalPolicy templatePersonalPolicy(
            PayrollPersonalPolicy policy, String allowanceId, boolean sales) {
        if (policy == null) {
            return allowanceId == null ? null
                    : new PayrollPersonalPolicy(List.of(), allowanceId, null, null, null, null, null, null);
        }
        // The salary calculator uses these ratios only when a probation end date is configured.
        boolean standardizeBase = sales && policy.probationUntil() != null
                && (policy.probationBasePercent() == null
                        || policy.probationBasePercent().compareTo(FULL_BASE_PERCENT) != 0
                        || policy.postProbationBasePercent() != null
                                && policy.postProbationBasePercent().compareTo(FULL_BASE_PERCENT) != 0);
        String appliedAllowance = allowanceId == null ? policy.allowanceVersionId() : allowanceId;
        if (!standardizeBase && Objects.equals(appliedAllowance, policy.allowanceVersionId())) return policy;
        return new PayrollPersonalPolicy(policy.exemptDays(), appliedAllowance, policy.probationUntil(),
                standardizeBase ? FULL_BASE_PERCENT : policy.probationBasePercent(),
                policy.protectionUntil(), policy.salaryChangeDate(), policy.baseAfterChange(),
                policy.performanceAfterChange(),
                standardizeBase ? FULL_BASE_PERCENT : policy.postProbationBasePercent());
    }

    private static Appointment appointment(
            long department, PayrollEmployeeView employee, YearMonth month,
            List<SalaryTemplateAssignment> assignments) {
        LocalDate first = employee.entryDate().isAfter(month.atDay(1)) ? employee.entryDate() : month.atDay(1);
        LocalDate last = ConfiguredPayrollService.lastEmploymentDay(employee.leaveDate(), month);
        var from = first.atStartOfDay(PAYROLL_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        var until = last.plusDays(1).atStartOfDay(PAYROLL_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        var inWindow = assignments.stream()
                .filter(a -> a.payrollFromUtc().isBefore(until) && (a.untilUtc() == null || a.untilUtc().isAfter(from)))
                .sorted(Comparator.comparing(SalaryTemplateAssignment::payrollFromUtc)).toList();
        var departments = inWindow.stream().map(SalaryTemplateAssignment::departmentId).collect(Collectors.toSet());
        if (departments.size() > 1) return new Appointment(Set.of(), "月内存在多个任职部门，请在员工档案核对");
        if (!departments.contains(department)) return new Appointment(Set.of(), "生效月份没有该部门的任职");
        var roles = new HashSet<String>();
        var covered = first.minusDays(1);
        for (var row : inWindow) {
            var startDay = row.payrollFromUtc().atOffset(ZoneOffset.UTC).atZoneSameInstant(PAYROLL_ZONE).toLocalDate();
            if (startDay.isAfter(covered.plusDays(1))) break;
            var endDay = row.untilUtc() == null ? last
                    : row.untilUtc().minusNanos(1).atOffset(ZoneOffset.UTC).atZoneSameInstant(PAYROLL_ZONE).toLocalDate();
            if (endDay.isAfter(covered)) covered = endDay;
            String role = assignmentRole(row.positionName(), employee.payrollCategory());
            if (role != null) roles.add(role);
        }
        if (covered.isBefore(last)) return new Appointment(Set.of(), "在职区间的任职记录不完整，请先核对");
        return new Appointment(roles, null);
    }

    private static String assignmentRole(String position, String category) {
        return switch (Objects.toString(position, "").strip()) {
            case "城市总" -> "CITY_MANAGER";
            case "见习城市总" -> "TRAINEE_MANAGER";
            default -> category != null && ROLES.contains(category) ? category : null;
        };
    }

    private Template requireTemplate(String tenant, String id) {
        var template = templates.find(tenant, id)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "城市薪资模板不存在", List.of()));
        requireDepartment(tenant, template.departmentId(), WRITE);
        return template;
    }

    private void requireLatest(String tenant, Template template) {
        if (templates.list(tenant, template.departmentId()).stream().noneMatch(t -> t.id().equals(template.id()))) {
            throw conflict("城市薪资模板已有新版本，请重新选择模板");
        }
    }

    private void requireDepartment(String tenant, Long departmentId, String action) {
        if (departmentId == null || departmentId <= 0) throw bad("请选择部门");
        if (payroll.departments(tenant, action).stream().noneMatch(d -> departmentId.equals(d.id()))) {
            throw new AuthorizationDeniedException(action);
        }
    }

    private static List<Selection> validateSelections(ApplyCommand command) {
        required(command.requestId(), 80, "批次编号");
        if (command.selections() == null || command.selections().isEmpty() || command.selections().size() > 100) {
            throw bad("每次请选择1至100名员工");
        }
        var codes = new HashSet<String>();
        for (var selected : command.selections()) {
            if (selected == null) throw bad("选择的员工不能为空");
            required(selected.employeeCode(), 50, "员工编号");
            if (selected.expectedVersionId() != null) required(selected.expectedVersionId(), 36, "现有薪资版本");
            if (!codes.add(selected.employeeCode())) throw bad("同一批次不能重复选择员工");
        }
        return command.selections().stream().sorted(Comparator.comparing(Selection::employeeCode)).toList();
    }

    private static void requireValidSalary(PayrollComponentDefinition definition) {
        var result = PayrollSchemeValidator.component(definition);
        if (!result.errors().isEmpty()) throw bad(String.join("；", result.errors()));
    }

    private static Candidate blocked(PayrollEmployeeView employee, String reason, PayrollComponentVersionView current) {
        return new Candidate(row(employee, Status.BLOCKED, reason, current), null);
    }

    private static Row row(
            PayrollEmployeeView employee, Status status, String reason, PayrollComponentVersionView current) {
        var salary = current == null ? null : current.definition().salary();
        return new Row(employee.employeeCode(), employee.employeeName(), status, reason,
                current == null ? null : current.id(),
                salary == null ? null : salary.baseSalary(),
                salary == null ? null : salary.performanceBase());
    }

    private static String digest(String actorId, String templateId, YearMonth month, List<Selection> picks) {
        var fields = new ArrayList<String>();
        fields.add(actorId);
        fields.add(templateId);
        fields.add(month.toString());
        for (var pick : picks) {
            fields.add(pick.employeeCode());
            fields.add(pick.expectedVersionId());
        }
        return digest(fields.toArray(String[]::new));
    }

    private static String digest(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                if (field == null) {
                    digest.update((byte) 0);
                    continue;
                }
                var bytes = field.getBytes(StandardCharsets.UTF_8);
                digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) ':');
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static BusinessException conflict(String reason) {
        return new BusinessException(ErrorCode.CONFLICT, reason, List.of());
    }

    private record Candidate(Row row, PayrollComponentDefinition definition) {}

    private record Appointment(Set<String> roles, String issue) {}
}
