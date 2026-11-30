package com.rigour.hr.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.*;
import com.rigour.hr.application.port.out.*;
import com.rigour.hr.application.port.out.HrPayrollStore.SalaryTemplateAssignment;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.BusinessException;

import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

class HrPayrollSalaryTemplateServiceTest {
    private static final String WRITE = "hr:payroll-rule:write";
    private static final LocalDate LONG_TERM = LocalDate.of(9999, 12, 31);
    private static final YearMonth THIS_MONTH = YearMonth.now(ZoneId.of("Asia/Shanghai"));
    private static final YearMonth NEXT_MONTH = THIS_MONTH.plusMonths(1);
    private static final YearMonth LAST_MONTH = THIS_MONTH.minusMonths(1);
    private static final PayrollSchemeBaseSalary TEMPLATE_BASE = base("5500");
    private static final PayrollProrationPolicy PRORATION = new PayrollProrationPolicy("NONE", "NONE", "NONE");
    private static final Template TEMPLATE = new Template("template", 7L, "城市销售", "SALES", 1,
            TEMPLATE_BASE, new BigDecimal("2000"), PRORATION);

    private final HrPayrollSalaryTemplateStore templates = mock(HrPayrollSalaryTemplateStore.class);
    private final HrPayrollComponentStore catalog = mock(HrPayrollComponentStore.class);
    private final HrPayrollComponentService components = mock(HrPayrollComponentService.class);
    private final HrPayrollStore payroll = mock(HrPayrollStore.class);
    private final HrPayrollSalaryTemplateService service =
            new HrPayrollSalaryTemplateService(templates, catalog, components, payroll);
    private final UUID tenant = UUID.randomUUID();
    private final UUID actorId = UUID.randomUUID();
    private final Map<String, PayrollEmployeeView> employees = new LinkedHashMap<>();
    private final List<SalaryTemplateAssignment> assignments = new ArrayList<>();
    private final List<PayrollComponentVersionView> versions = new ArrayList<>();

    @BeforeEach
    void setUp() {
        authorize(actorId);
        when(payroll.departments(eq(tenant.toString()), anyString())).thenReturn(
                List.of(new PayrollDepartmentView(7L, null, "城市", 0)));
        when(templates.find(tenant.toString(), TEMPLATE.id())).thenReturn(Optional.of(TEMPLATE));
        when(templates.list(tenant.toString(), 7L)).thenReturn(List.of(TEMPLATE));
        when(payroll.employees(tenant.toString(), WRITE)).thenAnswer(call -> List.copyOf(employees.values()));
        when(payroll.employee(eq(tenant.toString()), anyString(), eq(WRITE)))
                .thenAnswer(call -> employees.get(call.getArgument(1)));
        when(payroll.salaryTemplateAssignments(eq(tenant.toString()), anyList(), any(), any()))
                .thenAnswer(call -> {
                    List<String> codes = call.getArgument(1);
                    return assignments.stream().filter(a -> codes.contains(a.employeeCode())).toList();
                });
        when(catalog.versions(tenant.toString())).thenAnswer(call -> List.copyOf(versions));
    }

    @AfterEach
    void clearAuthorization() {
        TestAuthorizationContext.clear();
    }

    @Test
    void previewsDepartmentIdentityAndEmploymentInTheSelectedMonth() {
        addEmployee("hire", 7L, NEXT_MONTH.atDay(7), null, "SALES");
        assignments.add(new SalaryTemplateAssignment("hire", 7L, "业务员",
                utc(NEXT_MONTH.atDay(7)).plusHours(9), null));

        addEmployee("moved", 7L, LAST_MONTH.atDay(1), null, "SALES");
        assignments.add(assignment("moved", 9L, "业务员", LAST_MONTH.atDay(1), NEXT_MONTH.atDay(15)));
        assignments.add(assignment("moved", 7L, "业务员", NEXT_MONTH.atDay(15), null));

        addEmployee("left", 7L, LAST_MONTH.atDay(1), THIS_MONTH.atEndOfMonth(), "SALES");
        addEmployee("manager", 7L, LAST_MONTH.atDay(1), null, "SALES");
        assignments.add(assignment("manager", 7L, "城市总", LAST_MONTH.atDay(1), null));

        addEmployee("left-in-month", 7L, LAST_MONTH.atDay(1), NEXT_MONTH.atDay(21), "SALES");
        assignments.add(new SalaryTemplateAssignment("left-in-month", 7L, "业务员", utc(LAST_MONTH.atDay(1)),
                utc(NEXT_MONTH.atDay(21)).plusHours(9)));

        addEmployee("former", 8L, LAST_MONTH.atDay(1), null, "SALES");
        assignments.add(assignment("former", 7L, "业务员", LAST_MONTH.atDay(1), NEXT_MONTH.plusMonths(1).atDay(1)));

        addEmployee("future", 7L, NEXT_MONTH.plusMonths(1).atDay(1), null, "SALES");
        addEmployee("subdepartment", 71L, LAST_MONTH.atDay(1), null, "SALES");
        assignments.add(assignment("subdepartment", 71L, "业务员", LAST_MONTH.atDay(1), null));

        var rows = preview(NEXT_MONTH);
        assertThat(rows).containsOnlyKeys("hire", "moved", "left", "manager", "left-in-month", "former", "future");
        assertThat(rows.get("hire").status()).isEqualTo(Status.CREATE);
        assertThat(rows.get("hire").message()).contains("部门规则待完善");
        assertThat(rows.get("left-in-month").status()).isEqualTo(Status.CREATE);
        assertThat(rows.get("former").status()).isEqualTo(Status.CREATE);
        assertThat(rows.get("moved").message()).contains("多");
        assertThat(rows.get("left").message()).contains("已离职");
        assertThat(rows.get("manager").message()).contains("身份不匹配");
        assertThat(rows.get("future").message()).contains("尚未入职");
        verifyNoInteractions(components);
    }

    @Test
    void sharedFieldsAreCopiedToIndividualVersionsAndPersonalPolicyIsPreserved() {
        addEstablished("create");
        addEstablished("update");
        var personal = new PayrollPersonalPolicy(List.of(THIS_MONTH.atDay(7)), "allowance",
                null, null, null, null, null, null);
        versions.add(version("original", "update", "SALES", LAST_MONTH, personal));
        var allowance = allowanceVersion(List.of(7L));
        versions.add(allowance);
        when(components.canReadAllowance(tenant.toString(), allowance)).thenReturn(true);

        var rows = preview(NEXT_MONTH);
        assertThat(rows.get("create").status()).isEqualTo(Status.CREATE);
        assertThat(rows.get("update").status()).isEqualTo(Status.UPDATE);
        assertThat(rows.get("update").currentBaseSalary()).isEqualTo(base("4000"));
        assertThat(rows.get("update").message()).doesNotContain("补贴规则");

        var result = service.apply(TEMPLATE.id(), new ApplyCommand(NEXT_MONTH.toString(), "batch",
                List.of(new Selection("update", "original"), new Selection("create", null))));
        assertThat(result).isEqualTo(new ApplyResult(1, 1));

        var saved = ArgumentCaptor.forClass(PayrollComponentSaveCommand.class);
        verify(components, times(2)).save(saved.capture());
        var created = saved.getAllValues().getFirst();
        var updated = saved.getAllValues().getLast();
        assertThat(created.previousId()).isNull();
        assertThat(created.definition().employeeCodes()).containsExactly("create");
        assertThat(created.definition().departmentIds()).isEmpty();
        assertThat(created.definition().salary().personalPolicy()).isNull();
        assertThat(updated.previousId()).isEqualTo("original");
        assertThat(updated.definition().employeeCodes()).containsExactly("update");
        assertThat(updated.definition().salary().personalPolicy()).isEqualTo(personal);
        assertThat(updated.definition().salary().baseSalary()).isEqualTo(TEMPLATE_BASE);
        assertThat(updated.definition().effectiveFrom()).isEqualTo(NEXT_MONTH.atDay(1));
        assertThat(updated.reason()).contains("城市销售 v1", "批次 batch");
        verify(payroll, never()).saveCalculation(anyString(), anyString(), anyString(), any(), any(), anyString());
    }

    @Test
    void blocksLockedMonthsPendingAndStoppedStandardsAsWellAsInapplicablePersonalAllowance() {
        for (var code : List.of("locked", "stopped", "pending", "bad-allowance", "existing")) {
            addEstablished(code);
        }
        when(payroll.lockedSalaryTemplateEmployees(eq(tenant.toString()), anyString(), anyList()))
                .thenReturn(Set.of("locked"));
        versions.add(version("stopped", "stopped", "SALES", LAST_MONTH, null,
                List.of(new PayrollComponentStateChange(1, THIS_MONTH.toString(), false, "测试", "actor", Instant.EPOCH))));
        versions.add(version("pending", "pending", "SALES", NEXT_MONTH, null));
        versions.add(version("bad-allowance", "bad-allowance", "SALES", LAST_MONTH,
                new PayrollPersonalPolicy(List.of(), "from-another-city", null, null, null, null, null, null)));
        versions.add(version("existing", "existing", "SALES", LAST_MONTH, null));
        var rows = preview(NEXT_MONTH);
        assertThat(rows.get("locked").message()).contains("已确认或发放");
        assertThat(rows.get("stopped").message()).contains("停用");
        assertThat(rows.get("pending").message()).contains("后续生效");
        assertThat(rows.get("bad-allowance").message()).contains("补贴版本不适用");
        assertThat(preview(THIS_MONTH).get("existing").message()).contains("未来月份");

        assertThatThrownBy(() -> service.apply(TEMPLATE.id(), new ApplyCommand(NEXT_MONTH.toString(), "blocked",
                List.of(new Selection("locked", null)))))
                .isInstanceOf(BusinessException.class).hasMessageContaining("已确认或发放");
        verifyNoInteractions(components);
    }

    @Test
    void blocksRetainingAPersonalAllowanceWhenTheOperatorCannotReadTheFullPlan() {
        addEstablished("first");
        addEstablished("second");
        var personal = new PayrollPersonalPolicy(List.of(), "allowance", null, null, null, null, null, null);
        versions.add(version("first-old", "first", "SALES", LAST_MONTH, personal));
        versions.add(version("second-old", "second", "SALES", LAST_MONTH, personal));
        var plan = allowanceVersion(List.of(7L, 9L));
        versions.add(plan);
        when(components.canReadAllowance(tenant.toString(), plan)).thenReturn(false);

        var rows = preview(NEXT_MONTH);
        assertThat(rows.values()).allSatisfy(row -> {
            assertThat(row.status()).isEqualTo(Status.BLOCKED);
            assertThat(row.message()).isEqualTo("无权核对个人关联的补贴方案，请由有权限的人员维护");
        });
        verify(components).canReadAllowance(tenant.toString(), plan);
        assertThatThrownBy(() -> service.apply(TEMPLATE.id(), new ApplyCommand(NEXT_MONTH.toString(), "narrow-scope",
                List.of(new Selection("first", "first-old"), new Selection("second", "second-old")))))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权核对个人关联的补贴方案");
        verify(components, never()).save(any());
    }

    @Test
    void staleEmployeeDepartmentOrVersionPreventsSavingAnySelectedEmployee() {
        addEstablished("first");
        addEstablished("selected");
        assertThat(preview(NEXT_MONTH).get("selected").status()).isEqualTo(Status.CREATE);

        assignments.removeIf(a -> a.employeeCode().equals("selected"));
        assignments.add(assignment("selected", 9L, "业务员", LAST_MONTH.minusYears(1).atDay(1), null));
        var command = new ApplyCommand(NEXT_MONTH.toString(), "changed-dept",
                List.of(new Selection("first", null), new Selection("selected", null)));
        assertThatThrownBy(() -> service.apply(TEMPLATE.id(), command))
                .isInstanceOf(BusinessException.class).hasMessageContaining("没有该部门");

        assignments.removeIf(a -> a.employeeCode().equals("selected"));
        assignments.add(assignment("selected", 7L, "业务员", LAST_MONTH.minusYears(1).atDay(1), null));
        versions.add(version("created-by-someone", "selected", "SALES", LAST_MONTH, null));
        assertThatThrownBy(() -> service.apply(TEMPLATE.id(), command))
                .isInstanceOf(BusinessException.class).hasMessageContaining("预检结果已变化");
        verifyNoInteractions(components);
    }

    @Test
    void retriesTheSameBatchWithoutWritingVersionsAndRejectsReusedIdWithDifferentPicks() {
        addEstablished("first");
        addEstablished("second");
        var holder = new HashMap<String, HrPayrollSalaryTemplateStore.Application>();
        doAnswer(call -> {
            var trace = new HrPayrollSalaryTemplateStore.Application(call.getArgument(4), call.getArgument(5));
            holder.put(call.getArgument(1), trace);
            return null;
        }).when(templates).saveApplication(eq(tenant.toString()), anyString(), anyString(),
                anyString(), anyString(), any(), anyString());
        when(templates.findApplication(eq(tenant.toString()), anyString()))
                .thenAnswer(call -> Optional.ofNullable(holder.get(call.getArgument(1))));
        var first = new Selection("first", null);
        var second = new Selection("second", null);
        assertThat(service.apply(TEMPLATE.id(), new ApplyCommand(LAST_MONTH.toString(), "repeat", List.of(first, second))))
                .isEqualTo(new ApplyResult(2, 0));
        assertThat(service.apply(TEMPLATE.id(), new ApplyCommand(LAST_MONTH.toString(), "repeat", List.of(second, first))))
                .isEqualTo(new ApplyResult(2, 0));
        assertThatThrownBy(() -> service.apply(TEMPLATE.id(),
                new ApplyCommand(LAST_MONTH.toString(), "repeat", List.of(second))))
                .isInstanceOf(BusinessException.class).hasMessageContaining("批次编号已使用");

        var retry = new ApplyCommand(LAST_MONTH.toString(), "repeat", List.of(first, second));
        authorize(UUID.randomUUID());
        assertThatThrownBy(() -> service.apply(TEMPLATE.id(), retry))
                .isInstanceOf(BusinessException.class).hasMessageContaining("批次编号已使用");
        authorize(actorId);
        when(payroll.employee(tenant.toString(), second.employeeCode(), WRITE))
                .thenThrow(new AuthorizationDeniedException(WRITE));
        assertThatThrownBy(() -> service.apply(TEMPLATE.id(), retry))
                .isInstanceOf(AuthorizationDeniedException.class);
        verify(components, times(2)).save(any());
    }

    @Test
    void invalidTemplateOrDepartmentOutsideDataScopeCannotBeSaved() {
        var invalid = new SaveCommand(7L, TEMPLATE.name(), TEMPLATE.role(), base("-1"),
                TEMPLATE.performanceBase(), PRORATION, null);
        assertThatThrownBy(() -> service.save(invalid)).isInstanceOf(BusinessException.class).hasMessageContaining("底薪");
        var outOfScope = new SaveCommand(9L, TEMPLATE.name(), TEMPLATE.role(), TEMPLATE_BASE,
                TEMPLATE.performanceBase(), PRORATION, null);
        assertThatThrownBy(() -> service.save(outOfScope)).isInstanceOf(AuthorizationDeniedException.class);
        verify(templates, never()).save(anyString(), any(), anyString());
    }

    private Map<String, Row> preview(YearMonth month) {
        return service.preview(TEMPLATE.id(), new PreviewCommand(month.toString())).rows().stream()
                .collect(Collectors.toMap(Row::employeeCode, r -> r));
    }

    private void authorize(UUID principal) {
        TestAuthorizationContext.set(new CallerIdentity("TENANT", principal, tenant, principal, null,
                UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("*:*:*")));
    }

    private void addEstablished(String code) {
        LocalDate date = LAST_MONTH.minusYears(1).atDay(1);
        addEmployee(code, 7L, date, null, "SALES");
        assignments.add(assignment(code, 7L, "业务员", date, null));
    }

    private void addEmployee(String code, long dept, LocalDate entry, LocalDate leave, String category) {
        employees.put(code, new PayrollEmployeeView(code, code, dept, "城市", null, entry, leave, category));
    }

    private static PayrollComponentVersionView version(String id, String employee, String role,
            YearMonth begins, PayrollPersonalPolicy personal) {
        return version(id, employee, role, begins, personal, List.of());
    }

    private static PayrollComponentVersionView allowanceVersion(List<Long> departments) {
        return new PayrollComponentVersionView("allowance", "allowance", 1,
                new PayrollComponentDefinition("销售补贴", "ALLOWANCE", "SALES", departments,
                        LAST_MONTH.atDay(1), LONG_TERM, null, null, null, null),
                "测试", "actor", Instant.EPOCH);
    }

    private static PayrollComponentVersionView version(String id, String employee, String role,
            YearMonth begins, PayrollPersonalPolicy personal, List<PayrollComponentStateChange> state) {
        var salary = new PayrollSalaryStandard(base("4000"), new BigDecimal("1000"), PRORATION, personal);
        return new PayrollComponentVersionView(id, id, 1,
                new PayrollComponentDefinition("原薪资标准", "SALARY", role, List.of(), begins.atDay(1),
                        LONG_TERM, salary, null, null, null, null, List.of(employee)),
                "测试", "actor", Instant.EPOCH, id, 1, false, state);
    }

    private static PayrollSchemeBaseSalary base(String amount) {
        return new PayrollSchemeBaseSalary("FIXED", new BigDecimal(amount), List.of(), null);
    }

    private static SalaryTemplateAssignment assignment(String code, long dept, String position, LocalDate from, LocalDate until) {
        return new SalaryTemplateAssignment(code, dept, position, utc(from), until == null ? null : utc(until));
    }

    private static LocalDateTime utc(LocalDate date) {
        return date.atStartOfDay().minusHours(8);
    }
}
