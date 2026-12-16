package com.rigour.hr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.rigour.hr.api.HrPayrollComponentController;
import com.rigour.hr.api.HrPayrollController;
import com.rigour.hr.api.HrPayrollPerformanceExportController;
import com.rigour.hr.api.HrPayrollSalaryTemplateController;
import com.rigour.hr.api.v1.model.PayrollAllowanceStandard;
import com.rigour.hr.api.v1.model.PayrollComponentActionCommand;
import com.rigour.hr.api.v1.model.PayrollComponentDefinition;
import com.rigour.hr.api.v1.model.PayrollComponentSaveCommand;
import com.rigour.hr.api.v1.model.PayrollPaymentCommand;
import com.rigour.hr.api.v1.model.PayrollPerformanceStandard;
import com.rigour.hr.api.v1.model.PayrollPersonalPolicy;
import com.rigour.hr.api.v1.model.PayrollQuery;
import com.rigour.hr.api.v1.model.PayrollSalaryStandard;
import com.rigour.hr.api.v1.model.PayrollSchemeAllowance;
import com.rigour.hr.api.v1.model.PayrollSchemeBaseSalary;
import com.rigour.hr.application.port.out.HrAttendanceStore;
import com.rigour.hr.application.port.out.HrPayrollComponentStore;
import com.rigour.hr.application.port.out.HrPayrollStore;
import com.rigour.hr.application.port.out.TargetSettingsStore;
import com.rigour.hr.application.service.HrPayrollCommissionReviewService;
import com.rigour.hr.application.service.HrPayrollPerformanceExportService;
import com.rigour.hr.application.service.HrPayrollWorkflowService;
import com.rigour.hr.application.service.PayrollSchemeTestFixture;
import com.rigour.hr.application.service.PayrollSettlementAttribution;
import com.rigour.hr.infrastructure.integration.HttpHrPayrollSource;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.ContextTrustProperties;
import com.rigour.shared.context.OutboundContextHeaders;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.context.RequestContextFilter;
import com.rigour.shared.context.RequestHeaders;
import com.rigour.shared.context.TestAuthorizationContext;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.web.GlobalExceptionHandler;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class HrApplicationTests {

    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4")
                    .withDatabaseName("rigour_hr")
                    .withUsername("rigour_hr_test")
                    .withPassword("rigour_hr_test_password");

    static {
        MYSQL.withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_general_ci");
        MYSQL.withUrlParam("connectionCollation", "utf8mb4_general_ci");
        MYSQL.withUrlParam("connectionTimeZone", "UTC");
        MYSQL.withUrlParam("forceConnectionTimeZoneToSession", "true");
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    @Autowired private JdbcTemplate jdbcTemplate;

    @Autowired private com.rigour.hr.application.port.out.HrOrganizationStore organizations;

    @Autowired private com.rigour.hr.application.port.out.HrPositionStore positionStore;

    @Autowired private com.rigour.hr.application.port.out.HrEmployeeStore employeeResolution;

    @Autowired private HrPayrollStore payroll;

    @Autowired private HrAttendanceStore attendance;

    @Autowired private HrPayrollComponentStore payrollComponents;

    @Autowired private HrPayrollWorkflowService payrollWorkflow;

    @Autowired private TargetSettingsStore payrollTargets;

    @Autowired private HrPayrollCommissionReviewService payrollCommissionReview;

    @Autowired private HrPayrollController payrollController;

    @Autowired private HrPayrollSalaryTemplateController salaryTemplates;

    @Autowired private HrPayrollComponentController payrollComponentController;

    @Autowired private tools.jackson.databind.ObjectMapper json;

    @Test
    void reenabledAllowanceUpdatesLinkedEmployeesAndTemplatesWithoutChangingSavedPayroll() throws Exception {
        var zone = ZoneId.of("Asia/Shanghai");
        var currentMonth = YearMonth.now(zone);
        var month = currentMonth.plusMonths(1);
        var fixture = latePayrollAssignment(
                payrollTestTime(currentMonth.atDay(1)), payrollTestTime(currentMonth.atDay(1)));
        var tenant = fixture.tenant();
        var department = fixture.first();
        addTemplateEmployee(tenant, "NEW", department, month.atDay(10), "SALES");
        addTemplateEmployee(tenant, "FUTURE", department, month.atDay(1), "SALES");
        addTemplateEmployee(tenant, "LOCKED", department, month.atDay(1), "SALES");
        addTemplateEmployee(tenant, "PAID", department, month.atDay(1), "SALES");
        addTemplateEmployee(tenant, "OUTSIDE", fixture.next(), month.atDay(1), "SALES");
        addTemplateEmployee(tenant, "TRANSFER", fixture.next(), currentMonth.atDay(1), "SALES");
        var transfer = payrollTestTime(month.atDay(12));
        jdbcTemplate.update("""
                UPDATE hr_employee_assignment SET effective_to=?
                WHERE tenant_id=? AND employee_code='TRANSFER'
                """, transfer, tenant);
        jdbcTemplate.update("""
                UPDATE hr_employee SET department_id=?
                WHERE tenant_id=? AND employee_code='TRANSFER'
                """, department, tenant);
        addTemplateAssignment(tenant, "TRANSFER", department, transfer);
        insertPayrollEvidence(tenant, "E1", currentMonth.toString(), "CONFIRMED", "SALES", "FULLY_PAID", "FULL:A");
        insertPayrollEvidence(tenant, "LOCKED", month.toString(), "CONFIRMED", "SALES", "FULLY_PAID", "FULL:B");
        insertPayrollEvidence(tenant, "PAID", month.toString(), "PAID", "SALES", "FULLY_PAID", "FULL:C");
        jdbcTemplate.update("UPDATE hr_payroll SET department_id=? WHERE tenant_id=?", department, tenant);
        var before = templateTestPayroll(tenant);

        var mvc = MockMvcBuilders.standaloneSetup(salaryTemplates, payrollComponentController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters((request, response, chain) -> {
                    RequestContext.set(UUID.randomUUID().toString(), "zh-CN");
                    try {
                        chain.doFilter(request, response);
                    } finally {
                        RequestContext.clear();
                    }
                }).build();
        var proration = PayrollSchemeTestFixture.definition().proration();
        authorizeSalaryTemplates(tenant, null);
        try {
            String componentsPath = "/api/v1/hr/payroll/components";
            var originalAllowance = salaryRequest(mvc, post(componentsPath),
                    templateTestAllowance(department, currentMonth, null, "500"));
            var personalAllowanceId = originalAllowance.get("id").asText();
            var policy = new PayrollPersonalPolicy(List.of(month.atDay(5)), personalAllowanceId, month.atDay(20),
                    new BigDecimal("80"), null, null, null, null, new BigDecimal("90"));
            var oldSalary = new PayrollSalaryStandard(templateTestBase("5200"), new BigDecimal("800"),
                    proration, policy);
            var previous = salaryRequest(mvc, post("/api/v1/hr/payroll/components"),
                    salaryTestCommand("E1", currentMonth, oldSalary)).get("id").asText();
            salaryRequest(mvc, post("/api/v1/hr/payroll/components"),
                    salaryTestCommand("FUTURE", month.plusMonths(1), oldSalary));

            String path = "/api/v1/hr/payroll/salary-templates";
            var template = salaryRequest(mvc, post(path), Map.of("departmentId", department,
                    "role", "SALES", "name", "城市销售", "baseSalary", templateTestBase("6100"),
                    "performanceBase", new BigDecimal("1000"), "proration", proration,
                    "allowanceVersionId", personalAllowanceId));
            var templateId = template.get("id").asText();
            var previewPath = path + "/" + templateId + "/preview";
            var previewMonth = Map.of("month", month.toString());
            assertLinkedAllowancePreview(salaryRequest(mvc, post(previewPath), previewMonth), "销售补贴 · v1");

            var stopped = salaryRequest(mvc, post(componentsPath + "/" + personalAllowanceId + "/actions"),
                    new PayrollComponentActionCommand(UUID.randomUUID().toString(), "DISABLE",
                            originalAllowance.get("revision").asInt(), 0, "停用补贴后修改"));
            var stoppedState = stopped.get("rule").get("stateChanges").get(0);
            assertThat(stoppedState.get("enabled").asBoolean()).isFalse();
            assertThat(stopped.path("payrollReviews").asInt()).isEqualTo(3);
            assertLinkedAllowancePreview(salaryRequest(mvc, post(previewPath), previewMonth), null);

            var edit = templateTestAllowance(department, currentMonth, personalAllowanceId, "650");
            var nextAllowance = salaryRequest(mvc, post(componentsPath),
                    new PayrollComponentSaveCommand(edit.requestId(), edit.previousId(), edit.definition(),
                            edit.reason(), false, originalAllowance.get("revision").asInt()));
            var nextAllowanceId = nextAllowance.get("id").asText();
            assertThat(nextAllowanceId).isNotEqualTo(personalAllowanceId);
            assertThat(nextAllowance.get("ruleId")).isEqualTo(originalAllowance.get("ruleId"));
            assertThat(nextAllowance.get("version").asInt()).isEqualTo(2);
            assertLinkedAllowancePreview(salaryRequest(mvc, post(previewPath), previewMonth), null);

            var enabled = salaryRequest(mvc, post(componentsPath + "/" + nextAllowanceId + "/actions"),
                    new PayrollComponentActionCommand(UUID.randomUUID().toString(), "ENABLE",
                            nextAllowance.get("revision").asInt(), stoppedState.get("revision").asInt(),
                            "重新启用新版补贴"));
            assertThat(enabled.path("rule").path("id").asText()).isEqualTo(nextAllowanceId);
            assertThat(enabled.path("payrollReviews").asInt()).isEqualTo(3);
            assertThat(template.get("allowanceVersionId").asText()).isEqualTo(personalAllowanceId);
            mvc.perform(get(path).param("departmentId", String.valueOf(department)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.requestId").isString())
                    .andExpect(jsonPath("$.data[0].id").value(templateId))
                    .andExpect(jsonPath("$.data[0].allowanceVersionId").value(personalAllowanceId));
            var preview = salaryRequest(mvc, post(previewPath), previewMonth);
            var statusByEmployee = new java.util.HashMap<String, String>();
            var messageByEmployee = new java.util.HashMap<String, String>();
            preview.get("rows").forEach(row -> {
                var code = row.get("employeeCode").asText();
                statusByEmployee.put(code, row.get("status").asText());
                messageByEmployee.put(code, row.path("message").asText());
            });
            assertThat(statusByEmployee).containsEntry("NEW", "CREATE").containsEntry("E1", "UPDATE")
                    .containsEntry("FUTURE", "BLOCKED").containsEntry("TRANSFER", "BLOCKED")
                    .containsEntry("LOCKED", "BLOCKED").containsEntry("PAID", "BLOCKED")
                    .doesNotContainKey("OUTSIDE");
            assertThat(messageByEmployee.get("E1")).contains("保留个人补贴：销售补贴 · v2");
            assertThat(messageByEmployee.get("NEW")).contains("使用模板补贴：销售补贴 · v2");
            assertThat(templateTestPayroll(tenant)).isEqualTo(before);

            var selection = new java.util.LinkedHashMap<String, Object>();
            selection.put("employeeCode", "NEW");
            selection.put("expectedVersionId", null);
            var createRequest = Map.of("month", month.toString(), "requestId", UUID.randomUUID().toString(),
                    "selections", List.of(selection));
            var apply = path + "/" + templateId + "/apply";
            var lockedSelection = new java.util.LinkedHashMap<>(selection);
            lockedSelection.put("employeeCode", "LOCKED");
            mvc.perform(post(apply).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("month", month.toString(),
                            "requestId", UUID.randomUUID().toString(), "selections", List.of(selection, lockedSelection)))))
                    .andExpect(status().isConflict());
            assertThat(payrollComponents.versions(tenant).stream().filter(version ->
                    version.definition().employeeCodes().contains("NEW"))).isEmpty();

            var created = salaryRequest(mvc, post(apply), createRequest);
            assertThat(created.get("created").asInt()).isEqualTo(1);
            assertThat(created.get("updated").asInt()).isZero();
            assertThat(salaryRequest(mvc, post(apply), createRequest)).isEqualTo(created);
            assertThat(payrollComponents.versions(tenant).stream().filter(version ->
                    version.definition().employeeCodes().contains("NEW")))
                    .singleElement().satisfies(version -> assertThat(
                            version.definition().salary().personalPolicy().allowanceVersionId())
                            .isEqualTo(personalAllowanceId));
            assertThat(payrollComponents.versions(tenant).stream().filter(version ->
                    version.definition().employeeCodes().contains("E1"))).hasSize(1);

            var updateRequest = Map.of("month", month.toString(), "requestId", UUID.randomUUID().toString(),
                    "selections", List.of(Map.of("employeeCode", "E1", "expectedVersionId", previous)));
            assertThat(salaryRequest(mvc, post(apply), updateRequest).get("updated").asInt()).isEqualTo(1);
            mvc.perform(post(apply).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("month", month.toString(),
                            "requestId", UUID.randomUUID().toString(), "selections", updateRequest.get("selections")))))
                    .andExpect(status().is4xxClientError());
            var employeeRules = payrollComponents.versions(tenant).stream()
                    .filter(row -> row.definition().employeeCodes().contains("E1"))
                    .sorted(java.util.Comparator.comparingInt(com.rigour.hr.api.v1.model.PayrollComponentVersionView::version))
                    .toList();
            assertThat(employeeRules).hasSize(2);
            assertThat(employeeRules.getFirst().id()).isEqualTo(previous);
            var revised = employeeRules.getLast();
            assertThat(revised.ruleId()).isEqualTo(employeeRules.getFirst().ruleId());
            assertThat(revised.definition().effectiveFrom()).isEqualTo(month.atDay(1));
            assertThat(employeeRules.getFirst().definition().salary().personalPolicy()).isEqualTo(policy);
            var revisedPolicy = revised.definition().salary().personalPolicy();
            assertThat(revisedPolicy).usingRecursiveComparison()
                    .ignoringFields("probationBasePercent", "postProbationBasePercent").isEqualTo(policy);
            assertThat(revisedPolicy.probationBasePercent()).isEqualByComparingTo("100");
            assertThat(revisedPolicy.postProbationBasePercent()).isEqualByComparingTo("100");
            assertThat(revised.definition().salary().baseSalary().fixedAmount())
                    .isEqualByComparingTo("6100");

            var nextTemplate = salaryRequest(mvc, post(path), Map.of("departmentId", department,
                    "role", "SALES", "name", "城市销售", "baseSalary", templateTestBase("6500"),
                    "performanceBase", new BigDecimal("1000"), "proration", proration, "previousId", templateId));
            assertThat(nextTemplate.path("allowanceVersionId").asText(null)).isNull();
            mvc.perform(get(path).param("departmentId", String.valueOf(department)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].id").value(nextTemplate.get("id").asText()));
            mvc.perform(post(path + "/" + templateId + "/preview").contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("month", month.toString()))))
                    .andExpect(status().isConflict());
            assertThat(salaryRequest(mvc, post(apply), createRequest)).isEqualTo(created);
            mvc.perform(get("/api/v1/hr/payroll/components").param("kind", "SALARY").param("employeeCode", "E1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2));
            assertThat(templateTestPayroll(tenant)).isEqualTo(before);

            var outside = salaryRequest(mvc, post(path), Map.of("departmentId", fixture.next(),
                    "role", "SALES", "name", "其他城市销售", "baseSalary", templateTestBase("6400"),
                    "performanceBase", new BigDecimal("1000"), "proration", proration));
            authorizeSalaryTemplates(tenant, department);
            mvc.perform(get(path).param("departmentId", String.valueOf(fixture.next())))
                    .andExpect(status().isForbidden());
            mvc.perform(post(path + "/" + outside.get("id").asText() + "/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("month", month.toString()))))
                    .andExpect(status().isForbidden());

            authorizeSalaryTemplates(UUID.randomUUID().toString(), null);
            mvc.perform(post(path + "/" + templateId + "/preview").contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("month", month.toString()))))
                    .andExpect(status().is4xxClientError());
        } finally {
            TestAuthorizationContext.clear();
        }
    }

    private static void assertLinkedAllowancePreview(tools.jackson.databind.JsonNode preview, String expected) {
        assertThat(preview.get("rows"))
                .filteredOn(row -> Set.of("E1", "NEW").contains(row.path("employeeCode").asText()))
                .hasSize(2)
                .allSatisfy(row -> {
                    if (expected == null) {
                        assertThat(row.path("status").asText()).isEqualTo("BLOCKED");
                        assertThat(row.path("message").asText()).contains("没有有效版本");
                    } else {
                        assertThat(row.path("message").asText()).contains(expected);
                    }
                });
    }

    private tools.jackson.databind.JsonNode salaryRequest(MockMvc mvc, MockHttpServletRequestBuilder request,
            Object body) throws Exception {
        var response = mvc.perform(request.contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("data");
    }

    private static PayrollSchemeBaseSalary templateTestBase(String amount) {
        return new PayrollSchemeBaseSalary("FIXED", new BigDecimal(amount), List.of(), null);
    }

    private static PayrollComponentSaveCommand templateTestAllowance(long department, YearMonth month,
            String previousId, String amount) {
        var allowance = new PayrollAllowanceStandard(
                List.of(new PayrollSchemeAllowance("TRAVEL", "交通补贴", new BigDecimal(amount))),
                "CONFIRMED_ATTENDANCE");
        return new PayrollComponentSaveCommand(UUID.randomUUID().toString(), previousId,
                new PayrollComponentDefinition("销售补贴", "ALLOWANCE", "SALES", List.of(department),
                        month.atDay(1), LocalDate.of(9999, 12, 31), null, null, null, null, allowance, List.of()),
                "模板补贴验收");
    }

    private static PayrollComponentSaveCommand salaryTestCommand(String employee, YearMonth month,
            PayrollSalaryStandard salary) {
        return new PayrollComponentSaveCommand(UUID.randomUUID().toString(), null,
                new PayrollComponentDefinition("个人薪资", "SALARY", "SALES", List.of(), month.atDay(1),
                        LocalDate.of(9999, 12, 31), salary, null, null, null, null, List.of(employee)),
                "单人维护验收");
    }

    private LocalDateTime payrollTestTime(LocalDate localDate) {
        return localDate.atStartOfDay(ZoneId.of("Asia/Shanghai"))
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private void addTemplateEmployee(String tenant, String code, long department, LocalDate entry, String role) {
        var timestamp = payrollTestTime(entry);
        jdbcTemplate.update("""
                INSERT INTO hr_employee(tenant_id,employee_code,employee_name,department_id,
                    primary_position_code,entry_date,payroll_category) VALUES(?,?,?,?, 'SALES',?,?)
                """, tenant, code, code, department, timestamp, role);
        addTemplateAssignment(tenant, code, department, timestamp);
    }

    private void addTemplateAssignment(String tenant, String code, long department, LocalDateTime timestamp) {
        jdbcTemplate.update("""
                INSERT INTO hr_employee_assignment(tenant_id,employee_code,department_id,
                    department_name_snapshot,position_code,position_name_snapshot,effective_from,actor_id)
                VALUES(?,?,?,'部门快照','SALES','销售',?,'HR')
                """, tenant, code, department, timestamp);
    }

    private List<Map<String, Object>> templateTestPayroll(String tenant) {
        return jdbcTemplate.queryForList("""
                SELECT * FROM hr_payroll WHERE tenant_id=? ORDER BY id
                """, tenant);
    }

    private void authorizeSalaryTemplates(String tenant, Long department) {
        authorizePayrollScope(tenant, department, Set.of("hr:payroll-rule:read", "hr:payroll-rule:write", "hr:payroll:read"));
    }

    private void authorizePayrollScope(String tenant, Long department, Set<String> permissions) {
        var tenantId = UUID.fromString(tenant);
        var user = UUID.randomUUID();
        var caller = new CallerIdentity("TENANT", user, tenantId, user, null, UUID.randomUUID(),
                1, 1, 1, Set.of(), permissions);
        var none = new SupplyAuthorizationView.Limit("NONE", List.of());
        var departments = department == null ? none
                : new SupplyAuthorizationView.Limit("SPECIFIED", List.of(department.toString()));
        var scope = new SupplyAuthorizationView.Clause(UUID.randomUUID(), "EMPLOYEE", "ALL",
                departments, none, none, false);
        for (var permission : permissions) {
            org.mockito.Mockito.when(authorizations.authorization(caller, permission)).thenReturn(
                    new SupplyAuthorizationView("ACTIVE", tenantId, user, "HR", 1, 1, 1, 1, permissions,
                            permission, true, List.of(scope), none, none));
        }
        TestAuthorizationContext.set(caller);
    }

    @Test
    void historicalPayrollRemainsVisibleWhenItsEmployeeIsOutsideTheCurrentAttendanceRoster() {
        var fixture = latePayrollAssignment();
        var tenant = fixture.tenant();
        var month = YearMonth.of(2026, 10);
        var first = fixture.first();
        addTemplateEmployee(tenant, "ACTIVE", first, LocalDate.of(2026, 1, 1), "SALES");
        addTemplateEmployee(tenant, "LEFT", first, LocalDate.of(2026, 1, 1), "SALES");
        addTemplateEmployee(tenant, "TRANSFERRED", fixture.next(), LocalDate.of(2026, 1, 1), "SALES");
        jdbcTemplate.update("""
                UPDATE hr_employee SET leave_date=?,employment_status='LEFT'
                WHERE tenant_id=? AND employee_code='LEFT'
                """, payrollTestTime(month.atDay(1).minusDays(1)), tenant);
        var employees = List.of("ACTIVE", "LEFT", "TRANSFERRED");
        for (var code : employees) {
            insertPayrollEvidence(tenant, code, month.toString(), "CONFIRMED", "SALES", "FULLY_PAID", code);
            jdbcTemplate.update("""
                    INSERT INTO hr_attendance_note(tenant_id,attendance_month,employee_code,updated_by,
                        attendance_status,confirmed_snapshot_json)
                    VALUES(?,?,?,'HR','CONFIRMED',JSON_OBJECT('attendanceStatus','CONFIRMED','revision',1))
                    """, tenant, month.toString(), code);
        }
        jdbcTemplate.update("UPDATE hr_payroll SET department_id=? WHERE tenant_id=?", first, tenant);
        var before = templateTestPayroll(tenant);

        authorizePayrollScope(tenant, first, Set.of("hr:payroll:read", "hr:payroll:paid"));
        try {
            var filters = new PayrollQuery(0, 20, month.toString(), null, null, null);
            var workspace = payrollController.workspace(filters, true).data();
            assertThat(workspace.total()).isEqualTo(3);
            assertThat(workspace.summary().statusCounts()).containsEntry("CONFIRMED", 3L);
            assertThat(workspace.items()).extracting(item -> item.employeeCode()).containsExactlyElementsOf(employees);
            assertThat(workspace.items().getFirst().paymentBlockReason()).isNull();
            assertThat(workspace.items().subList(1, 3)).allSatisfy(item -> {
                assertThat(item.paymentBlockReason()).contains("考勤无法核验");
                assertThat(payrollController.detail(item.id()).data().paymentBlockReason())
                        .isEqualTo(item.paymentBlockReason());
                var payment = new PayrollPaymentCommand(UUID.randomUUID().toString(), item.revision(),
                        month.atEndOfMonth(), BigDecimal.ONE, "P", "处理历史薪酬");
                assertThatThrownBy(() -> payrollController.paid(item.id(), payment))
                        .isInstanceOf(AuthorizationDeniedException.class);
            });
            assertThat(payrollController.payroll(filters).data().items())
                    .extracting(row -> row.employeeCode()).containsExactlyElementsOf(employees);
            var attendanceSelection = attendance.confirmationsInScope(tenant, month, employees, "hr:payroll:read");
            assertThat(attendanceSelection.authorizedEmployeeCodes()).containsExactly("ACTIVE");
            assertThat(attendanceSelection.confirmations()).containsOnlyKeys("ACTIVE");
            assertThatThrownBy(() -> attendance.employee(tenant, month, "LEFT", "hr:payroll:read"))
                    .isInstanceOf(AuthorizationDeniedException.class);
        } finally {
            TestAuthorizationContext.clear();
        }
        assertThat(templateTestPayroll(tenant)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM hr_payroll_payment WHERE tenant_id=?", Long.class, tenant)).isZero();
    }

    @Test
    void looksUpOnlyTenantLockedSalesSettlementEvidenceAcrossMonths() {
        String tenant = UUID.randomUUID().toString();
        insertPayrollEvidence(tenant, "A", "2026-10", "CONFIRMED", "SALES", "FULLY_PAID", "FULL:1");
        insertPayrollEvidence(tenant, "B", "2026-11", "PAID", "SALES", "FULLY_PAID", "FULL:2");
        insertPayrollEvidence(tenant, "C", "2026-12", "READY", "SALES", "FULLY_PAID", "FULL:3");
        insertPayrollEvidence(tenant, "D", "2026-11", "PAID", "CITY_MANAGER", "FULLY_PAID", "FULL:4");
        insertPayrollEvidence(tenant, "A", "2026-08", "PAID", "SALES", "PARTIAL", "FULL:5");
        insertPayrollEvidence(tenant, "A", "2026-09", "PAID", "SALES", "FULLY_PAID", "FULL:1");
        insertPayrollEvidence(UUID.randomUUID().toString(), "A", "2026-11", "PAID", "SALES", "FULLY_PAID", "FULL:6");
        insertPayrollEvidence(tenant, "E", "2026-11", "CONFIRMED", "SALES", "FULLY_PAID", "FULL:7");
        jdbcTemplate.update("""
                UPDATE hr_payroll SET calculation_json = JSON_REMOVE(
                    JSON_SET(calculation_json, '$.performanceDetail',
                        JSON_OBJECT('sources', JSON_EXTRACT(calculation_json, '$.settledOrders'))),
                    '$.settledOrders')
                WHERE tenant_id = ? AND employee_code = 'E'
                """, tenant);

        assertThat(payroll.lockedSalesSettlementIds(tenant, "A", "2026-11",
                List.of("FULL:1", "FULL:2", "FULL:3", "FULL:4", "FULL:5", "FULL:6", "FULL:7")))
                .containsExactlyInAnyOrder("FULL:1", "FULL:2", "FULL:7");
        assertThat(payroll.lockedSalesSettlementIds(tenant, "B", "2026-11", List.of("FULL:2")))
                .isEmpty();
        assertThat(payroll.lockedSalesSettlementIds(tenant, "B", "2026-11", List.of())).isEmpty();
        assertThat(payroll.lockedSalesSettlementIds(tenant, "2026-11", Map.of(
                "A", List.of("FULL:1", "FULL:2", "FULL:3", "FULL:4", "FULL:5", "FULL:6", "FULL:7"),
                "B", List.of("FULL:2"), "E", List.of("FULL:7"), "X", List.of("FULL:2", "FULL:2"))))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "A", Set.of("FULL:1", "FULL:2", "FULL:7"), "X", Set.of("FULL:2")));

        jdbcTemplate.update("""
                INSERT INTO hr_payroll_commission_release(tenant_id,source_line_id,recipient_role_code,payroll_id,amount)
                SELECT tenant_id, CONCAT('LINE:',employee_code), 'SALES', id, 2.00
                  FROM hr_payroll WHERE tenant_id=? AND payroll_month='2026-11' AND employee_code IN ('B','E')
                """, tenant);
        assertThat(payroll.releasedForCalculation(tenant, Map.of(
                "B", List.of("LINE:B"), "X", List.of("LINE:B", "LINE:MISSING"),
                "E", List.of("LINE:E", "LINE:B")), "2026-11"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("X", Set.of("LINE:B|SALES"), "E", Set.of("LINE:B|SALES")));
    }

    @Test
    void payrollWorkspaceKeepsScopedSnapshotAmountsPaymentGatesAndExportSelection() throws Exception {
        var fixture = latePayrollAssignment();
        var tenant = fixture.tenant();
        var department = fixture.first();
        var month = "2026-11";
        for (var code : List.of("B-REVIEW", "C-REOPENED", "D-PARTIAL", "E-LEGACY")) {
            addTemplateEmployee(tenant, code, department, LocalDate.of(2026, 1, 1), "SALES");
        }
        insertPayrollEvidence(tenant, "A-FORMER", month, "CONFIRMED", "SALES", "FULLY_PAID", "FORMER");
        insertPayrollEvidence(tenant, "B-REVIEW", month, "READY", "SALES", "FULLY_PAID", "REVIEW");
        insertPayrollEvidence(tenant, "C-REOPENED", month, "READY", "SALES", "FULLY_PAID", "REOPENED");
        insertPayrollEvidence(tenant, "D-PARTIAL", month, "CONFIRMED", "SALES", "FULLY_PAID", "PARTIAL");
        insertPayrollEvidence(tenant, "E-LEGACY", month, "PAID", "SALES", "FULLY_PAID", "LEGACY");
        insertPayrollEvidence(tenant, "F-HIDDEN", month, "PAID", "SALES", "FULLY_PAID", "HIDDEN");
        insertPayrollEvidence(tenant, "G-OLDER", "2026-10", "PAID", "SALES", "FULLY_PAID", "OLDER");
        insertPayrollEvidence(UUID.randomUUID().toString(), "H-TENANT", month, "PAID", "SALES", "FULLY_PAID", "OTHER");
        jdbcTemplate.update("""
                UPDATE hr_payroll SET department_id=IF(employee_code='F-HIDDEN',?,?), city_name='历史城市',
                    calculation_json=JSON_SET(calculation_json,'$.baseSalary',45.00,'$.grossPay',100.50,
                        '$.netPay',90.30,'$.issues',JSON_ARRAY('核对项'),'$.sourceFingerprint','original')
                WHERE tenant_id=?
                """, fixture.next(), department, tenant);
        jdbcTemplate.update("""
                UPDATE hr_payroll SET calculation_json=JSON_SET(calculation_json,'$.formerSettlement',CAST('true' AS JSON),
                    '$.corrections',JSON_ARRAY(JSON_OBJECT('amount',-4.5,'statusCode','ACTIVE')))
                WHERE tenant_id=? AND employee_code='A-FORMER'
                """, tenant);
        jdbcTemplate.update("""
                INSERT INTO hr_attendance_note(tenant_id,attendance_month,employee_code,updated_by,
                    attendance_status,confirmed_snapshot_json)
                VALUES(?,?,'B-REVIEW','HR','CONFIRMED',JSON_OBJECT('attendanceStatus','CONFIRMED','revision',1)),
                      (?,?,'C-REOPENED','HR','CONFIRMED',JSON_OBJECT('attendanceStatus','CONFIRMED','revision',1))
                """, tenant, month, tenant, month);
        jdbcTemplate.update("""
                INSERT INTO hr_attendance_audit(tenant_id,attendance_month,employee_code,action_code,revision,actor_id)
                VALUES(?,?,'C-REOPENED','REOPEN',1,'HR')
                """, tenant, month);
        jdbcTemplate.update("""
                INSERT INTO hr_payroll_component_review(id,tenant_id,operation_id,rule_id,rule_name,action_code,
                    subject,subject_id,employee_code,review_month,reason,created_time)
                VALUES(UUID(),?,1,'RULE','考勤规则','DISABLE','ATTENDANCE','B-REVIEW','B-REVIEW',?,'复核',UTC_TIMESTAMP())
                """, tenant, month);
        var partialId = jdbcTemplate.queryForObject("""
                SELECT id FROM hr_payroll WHERE tenant_id=? AND employee_code='D-PARTIAL'
                """, String.class, tenant);
        var paymentId = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO hr_payroll_payment(id,tenant_id,payroll_id,request_id,paid_date,amount,reference_no,reason,created_by)
                VALUES(?,?,?,UUID(),'2026-11-30',20.25,'PAY-1','Part','HR'),
                      (UUID(),?,?,UUID(),'2026-11-30',30.35,'PAY-2','Part','HR')
                """, paymentId, tenant, partialId, tenant, partialId);
        jdbcTemplate.update("""
                INSERT INTO hr_payroll_payment_attachment(id,tenant_id,payroll_id,payment_id,file_key,file_name,
                    content_type,file_size,created_by,created_time)
                VALUES(UUID(),?,?,?,'fixture','凭证.pdf','application/pdf',100,'HR',UTC_TIMESTAMP())
                """, tenant, partialId, paymentId);
        jdbcTemplate.update("""
                INSERT INTO hr_payroll_correction(id,tenant_id,source_payroll_id,source_month,employee_code,
                    target_month,request_id,amount,reason,created_by)
                VALUES(UUID(),?,?,'2026-11','D-PARTIAL','2026-12',UUID(),5.00,'补差','HR')
                """, tenant, partialId);
        var before = templateTestPayroll(tenant);

        authorizeSalaryTemplates(tenant, department);
        try {
            var fullQuery = new PayrollQuery(0, 20, month, null, null, null, "SALES", null, null);
            var workspace = payrollController.workspace(fullQuery, true).data();
            assertThat(workspace.total()).isEqualTo(5);
            assertThat(workspace.summary().statusCounts())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("CONFIRMED", 2L, "READY", 2L, "PAID", 1L));
            assertThat(workspace.summary().netPay()).isEqualByComparingTo("451.50");
            assertThat(workspace.items()).extracting(item -> item.employeeCode())
                    .containsExactly("A-FORMER", "B-REVIEW", "C-REOPENED", "D-PARTIAL", "E-LEGACY");
            var rows = workspace.items();
            assertThat(rows.get(0).paymentBlockReason()).isNull();
            assertThat(rows.get(1).paymentBlockReason()).contains("待复核");
            assertThat(rows.get(2).paymentBlockReason()).contains("已撤销重核");
            assertThat(rows.get(3).paymentBlockReason()).contains("尚未确认");
            assertThat(rows.get(4).paymentBlockReason()).isNull();
            assertThat(rows.get(3).hasPayments()).isTrue();
            assertThat(rows.get(3).actualPaid()).isEqualByComparingTo("50.60");
            assertThat(rows.get(4).hasPayments()).isFalse();
            assertThat(rows.get(4).actualPaid()).isEqualByComparingTo("90.30");
            assertThat(rows.get(0).calculation().issues()).containsExactly("核对项");
            assertThat(rows.get(0).calculation().performance()).isNull();
            assertThat(rows.get(0).payrollRole()).isEqualTo("SALES");
            assertThat(rows.get(0).cityName()).isEqualTo("历史城市");

            var paid = new PayrollQuery(0, 1, month, null, null, "PAID", null);
            var paidWorkspace = payrollController.workspace(paid, true).data();
            assertThat(paidWorkspace.total()).isEqualTo(1);
            assertThat(paidWorkspace.summary().statusCounts()).isEqualTo(workspace.summary().statusCounts());
            assertThat(payrollController.workspace(paid, false).data().summary()).isNull();
            assertThat(payrollWorkflow.exportSelection(fullQuery)).extracting(ref -> ref.id())
                    .containsExactlyElementsOf(rows.stream().map(row -> row.id()).toList());
            var selected = new PayrollQuery(0, 1, month, null, null, null, null, null, null, List.of(partialId));
            assertThat(payrollWorkflow.export(selected)).singleElement().satisfies(record -> {
                assertThat(record.payments()).hasSize(2);
                assertThat(record.payments()).filteredOn(payment -> paymentId.equals(payment.id()))
                        .singleElement().satisfies(payment -> assertThat(payment.attachments()).singleElement()
                                .satisfies(file -> assertThat(file.fileName()).isEqualTo("凭证.pdf")));
                assertThat(record.correctionsIssued()).hasSize(1);
                assertThat(record.calculation().sourceFingerprint()).isEqualTo("original");
            });
            assertThat(payrollWorkflow.exportSources(selected)).singleElement().satisfies(record -> {
                assertThat(record.payments()).isEmpty();
                assertThat(record.correctionsIssued()).isEmpty();
                assertThat(record.calculation().sourceFingerprint()).isEqualTo("original");
            });
        } finally {
            TestAuthorizationContext.clear();
        }
        assertThat(templateTestPayroll(tenant)).isEqualTo(before);
    }

    @Test
    void signedPayrollReportKeepsSaleAndReceiptWithTheirOwnersAndPreservesArchivedPayroll() throws Exception {
        var fixture = latePayrollAssignment();
        var tenant = fixture.tenant();
        var month = "2026-11";
        for (var code : List.of("A-SELLER", "B-PAYER", "C-PAID")) {
            var transferred = code.equals("C-PAID");
            addTemplateEmployee(tenant, code, transferred ? fixture.next() : fixture.first(),
                    LocalDate.of(2026, 1, 1), "SALES");
            insertPayrollEvidence(tenant, code, month, transferred ? "PAID" : "READY", "SALES", "FULLY_PAID", code);
        }
        insertPayrollEvidence(tenant, "D-HIDDEN", month, "CONFIRMED", "SALES", "FULLY_PAID", "HIDDEN");
        jdbcTemplate.update("""
                UPDATE hr_payroll SET department_id=IF(employee_code='D-HIDDEN',?,?), city_name='员工当前城市',
                    calculation_json=JSON_SET(calculation_json,'$.commission',0,'$.details',JSON_ARRAY(),
                        '$.sourceFingerprint','original')
                WHERE tenant_id=?
                """, fixture.next(), fixture.first(), tenant);
        jdbcTemplate.update("""
                UPDATE hr_payroll SET calculation_json=JSON_SET(calculation_json,'$.commission',37.44,
                    '$.details',JSON_ARRAY(JSON_OBJECT('sourceLineId','41','released',37.44,'ruleRevision',1,'trace',
                        JSON_OBJECT('orderId','42','cityCode','NINGBO','product',JSON_OBJECT('categoryId',3)))))
                WHERE tenant_id=? AND employee_code='B-PAYER'
                """, tenant);
        jdbcTemplate.update("""
                UPDATE hr_payroll SET calculation_json=JSON_SET(JSON_REMOVE(calculation_json,'$.details'),
                    '$.commission',4,'$.settledOrders',
                    JSON_ARRAY(JSON_OBJECT('sourceId','FULL:43','orderNo','SO-43','date','2026-11-08',
                        'amount',88,'kind','FULLY_PAID','paymentOwnerCode','C-PAID')))
                WHERE tenant_id=? AND employee_code='C-PAID'
                """, tenant);
        var before = templateTestPayroll(tenant);
        var ids = jdbcTemplate.queryForList("SELECT id FROM hr_payroll WHERE tenant_id=? ORDER BY employee_code",
                String.class, tenant);
        authorizePayrollScope(tenant, fixture.first(), Set.of("hr:payroll:read", "hr:payroll:calculate"));
        var caller = AuthorizationContext.requireCurrent();
        try {
            var codes = List.of("A-SELLER", "B-PAYER", "C-PAID");
            assertThat(payroll.employeesInScope(tenant, codes, "hr:payroll:read")).containsOnlyKeys("A-SELLER", "B-PAYER");
            assertThatThrownBy(() -> payroll.employees(tenant, codes, "hr:payroll:read"))
                    .hasMessageContaining("员工不存在或无权限");
        } finally {
            TestAuthorizationContext.clear();
        }

        var trust = new ContextTrustProperties();
        trust.setKeysBase64(Map.of("v1", Base64.getEncoder().encodeToString(new byte[32])));
        var signer = new TrustedContextSigner(trust);
        var builder = RestClient.builder();
        var upstream = MockRestServiceServer.bindTo(builder).build();
        var source = new HttpHrPayrollSource(builder, signer, "https://sales.test", "https://order.test",
                "https://erp.test", "https://settings.test", "https://crm.test");
        var service = new HrPayrollPerformanceExportService(payrollWorkflow, source, payrollTargets, payroll,
                attendance, new PayrollSettlementAttribution(source, payroll, month));
        var mvc = MockMvcBuilders.standaloneSetup(new HrPayrollPerformanceExportController(service, payrollCommissionReview))
                .setControllerAdvice(new GlobalExceptionHandler()).addFilters(new RequestContextFilter(signer)).build();

        var denied = new CallerIdentity("TENANT", caller.principalId(), caller.tenantId(), caller.userId(), null,
                caller.sessionId(), 1, 1, 1, Set.of(), Set.of());
        mvc.perform(payrollReportRequest(signer, denied, month, List.of(ids.getFirst())))
                .andExpect(status().isForbidden());
        mvc.perform(payrollReportRequest(signer, caller, month, List.of(ids.getFirst(), ids.getLast())))
                .andExpect(status().isNotFound());
        var readOnly = new CallerIdentity("TENANT", caller.principalId(), caller.tenantId(), caller.userId(), null,
                caller.sessionId(), 1, 1, 1, Set.of(), Set.of("hr:payroll:read"));
        mvc.perform(payrollReportRequest(signer, readOnly, month, List.of(ids.getFirst()), "commission-review-report"))
                .andExpect(status().isForbidden());
        mvc.perform(payrollReportRequest(signer, caller, month, List.of(ids.getFirst(), ids.getLast()), "commission-review-report"))
                .andExpect(status().isNotFound());

        upstream.expect(requestTo("https://crm.test/api/v1/crm/customer-areas?begin=0&step=200"))
                .andRespond(withSuccess("""
                        {"code":"OK","data":{"total":2,"begin":0,"step":200,"items":[
                          {"code":"BEIJING","name":"北京市"},{"code":"NINGBO","name":"宁波市"}]}}
                        """, MediaType.APPLICATION_JSON));
        upstream.expect(requestTo("https://erp.test/api/v1/erp/payroll-products/categories"))
                .andRespond(withSuccess("""
                        {"code":"OK","data":[{"id":3,"name":"方便面","sortOrder":0}]}
                        """, MediaType.APPLICATION_JSON));
        var order = "https://order.test/api/v1/orders/cost-sources";
        upstream.expect(requestTo(order + "/payroll-lines/batch")).andExpect(method(HttpMethod.POST))
                .andExpect(header(RequestHeaders.TENANT_ID, tenant))
                .andExpect(content().json("""
                        {"employeeCodes":["A-SELLER","B-PAYER","C-PAID"],"from":"2026-11-01","to":"2026-11-30",
                         "historicalOrderIds":[42,43]}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"code":"OK","data":{"A-SELLER":[{"orderId":"42","orderNo":"SO-42","employeeCode":"A-SELLER",
                          "cityCode":"BEIJING","productId":20,"productVariantId":20,"productName":"方便面","unitCode":"BOX",
                          "lineId":"41","orderDate":"2026-11-10","quantity":12,"lineAmount":936,"orderLineTotal":936,
                          "orderAmount":936,"paidAmount":936,"fullyPaidDate":"2026-11-18","refundedAmount":0,
                          "qualityStatus":"COMPLETE"},{"orderId":"45","orderNo":"SO-45","employeeCode":"A-SELLER",
                          "cityCode":"BEIJING","productId":20,"productVariantId":20,"productName":"方便面","unitCode":"BOX",
                          "lineId":"46","orderDate":"2026-11-19","quantity":1,"lineAmount":78,"orderLineTotal":78,
                          "orderAmount":78,"paidAmount":0,"qualityStatus":"COMPLETE"}],"B-PAYER":[],
                          "C-PAID":[{"orderId":"43","orderNo":"SO-43",
                          "employeeCode":"C-PAID","cityCode":"NINGBO","productId":20,"productVariantId":20,
                          "productName":"方便面","unitCode":"BOX","lineId":"44","orderDate":"2026-10-28","quantity":1,
                          "lineAmount":88,"orderLineTotal":88,"orderAmount":88,"qualityStatus":"COMPLETE"}]}}
                        """, MediaType.APPLICATION_JSON));
        upstream.expect(requestTo(order + "/payroll-settlements/batch")).andRespond(withServerError());
        upstream.expect(requestTo(order + "/payroll-settlements/batch")).andExpect(method(HttpMethod.POST))
                .andExpect(header(RequestHeaders.TENANT_ID, tenant))
                .andExpect(content().json("""
                        {"employeeCodes":["A-SELLER","B-PAYER"],"from":"2026-11-01","to":"2026-11-30",
                         "historicalOrderIds":[]}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"code":"OK","data":{"A-SELLER":[],"B-PAYER":[{"orderId":"42","orderNo":"SO-42",
                          "originalEmployeeCode":"A-SELLER","paymentId":"456","paymentNo":"RC-42","paymentOwnerCode":"B-PAYER",
                          "paymentOwnerEvidence":"人工确认","fullyPaidDate":"2026-11-18","actualCashDate":"2026-11-18",
                          "orderAmount":936,"refundedAmount":0,"qualityStatus":"COMPLETE","orderCityCode":"BEIJING",
                          "orderDate":"2026-11-10","verifiedPaidAmount":936,"lines":[{"lineId":"41","productId":20,
                          "productVariantId":20,"productName":"方便面","unit":"BOX","quantity":12,"lineAmount":936}]}]}}
                        """, MediaType.APPLICATION_JSON));
        upstream.expect(requestTo("https://erp.test/api/v1/erp/payroll-products/by-variants?ids=20"))
                .andRespond(withSuccess("""
                        {"code":"OK","data":[{"productId":20,"productVariantId":20,"categoryId":3,
                          "categoryName":"方便面","productName":"方便面","unitCode":"BOX"}]}
                        """, MediaType.APPLICATION_JSON));

        var response = mvc.perform(payrollReportRequest(signer, caller, month, ids.subList(0, 3)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.facts[2].entryDate").doesNotExist())
                .andExpect(jsonPath("$.data.facts[2].leaveDate").doesNotExist()).andReturn().getResponse();
        var report = json.readTree(response.getContentAsByteArray()).get("data");
        var records = report.get("records");
        var facts = report.get("facts");
        assertThat(records.size()).isEqualTo(3);
        assertThat(facts.size()).isEqualTo(records.size());
        for (int i = 0; i < records.size(); i++) {
            assertThat(facts.get(i).get("payrollId").asText()).isEqualTo(records.get(i).get("id").asText());
            assertThat(facts.get(i).get("payrollRevision").asInt()).isEqualTo(records.get(i).get("revision").asInt());
        }
        assertThat(facts.get(0).get("employeeCode").asText()).isEqualTo("A-SELLER");
        assertThat(facts.get(0).get("salesAmount").decimalValue()).isEqualByComparingTo("1014");
        assertThat(facts.get(0).get("collectionAmount").decimalValue()).isEqualByComparingTo("0");
        assertThat(facts.get(0).get("commission").decimalValue()).isEqualByComparingTo("0");
        var sellerCategory = facts.get(0).get("categories").get(0);
        assertThat(sellerCategory.get("code").asText()).isEqualTo("NOODLES");
        assertThat(sellerCategory.get("salesAmount").decimalValue()).isEqualByComparingTo("1014");
        assertThat(facts.get(1).get("employeeCode").asText()).isEqualTo("B-PAYER");
        assertThat(facts.get(1).get("salesAmount").decimalValue()).isEqualByComparingTo("0");
        assertThat(facts.get(1).get("collectionAmount").decimalValue()).isEqualByComparingTo("936");
        assertThat(facts.get(1).get("commission").decimalValue()).isEqualByComparingTo("37.44");
        assertThat(facts.get(1).get("categories").get(0).get("collectionAmount").decimalValue())
                .isEqualByComparingTo("936");
        var payerCity = facts.get(1).get("cityBreakdown").get(0);
        assertThat(payerCity.get("cityName").asText()).isEqualTo("北京市");
        assertThat(payerCity.get("collectionAmount").decimalValue()).isEqualByComparingTo("936");
        assertThat(payerCity.get("commission").decimalValue()).isEqualByComparingTo("37.44");
        assertThat(facts.get(2).get("employeeCode").asText()).isEqualTo("C-PAID");
        assertThat(facts.get(2).get("collectionAmount").decimalValue()).isEqualByComparingTo("88");
        assertThat(facts.get(2).get("commission").decimalValue()).isEqualByComparingTo("4");
        assertThat(facts.get(2).get("role").asText()).isEqualTo("SALES");
        assertThat(facts.get(2).get("issues").toString()).contains("入职阶段待核定", "工资快照缺少提成明细");
        assertThat(records.get(2).get("statusCode").asText()).isEqualTo("PAID");
        assertThat(records.get(2).get("departmentId").asLong()).isEqualTo(fixture.first());
        upstream.verify();
        assertThat(templateTestPayroll(tenant)).isEqualTo(before);
    }

    private MockHttpServletRequestBuilder payrollReportRequest(
            TrustedContextSigner signer, CallerIdentity caller, String month, List<String> ids) {
        return payrollReportRequest(signer, caller, month, ids, "report-export");
    }

    private MockHttpServletRequestBuilder payrollReportRequest(
            TrustedContextSigner signer, CallerIdentity caller, String month, List<String> ids, String route) {
        var path = URI.create("/api/v1/hr/payroll/" + route);
        var request = post(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(new PayrollQuery(0, 20, month, null, null, null, null, null, null, ids)));
        OutboundContextHeaders.caller(signer, "POST", path, caller).forEach(request::header);
        return request;
    }

    private void insertPayrollEvidence(String tenant, String employee, String month, String status,
            String role, String kind, String sourceId) {
        jdbcTemplate.update("""
                INSERT INTO hr_payroll (id, tenant_id, employee_code, employee_name, payroll_month,
                    status_code, calculation_json, created_by, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, JSON_OBJECT(
                    'scheme', JSON_OBJECT('protectedDays', 0, 'assessedDays', 0, 'scheme',
                        JSON_OBJECT('version', 1, 'revision', 1, 'definition', JSON_OBJECT('role', ?))),
                    'settledOrders', JSON_ARRAY(JSON_OBJECT('sourceId', ?, 'kind', ?))
                ), 'HR', 'HR')
                """, UUID.randomUUID().toString(), tenant, employee, employee, month, status, role, sourceId, kind);
    }

    @Test
    void mobileResolutionUsesScopedBindingNotDuplicateNameOrEmploymentStatus() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_employee(tenant_id,employee_code,employee_name,employment_status) VALUES(?,'E1','同名员工','LEFT'),(?,'E2','同名员工','ACTIVE')", tenant, tenant);
        jdbcTemplate.update("INSERT INTO hr_employee_source_binding(tenant_id,employee_code,source_system,source_tenant_key,source_employee_id,source_mobile,source_employee_name) VALUES(?,'E1','DINGHUOBAO','A','s1','13800000001','同名员工'),(?,'E2','DINGHUOBAO','B','s2','13800000001','同名员工')", tenant, tenant);
        assertThat(employeeResolution.resolveExternalEmployees(tenant, "DINGHUOBAO", "A",
                java.util.List.of("13800000001"), java.util.List.of("同名员工")))
                .singleElement().satisfies(e -> assertThat(e.employeeCode()).isEqualTo("E1"));
        assertThat(employeeResolution.resolveExternalEmployees("other", "DINGHUOBAO", "A",
                java.util.List.of("13800000001"), java.util.List.of("同名员工"))).isEmpty();
        jdbcTemplate.update("UPDATE hr_employee_source_binding SET source_tenant_key='A' WHERE tenant_id=? AND source_employee_id='s2'", tenant);
        assertThat(employeeResolution.resolveExternalEmployees(tenant, "DINGHUOBAO", "A",
                java.util.List.of("13800000001"), java.util.List.of("同名员工"))).isEmpty();
    }

    @Test
    void employeeIdentityDoesNotBorrowNestedConnectionsWithOneConnectionPool() throws Exception {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','销售','ACTIVE')", tenant);
        var root = organizations.saveDepartment(tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "总部", 0, "ACTIVE", 0, null, null, null), "admin");
        var child = organizations.saveDepartment(tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(root.id(), "业务部", 0, "ACTIVE", 0, null, null, null), "admin");
        long id = organizations.saveEmployee(tenant, null, employee("连接池回归员工", child.id(), "ACTIVE", 0), "admin");
        String code = jdbcTemplate.queryForObject("SELECT employee_code FROM hr_employee WHERE tenant_id=? AND id=?", String.class, tenant, id);
        var expected = organizations.identity(tenant, code).orElseThrow();
        try (var pool = new com.zaxxer.hikari.HikariDataSource()) {
            pool.setJdbcUrl(MYSQL.getJdbcUrl());
            pool.setUsername(MYSQL.getUsername());
            pool.setPassword(MYSQL.getPassword());
            pool.setMaximumPoolSize(1);
            pool.setMinimumIdle(1);
            pool.setConnectionTimeout(500);
            var scopes = org.mockito.Mockito.mock(com.rigour.hr.infrastructure.persistence.repository.HrDataScope.class);
            org.mockito.Mockito.when(scopes.canReadCode(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
            var store = new com.rigour.hr.infrastructure.persistence.repository.JdbcHrOrganizationStore(new JdbcTemplate(pool), new org.springframework.jdbc.datasource.DataSourceTransactionManager(pool), scopes, org.mockito.Mockito.mock(com.rigour.hr.application.port.out.HrAuditActorNameResolver.class), org.mockito.Mockito.mock(com.rigour.hr.infrastructure.persistence.mapper.HrEmployeeMapper.class));
            var workers = java.util.concurrent.Executors.newFixedThreadPool(5);
            try {
                var results = new java.util.ArrayList<java.util.concurrent.Future<com.rigour.hr.api.v1.model.HrEmployeeIdentityView>>();
                for (int i = 0; i < 20; i++) results.add(workers.submit(() -> store.identity(tenant, code).orElseThrow()));
                for (var result : results) assertThat(result.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(expected);
                assertThat(expected.departmentAncestorIds()).containsExactly(root.id(), child.id());
                assertThat(store.identity("other-tenant", code)).isEmpty();
                assertThat(store.identity(tenant, "MISSING")).isEmpty();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            } finally {
                workers.shutdownNow();
                workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void departmentMembersExcludeOtherDepartmentsAndTenantsWithoutImplicitDescendants() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','销售','ACTIVE')", tenant);
        var root = organizations.saveDepartment(tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "总部", 0, "ACTIVE", 0, null, null, null), "admin");
        var child = organizations.saveDepartment(tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(root.id(), "下级", 0, "ACTIVE", 0, null, null, null), "admin");
        long first = organizations.saveEmployee(tenant, null, employee("总部员工", root.id(), "ACTIVE", 0), "admin");
        long second = organizations.saveEmployee(tenant, null, employee("下级员工", child.id(), "ACTIVE", 0), "admin");
        String firstCode = jdbcTemplate.queryForObject("SELECT employee_code FROM hr_employee WHERE tenant_id=? AND id=?", String.class, tenant, first);
        String secondCode = jdbcTemplate.queryForObject("SELECT employee_code FROM hr_employee WHERE tenant_id=? AND id=?", String.class, tenant, second);
        assertThat(organizations.departmentMembers(tenant, java.util.List.of(root.id()), false)).containsExactly(firstCode);
        assertThat(organizations.departmentMembers(tenant, java.util.List.of(root.id()), true)).containsExactlyInAnyOrder(firstCode, secondCode);
        assertThat(organizations.departmentMembers(java.util.UUID.randomUUID().toString(), java.util.List.of(root.id()), true)).isEmpty();
    }

    @Test
    void manualCreationCannotDuplicateExistingOrConcurrentEmployees() throws Exception {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')", tenant);
        var sales = organizations.saveDepartment(tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"销售部",0,"ACTIVE",0,null,null,null),"admin");
        var city = organizations.saveDepartment(tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(sales.id(),"测试市",0,"ACTIVE",0,null,null,null),"admin");
        var manual = new com.rigour.hr.api.v1.model.HrEmployeeCommand("防重员工",city.id(),"SALES","ACTIVE","13800000777",null,null,null,null,0,null,null);
        organizations.saveEmployee(tenant,null,manual,"admin");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.saveEmployee(tenant,null,manual,"admin"))
                .hasMessageContaining("不要重复新增");
        var concurrent = new com.rigour.hr.api.v1.model.HrEmployeeCommand("并发员工",city.id(),"SALES","ACTIVE","13800000779",null,null,null,null,0,null,null);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> create = () -> { start.await(); try { organizations.saveEmployee(tenant,null,concurrent,"admin"); return true; } catch (com.rigour.shared.core.exception.BusinessException ex) { assertThat(ex.getMessage()).contains("不要重复新增"); return false; } };
            var a = pool.submit(create); var b = pool.submit(create); start.countDown();
            assertThat(java.util.List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee WHERE tenant_id=? AND mobile='13800000779'",Integer.class,tenant)).isEqualTo(1);
    }

    @Test
    void historicalEmployeeBindingPendingReviewDoesNotResolve() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')",tenant);
        var dept = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"运营部",0,"ACTIVE",0,null,null,null),"admin");
        long id = organizations.saveEmployee(tenant,null,employee("核对员工",dept.id(),"ACTIVE",0),"admin");
        jdbcTemplate.update("UPDATE hr_employee SET mobile='13800000123' WHERE tenant_id=? AND id=?",tenant,id);
        var before = jdbcTemplate.queryForMap("SELECT * FROM hr_employee WHERE tenant_id=? AND id=?",tenant,id);
        var source = salesperson("risk-one","（测试）核对员工","13800000123","运营部");
        String code = employeeStore.employee(tenant, id).orElseThrow().employeeCode();
        jdbcTemplate.update("""
                INSERT INTO hr_employee_source_binding(tenant_id,employee_code,source_system,
                    source_tenant_key,source_employee_id,source_employee_name,review_required,review_reason)
                VALUES(?,?,'DINGHUOBAO','test-source','risk-one','来源姓名',1,'历史上报姓名不一致')
                """, tenant, code);
        assertThat(employeeStore.resolveExternalEmployees(tenant, "DINGHUOBAO", "test-source",
                java.util.List.of("risk-one"), java.util.List.of())).isEmpty();
    }

    @Test
    void employeeSortUsesAllRecordsStablePaginationAndWhitelistedColumns() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')",tenant);
        var dept = organizations.saveDepartment(tenant,null,new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"部门",0,"ACTIVE",0,null,null,null),"admin");
        long a=organizations.saveEmployee(tenant,null,employee("A",dept.id(),"ACTIVE",0),"admin");
        long b=organizations.saveEmployee(tenant,null,employee("B",dept.id(),"ACTIVE",0),"admin");
        jdbcTemplate.update("UPDATE hr_employee SET entry_date='2026-01-01',created_time='2026-01-01' WHERE tenant_id=? AND id=?",tenant,b);
        jdbcTemplate.update("UPDATE hr_employee SET entry_date=NULL,created_time='2026-02-01' WHERE tenant_id=? AND id=?",tenant,a);
        for(String key:java.util.List.of("employeeCode","employeeName","createdTime","entryDate")) {
            var criteria = new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,key,"asc");
            var first=employeeStore.employees(tenant,0,1,criteria);
            var second=employeeStore.employees(tenant,1,1,criteria);
            assertThat(first.total()).isEqualTo(2);
            assertThat(first.items().getFirst().id()).isNotEqualTo(second.items().getFirst().id());
            if(key.equals("entryDate") || key.equals("createdTime")) assertThat(first.items().getFirst().id()).isEqualTo(b);
            if(key.equals("employeeName")) assertThat(first.items().getFirst().id()).isEqualTo(a);
        }
        var invalid = new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,"id;drop table hr_employee","asc");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->employeeStore.employees(tenant,0,20,invalid)).hasMessageContaining("排序字段");
    }

    @Test
    void employeeDefaultSortGroupsStatusBeforeEntryDateAcrossPages() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')", tenant);
        var dept = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"排序测试",0,"ACTIVE",0,null,null,null), "admin");
        var ids = new java.util.ArrayList<Long>();
        // 创建顺序与预期排序相反；离职员工的入职日期更新，仍应排在所有在职员工之后。
        for (String name : java.util.List.of("离职新", "离职旧", "停用", "待确认", "在职无日期", "在职旧", "在职新", "在职同日")) {
            ids.add(organizations.saveEmployee(tenant, null, employee(name, dept.id(), "ACTIVE", 0), "admin"));
        }
        String[] statuses = {"LEFT", "LEFT", "INACTIVE", "PENDING", "ACTIVE", "ACTIVE", "ACTIVE", "ACTIVE"};
        String[] dates = {"2026-10-01", "2026-09-01", "2026-08-01", "2026-09-01", null, "2026-01-01", "2026-02-01", "2026-02-01"};
        for (int i = 0; i < ids.size(); i++) jdbcTemplate.update(
                "UPDATE hr_employee SET employment_status=?,entry_date=? WHERE tenant_id=? AND id=?", statuses[i], dates[i], tenant, ids.get(i));
        var expected = java.util.List.of(ids.get(7), ids.get(6), ids.get(5), ids.get(4), ids.get(3), ids.get(2), ids.get(0), ids.get(1));
        var actual = new java.util.ArrayList<Long>();
        for (int begin = 0; begin < ids.size(); begin += 3) {
            var page = employeeStore.employees(tenant, begin, 3, null);
            assertThat(page.total()).isEqualTo(8);
            actual.addAll(page.items().stream().map(e -> e.id()).toList());
        }
        assertThat(actual).containsExactlyElementsOf(expected);
        var ascending = new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(
                null,null,null,null,null,null,null,null,null,null,dept.id(),null,null,false,"entryDate","asc");
        assertThat(employeeStore.employees(tenant, 0, 20, ascending).items()).extracting(e -> e.id())
                .containsExactly(ids.get(5), ids.get(7), ids.get(6), ids.get(4), ids.get(2), ids.get(3), ids.get(1), ids.get(0));
        assertThat(employeeStore.employees(java.util.UUID.randomUUID().toString(), 0, 20, null).items()).isEmpty();
    }

    @Test
    void accountMigrationRecoversOnlyMatchingSourceEvidence() throws Exception {
        String tenant=java.util.UUID.randomUUID().toString();
        for(String source:java.util.List.of("verified","different")) jdbcTemplate.update(
                "INSERT INTO hr_employee_source_binding(tenant_id,employee_code,source_system,source_tenant_key,source_employee_id,source_account_name,source_payload_json) VALUES(?,'EMP1','DINGHUOBAO','legacy',?,'旧姓名',?)",
                tenant,source,"{\"employee\":{\"staffId\":\"verified\",\"accountName\":\"lh18049975818\"}}");
        String sql=new String(new org.springframework.core.io.ClassPathResource("db/migration/V8__dhb_binding_review_and_accounts.sql").getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        jdbcTemplate.update(sql.substring(sql.indexOf("UPDATE hr_employee_source_binding"),sql.indexOf(";",sql.indexOf("UPDATE hr_employee_source_binding"))));
        assertThat(jdbcTemplate.queryForObject("SELECT source_account_name FROM hr_employee_source_binding WHERE tenant_id=? AND source_employee_id='verified'",String.class,tenant)).isEqualTo("lh18049975818");
        assertThat(jdbcTemplate.queryForObject("SELECT source_account_name FROM hr_employee_source_binding WHERE tenant_id=? AND source_employee_id='different'",String.class,tenant)).isEqualTo("旧姓名");
    }

    private static com.rigour.hr.api.v1.model.ExternalEmployeeRowCommand salesperson(
            String sourceId, String name, String mobile, String department) {
        return new com.rigour.hr.api.v1.model.ExternalEmployeeRowCommand(null, "test-source", sourceId,
                "login-" + sourceId, name, "salesman", "来源岗位", department, null, null, null, mobile, "ignored@example.test",
                null, null, null, null, null, "source-hash", "{}");
    }

    @Test
    void positionCrudKeepsReferencesAuditsOrderingAndTenantBoundaries() {
        String tenant = java.util.UUID.randomUUID().toString();
        var first = positionStore.create(tenant, "OPS", new com.rigour.hr.api.v1.model.HrPositionCommand("运营", "ACTIVE", "维护运营工作", 0, "OPS", 20), "creator");
        var second = positionStore.create(tenant, "SALES", new com.rigour.hr.api.v1.model.HrPositionCommand("业务员", "ACTIVE", null, 0, "SALES", 1), "creator");
        assertThat(positionStore.positions(tenant,0,20,null).items()).extracting(com.rigour.hr.api.v1.model.HrPositionView::positionCode).containsExactly("SALES","OPS");
        var edited = positionStore.update(tenant, first.id(), new com.rigour.hr.api.v1.model.HrPositionCommand("平台运营", "ACTIVE", "平台职责", 1, "PLATFORM", 0), "editor");
        assertThat(edited.createdBy()).isEqualTo("creator");
        assertThat(edited.updatedBy()).isEqualTo("editor");
        assertThat(edited.sortOrder()).isZero();
        assertThat(edited.positionCode()).isEqualTo("PLATFORM");
        assertThat(positionStore.position(java.util.UUID.randomUUID().toString(), first.id())).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> positionStore.update(tenant,first.id(),new com.rigour.hr.api.v1.model.HrPositionCommand("新名称","ACTIVE",null,1,"PLATFORM",0),"editor")).hasMessageContaining("刷新");
        var department=organizations.saveDepartment(tenant,null,new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"部门",0,"ACTIVE",0,null,null,null),"creator");
        organizations.saveEmployee(tenant,null,employee("测试员工",department.id(),"ACTIVE",0),"creator");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> positionStore.delete(tenant,second.id(),1,"editor")).hasMessageContaining("引用");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> positionStore.update(tenant,second.id(),new com.rigour.hr.api.v1.model.HrPositionCommand("业务员","ACTIVE",null,1,"NEW_CODE",1),"editor")).hasMessageContaining("不能修改编码");
        positionStore.update(tenant,second.id(),new com.rigour.hr.api.v1.model.HrPositionCommand("销售业务员","ACTIVE",null,1,"SALES",1),"editor");
        assertThat(jdbcTemplate.queryForObject("SELECT primary_position_name_snapshot FROM hr_employee WHERE tenant_id=?",String.class,tenant)).isEqualTo("销售业务员");
        positionStore.delete(tenant, first.id(), edited.revision(), "editor");
        assertThat(positionStore.position(tenant,first.id())).isEmpty();
    }

    @Test
    void externalStatusChangesKeepHistoryAndNeverMergeAnUnboundNamesake() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update(
                "INSERT INTO"
                    + " hr_position(tenant_id,position_code,position_name,status_code)"
                    + " VALUES(?,'SALES','业务员','ACTIVE')",
                tenant);
        var department =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                null, "杭州", 0, "ACTIVE", 0, null, null, null),
                        "admin");
        long local =
                organizations.saveEmployee(
                        tenant, null, employee("张三", department.id(), "ACTIVE", 0), "admin");
        var codes = new com.rigour.shared.core.code.BusinessCodeGenerator();
        var first =
                employeeStore.syncExternalEmployees(
                        tenant,
                        "FEISHU",
                        java.util.List.of(sourceEmployee("ACTIVE", "first")),
                        "sync",
                        codes);
        assertThat(first.failed()).isZero();
        assertThat(first.created()).isEqualTo(1);
        String code = first.rows().getFirst().employeeCode();
        long imported =
                jdbcTemplate.queryForObject(
                        "SELECT id FROM hr_employee WHERE tenant_id=? AND employee_code=?",
                        Long.class,
                        tenant,
                        code);
        assertThat(imported).isNotEqualTo(local);
        assertThat(organizations.identity(tenant, code).orElseThrow().usable()).isFalse();
        Instant entryDate = Instant.parse("2025-10-24T05:52:47Z");
        organizations.saveEmployee(
                tenant, imported, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "张三", department.id(), "SALES", "ACTIVE", null, null,
                        entryDate, null, null, 1, null, null), "admin");
        assertThat(organizations.assignments(tenant, imported))
                .singleElement().satisfies(term -> assertThat(term.effectiveFrom())
                        .isEqualTo(Instant.parse("2025-10-23T16:00:00Z")));
        var initial = organizations.identity(tenant, code).orElseThrow();
        assertThat(initial.usable()).isTrue();
        var departed =
                employeeStore.syncExternalEmployees(
                        tenant,
                        "FEISHU",
                        java.util.List.of(sourceEmployee("INACTIVE", "second")),
                        "sync",
                        codes);
        assertThat(departed.failed()).isZero();
        var inactive = organizations.identity(tenant, code).orElseThrow();
        assertThat(inactive.usable()).isFalse();
        assertThat(inactive.accessVersion()).isGreaterThan(initial.accessVersion());
        assertThat(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND"
                                    + " employee_code=? AND effective_to IS NULL",
                                Integer.class,
                                tenant,
                                code))
                .isZero();
        var restored =
                employeeStore.syncExternalEmployees(
                        tenant,
                        "FEISHU",
                        java.util.List.of(sourceEmployee("ACTIVE", "third")),
                        "sync",
                        codes);
        assertThat(restored.failed()).isZero();
        var active = organizations.identity(tenant, code).orElseThrow();
        assertThat(active.usable()).isTrue();
        assertThat(active.departmentId()).isEqualTo(department.id());
        assertThat(active.accessVersion()).isEqualTo(inactive.accessVersion());
        assertThat(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND"
                                    + " employee_code=?",
                                Integer.class,
                                tenant,
                                code))
                .isEqualTo(2);
        assertThat(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM hr_organization_change WHERE tenant_id=? AND"
                                    + " object_ref=? AND event_type='EMPLOYEE_SOURCE_UPDATE'",
                                Integer.class,
                                tenant,
                                code))
                .isEqualTo(2);
    }

    @Test
    void verifiedRosterIsNotOverwrittenByExternalSync() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')", tenant);
        var codes = new com.rigour.shared.core.code.BusinessCodeGenerator();
        var initial = employeeStore.syncExternalEmployees(tenant, "FEISHU", java.util.List.of(sourceEmployee("ACTIVE", "roster-first")), "sync", codes);
        assertThat(initial.created()).isEqualTo(1);
        String code = initial.rows().getFirst().employeeCode();
        jdbcTemplate.update("UPDATE hr_employee SET local_profile_authoritative=1,employee_name='核定姓名',mobile='00000000000',job_grade='S2' WHERE tenant_id=? AND employee_code=?", tenant, code);
        var result = employeeStore.syncExternalEmployees(tenant, "FEISHU", java.util.List.of(sourceEmployee("INACTIVE", "roster-later")), "sync", codes);
        assertThat(result.unchanged()).isEqualTo(1);
        var saved = jdbcTemplate.queryForMap("SELECT employee_name,mobile,job_grade,employment_status FROM hr_employee WHERE tenant_id=? AND employee_code=?", tenant, code);
        assertThat(saved).containsEntry("employee_name", "核定姓名").containsEntry("mobile", "00000000000").containsEntry("job_grade", "S2").containsEntry("employment_status", "ACTIVE");
        assertThat(jdbcTemplate.queryForObject("SELECT source_payload_hash FROM hr_employee_source_binding WHERE tenant_id=? AND employee_code=?", String.class, tenant, code)).isEqualTo("roster-later");
        jdbcTemplate.update("UPDATE hr_employee SET deleted=1 WHERE tenant_id=? AND employee_code=?", tenant, code);
        var deleted = employeeStore.syncExternalEmployees(tenant, "FEISHU", java.util.List.of(sourceEmployee("ACTIVE", "after-delete")), "sync", codes);
        assertThat(deleted.unchanged()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee WHERE tenant_id=?", Integer.class, tenant)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee WHERE tenant_id=? AND deleted=0", Integer.class, tenant)).isZero();
    }

    private static com.rigour.hr.api.v1.model.ExternalEmployeeRowCommand sourceEmployee(
            String status, String hash) {
        return new com.rigour.hr.api.v1.model.ExternalEmployeeRowCommand(
                null,
                "DEFAULT",
                "staff-1",
                "zhangsan",
                "张三",
                null,
                "来源岗位",
                "来源部门",
                null,
                null,
                null,
                "13800000001",
                null,
                status,
                null,
                null,
                null,
                null,
                hash,
                "{}");
    }

    @Test
    void departmentMaintenancePersistsAndReloadsTreeWithoutCrossTenantLeaks() {
        String tenant = java.util.UUID.randomUUID().toString();
        var root = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "销售部", 0, "ACTIVE", 0, null, null, null), "admin");
        var child = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(root.id(), "杭州", 10, "ACTIVE", 0, null, null, null), "admin");
        assertThat(organizations.departments(tenant)).containsExactly(root, child);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteDepartment(tenant, root.id(), root.revision(), "admin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("下级");

        assertThat(organizations.departments("other-tenant")).isEmpty();
        var edited = organizations.saveDepartment(tenant, child.id(),
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "杭州区域", 5, "ACTIVE", child.revision(), null, null, null), "admin");
        assertThat(edited.parentId()).isNull();
        assertThat(edited.departmentName()).isEqualTo("杭州区域");
        assertThat(edited.departmentCode()).isEqualTo(child.departmentCode());
        assertThat(organizations.departments(tenant)).containsExactly(root, edited);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.saveDepartment(tenant, child.id(),
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "旧版本覆盖", 5, "ACTIVE", child.revision(), null, null, null), "admin"))
                .isInstanceOfSatisfying(com.rigour.shared.core.exception.BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(com.rigour.shared.core.api.ErrorCode.CONFLICT));
        jdbcTemplate.update("INSERT INTO hr_business_target(tenant_id,target_month,dimension_type,dimension_code,metric_code,target_value) VALUES(?,'2026-11-01','CITY',?,'SALES_AMOUNT',100)", tenant, edited.departmentCode());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteDepartment(tenant, child.id(), edited.revision(), "admin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("经营目标");
        jdbcTemplate.update("DELETE FROM hr_business_target WHERE tenant_id=? AND dimension_code=?", tenant, edited.departmentCode());
        organizations.deleteDepartment(tenant, child.id(), edited.revision(), "admin");
        assertThat(organizations.departments(tenant)).containsExactly(root);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_department WHERE tenant_id=? AND id=?", Integer.class, tenant, child.id())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_organization_change WHERE tenant_id=? AND event_type='DEPARTMENT_DELETE' AND object_ref=?", Integer.class, tenant, String.valueOf(child.id()))).isOne();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_department_closure WHERE tenant_id=? AND descendant_id=?", Integer.class, tenant, child.id())).isZero();
    }

    @Test
    void departmentDetailsKeepCreationAuditAndReplaceOnlyModificationAudit() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO hr_employee(tenant_id,employee_code,employee_name,employment_status,mobile)
                VALUES(?,'EMPTEST1','张三','ACTIVE','13800000001'),(?,'EMPTEST2','李四','ACTIVE','13800000002')
                """, tenant, tenant);
        var created = organizations.saveDepartment(tenant, null,
            new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "杭州销售部", 3, "ACTIVE", 0,
                "EMPTEST1", "0571-12345678", java.time.LocalDate.of(2020, 5, 6)), "creator-a");
        assertThat(created.leaderName()).isEqualTo("张三");
        assertThat(created.contactPhone()).isEqualTo("13800000001");
        assertThat(created.establishedDate()).isEqualTo(java.time.LocalDate.of(2020, 5, 6));
        assertThat(created.createdBy()).isEqualTo("creator-a");
        assertThat(created.updatedBy()).isEqualTo("creator-a");
        assertThat(created.createdTime()).isNotNull();
        assertThat(created.updatedTime()).isEqualTo(created.createdTime());
        jdbcTemplate.update("UPDATE hr_department SET contact_phone='0571-12345678' WHERE tenant_id=? AND id=?", tenant, created.id());
        jdbcTemplate.update("UPDATE hr_employee SET mobile='13800000003' WHERE tenant_id=? AND employee_code='EMPTEST1'", tenant);
        assertThat(organizations.departments(tenant)).singleElement()
                .extracting(com.rigour.hr.api.v1.model.HrDepartmentView::contactPhone).isEqualTo("13800000003");
        var changed = organizations.saveDepartment(tenant, created.id(),
            new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "杭州销售部", 4, "ACTIVE", created.revision(),
                "EMPTEST2", null, java.time.LocalDate.of(2021, 1, 1)), "editor-b");
        assertThat(changed.createdBy()).isEqualTo(created.createdBy());
        assertThat(changed.createdTime()).isEqualTo(created.createdTime());
        assertThat(changed.updatedBy()).isEqualTo("editor-b");
        assertThat(changed.updatedTime()).isAfterOrEqualTo(created.updatedTime());
        assertThat(changed.contactPhone()).isEqualTo("13800000002");
        assertThat(changed.leaderName()).isEqualTo("李四");
        assertThat(changed.establishedDate()).isEqualTo(java.time.LocalDate.of(2021, 1, 1));
        assertThat(organizations.departments(tenant)).containsExactly(changed);
        var withoutLeader = organizations.saveDepartment(tenant, created.id(),
            new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "杭州销售部", 4, "ACTIVE", changed.revision(),
                null, null, changed.establishedDate()), "editor-b");
        assertThat(withoutLeader.contactPhone()).isNull();
    }

    @Test
    void departmentChangesKeepAssignmentHistoryAndRevocationVersion() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update(
                "INSERT INTO"
                    + " hr_position(tenant_id,position_code,position_name,status_code)"
                    + " VALUES(?, 'SALES', '业务员', 'ACTIVE')",
                tenant);
        var root =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                null, "华东", 0, "ACTIVE", 0, null, null, null),
                        "admin");
        var hz =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                root.id(), "杭州", 0, "ACTIVE", 0, null, null, null),
                        "admin");
        var jh =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                root.id(), "金华", 1, "ACTIVE", 0, null, null, null),
                        "admin");
        long employee =
                organizations.saveEmployee(
                        tenant, null, employee("张三", hz.id(), "ACTIVE", 0), "admin");
        String code =
                jdbcTemplate.queryForObject(
                        "SELECT employee_code FROM hr_employee WHERE id=?", String.class, employee);
        var first = organizations.identity(tenant, code).orElseThrow();
        assertThat(first.usable()).isTrue();
        assertThat(first.departmentAncestorIds()).containsExactlyInAnyOrder(hz.id(), root.id());
        organizations.saveEmployee(
                tenant,
                employee,
                employee("张三", jh.id(), "ACTIVE", first.employeeRevision()),
                "admin");
        var second = organizations.identity(tenant, code).orElseThrow();
        assertThat(second.departmentId()).isEqualTo(jh.id());
        var terms = organizations.assignments(tenant, employee);
        assertThat(terms).hasSize(2);
        assertThat(terms.getLast().effectiveTo()).isEqualTo(terms.getFirst().effectiveFrom());
        assertThat(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND"
                                    + " department_id=? AND effective_to IS NOT NULL",
                                Integer.class,
                                tenant,
                                hz.id()))
                .isEqualTo(1);
        organizations.saveEmployee(
                tenant,
                employee,
                employee("张三", jh.id(), "INACTIVE", second.employeeRevision()),
                "admin");
        var departed = organizations.identity(tenant, code).orElseThrow();
        assertThat(departed.usable()).isFalse();
        assertThat(departed.accessVersion()).isEqualTo(first.accessVersion() + 1);
        organizations.saveEmployee(
                tenant,
                employee,
                employee("张三", jh.id(), "ACTIVE", departed.employeeRevision()),
                "admin");
        assertThat(organizations.identity(tenant, code).orElseThrow().accessVersion())
                .isEqualTo(departed.accessVersion());
        assertThat(organizations.identity("other-tenant", code)).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                organizations.saveDepartment(
                                        tenant,
                                        root.id(),
                                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                                hz.id(), "循环", 0, "ACTIVE", root.revision(), null, null, null),
                                        "admin"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(
                        organizations.departments(tenant).stream()
                                .filter(d -> d.id().equals(root.id()))
                                .findFirst()
                                .orElseThrow()
                                .parentId())
                .isNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                organizations.saveDepartment(
                                        "other-tenant",
                                        null,
                                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                                hz.id(), "跨租户", 0, "ACTIVE", 0, null, null, null),
                                        "admin"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void departureUsesLastBusinessDayAndKeepsPreviousTermsIntact() {
        String tenant = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "INSERT INTO hr_position(tenant_id,position_code,position_name,status_code)"
                    + " VALUES(?, 'SALES', '业务员', 'ACTIVE')",
                tenant);
        var department = organizations.saveDepartment(
                tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                        null, "离职日期测试部", 0, "ACTIVE", 0, null, null, null), "admin");
        Instant entryDate = Instant.parse("2025-10-23T16:00:00Z");
        Instant leaveDate = Instant.parse("2025-10-30T16:00:00Z");
        long employee = organizations.saveEmployee(
                tenant, null, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "月底离职测试员工", department.id(), "SALES", "ACTIVE", null, null,
                        entryDate, null, null, 0, null, null), "admin");
        organizations.saveEmployee(
                tenant, employee, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "月底离职测试员工", department.id(), "SALES", "LEFT", null, null,
                        entryDate, leaveDate, null, 1, null, null), "admin");

        Instant endExclusive = Instant.parse("2025-10-31T16:00:00Z");
        assertThat(organizations.assignments(tenant, employee)).singleElement().satisfies(term -> {
            assertThat(term.effectiveFrom()).isEqualTo(entryDate);
            assertThat(term.effectiveTo()).isEqualTo(endExclusive);
        });
        String employeeCode = jdbcTemplate.queryForObject(
                "SELECT employee_code FROM hr_employee WHERE id=?", String.class, employee);
        var lastDay = java.time.LocalDate.of(2025, 10, 31);
        assertThat(payroll.departmentAt(tenant, employeeCode, lastDay)).isEqualTo(department.id());
        assertThat(payroll.preparationDepartments(tenant, List.of(employeeCode), "2025-10", lastDay))
                .containsEntry(employeeCode, department.id());
        assertThat(payroll.departmentAt(tenant, employeeCode, lastDay.plusDays(1))).isNull();
        assertThat(payroll.preparationDepartments(
                tenant, List.of(employeeCode), "2025-11", lastDay.plusDays(1))).isEmpty();

        organizations.saveEmployee(
                tenant, employee, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "月底离职测试员工", department.id(), "SALES", "ACTIVE", null, null,
                        entryDate, null, null, 2, null, null), "admin");

        var terms = organizations.assignments(tenant, employee);
        assertThat(terms).hasSize(2);
        assertThat(terms.getFirst().effectiveFrom()).isAfter(endExclusive);
        assertThat(terms.getLast().effectiveFrom()).isEqualTo(entryDate);
        assertThat(terms.getLast().effectiveTo()).isEqualTo(endExclusive);
    }

    @Test
    void payrollUsesEntryDayForAnAuditedLateFirstAssignmentWithoutChangingHistory() {
        var fixture = latePayrollAssignment();
        recordFirstAssignmentAudit(fixture.tenant());
        LocalDate entryDay = LocalDate.of(2026, 10, 24);
        LocalDate monthEnd = LocalDate.of(2026, 10, 31);
        var otherTenant = latePayrollAssignment();
        assertThat(payroll.payrollDepartmentAt(otherTenant.tenant(), "E1", monthEnd)).isNull();
        recordFirstAssignmentAudit(otherTenant.tenant());

        assertThat(payroll.payrollDepartmentAt(fixture.tenant(), "E1", entryDay.minusDays(1))).isNull();
        assertThat(payroll.payrollDepartmentAt(fixture.tenant(), "E1", entryDay))
                .isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentAt(fixture.tenant(), "E1", monthEnd))
                .isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentsDuring(fixture.tenant(), "E1", entryDay, monthEnd))
                .containsExactly(fixture.first());
        assertThat(payroll.preparationDepartments(fixture.tenant(), List.of("E1"), "2026-10", monthEnd))
                .containsExactlyEntriesOf(java.util.Map.of("E1", fixture.first()));
        assertThat(payroll.preparationDepartments(otherTenant.tenant(), List.of("E1"), "2026-10", monthEnd))
                .containsExactlyEntriesOf(java.util.Map.of("E1", otherTenant.first()));

        assertThat(payroll.departmentAt(fixture.tenant(), "E1", monthEnd)).isNull();
        assertThat(organizations.assignments(fixture.tenant(), fixture.employeeId()))
                .singleElement().satisfies(term -> {
                    assertThat(term.effectiveFrom()).isEqualTo(Instant.parse("2026-11-03T05:52:47.359832Z"));
                    assertThat(term.payrollEffectiveFrom()).isEqualTo(Instant.parse("2026-10-23T16:00:00Z"));
                });
        assertThat(payroll.byMonth(fixture.tenant(), "E1", "2026-10")).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2025-12-31", "2024-02-29"})
    void monthlyPreparationUsesHireDateAcrossYearEndAndLeapFebruary(String date) {
        LocalDate hire = LocalDate.parse(date);
        YearMonth hireMonth = YearMonth.from(hire);
        YearMonth nextMonth = hireMonth.plusMonths(1);
        LocalDate transfer = hireMonth.plusMonths(2).atDay(9);
        var businessZone = ZoneId.of("Asia/Shanghai");
        LocalDateTime entry = LocalDateTime.ofInstant(hire.atTime(13, 0).atZone(businessZone).toInstant(),
                ZoneOffset.UTC);
        LocalDateTime registration = entry.plusDays(4);
        LocalDateTime transferStart = LocalDateTime.ofInstant(transfer.atStartOfDay(businessZone).toInstant(),
                ZoneOffset.UTC);
        var fixture = latePayrollAssignment(entry, registration);
        String tenant = fixture.tenant();
        payrollOrgEvent(tenant, 1, "EMPLOYEE_CREATE", "onboarding", registration.minusDays(1).toString());
        payrollOrgEvent(tenant, 2, "EMPLOYEE_UPDATE", "registration", registration.plusNanos(295_000).toString());
        jdbcTemplate.update("UPDATE hr_employee_assignment SET effective_to=? WHERE tenant_id=? AND employee_code='E1'",
                transferStart, tenant);
        jdbcTemplate.update("UPDATE hr_employee SET department_id=? WHERE tenant_id=? AND employee_code='E1'",
                fixture.next(), tenant);
        addPayrollAssignment(tenant, fixture.next(), transferStart, null, "transfer-actor");
        payrollOrgEvent(tenant, 3, "EMPLOYEE_UPDATE", "transfer-actor", transferStart.toString());
        configurePayrollForHireMonth(fixture, hireMonth);

        assertThat(payroll.payrollDepartmentAt(tenant, "E1", hire.minusDays(1))).isNull();
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", hire)).isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", hireMonth.atEndOfMonth())).isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", nextMonth.atEndOfMonth())).isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", transfer.minusDays(1))).isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", transfer)).isEqualTo(fixture.next());

        authorizePayrollPreparation(tenant);
        try {
            assertThat(payrollWorkflow.preparation(hireMonth.minusMonths(1).toString()).employees()).isEmpty();
            assertThat(payrollWorkflow.preparation(hireMonth.toString()).employees())
                    .singleElement().satisfies(row -> {
                        assertThat(row.entryDate()).isEqualTo(hire);
                        assertThat(row.departmentId()).isEqualTo(fixture.first());
                        assertThat(row.ruleIssues()).isEmpty();
                        assertThat(row.canCalculate()).isTrue();
                    });
            assertThat(payrollWorkflow.preparation(nextMonth.toString()).employees())
                    .singleElement().satisfies(row -> {
                        assertThat(row.departmentId()).isEqualTo(fixture.first());
                        assertThat(row.ruleIssues()).containsExactly(
                                "绩效规则未配置", "销售补贴规则未配置", "提成规则未配置", "考勤规则未配置");
                        assertThat(row.canCalculate()).isFalse();
                    });
            assertThat(payroll.byMonth(tenant, "E1", hireMonth.toString())).isEmpty();
        } finally {
            TestAuthorizationContext.clear();
        }
    }

    private void authorizePayrollPreparation(String tenant) {
        UUID tenantId = UUID.fromString(tenant), user = UUID.randomUUID();
        String permission = "hr:payroll:read";
        var caller = new CallerIdentity("TENANT", user, tenantId, user, null, UUID.randomUUID(),
                1, 1, 1, Set.of(), Set.of(permission));
        var none = new SupplyAuthorizationView.Limit("NONE", List.of());
        var scope = new SupplyAuthorizationView.Clause(UUID.randomUUID(), "EMPLOYEE", "ALL",
                none, none, none, false);
        org.mockito.Mockito.when(authorizations.authorization(caller, permission)).thenReturn(
                new SupplyAuthorizationView("ACTIVE", tenantId, user, "HR", 1, 1, 1, 1, Set.of(permission),
                        permission, true, List.of(scope), none, none));
        TestAuthorizationContext.set(caller);
    }

    private void configurePayrollForHireMonth(LatePayrollAssignment fixture, YearMonth month) {
        var template = PayrollSchemeTestFixture.definition();
        var salary = new PayrollSalaryStandard(
                new PayrollSchemeBaseSalary("FIXED", new BigDecimal("6000"), List.of(), null),
                new BigDecimal("1000"), template.proration());
        var departments = List.of(fixture.first());
        var from = month.atDay(1);
        var to = month.atEndOfMonth();
        // Keep personal salary active in the next month to isolate expiration of departmental rules.
        for (var definition : List.of(
                new PayrollComponentDefinition("销售薪资", "SALARY", "SALES", List.of(), from,
                        month.plusMonths(1).atEndOfMonth(), salary, null, null, null, null, List.of("E1")),
                new PayrollComponentDefinition("部门绩效", "PERFORMANCE", "SALES", departments, from, to,
                        null, new PayrollPerformanceStandard("FIXED", null, null), null, null),
                new PayrollComponentDefinition("部门提成", "COMMISSION", "SALES", departments, from, to,
                        null, null, template.commission(), null),
                new PayrollComponentDefinition("部门考勤", "ATTENDANCE", "SALES", departments, from, to,
                        null, null, null, template.calendar()),
                new PayrollComponentDefinition("销售补贴", "ALLOWANCE", "SALES", departments, from, to, null, null,
                        null, null, new PayrollAllowanceStandard(List.of(), "NONE"), List.of()))) {
            payrollComponents.save(fixture.tenant(),
                    new PayrollComponentSaveCommand(UUID.randomUUID().toString(), null, definition, "测试工资规则"),
                    "payroll-fixture");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void sourceSyncAlignsFirstAssignmentForAnAlreadyActiveEmployee(boolean legacyLateRegistration) {
        var fixture = latePayrollAssignment();
        String tenant = fixture.tenant();
        Long existingAssignmentId = null;
        if (legacyLateRegistration) {
            recordFirstAssignmentAudit(tenant);
            existingAssignmentId = organizations.assignments(tenant, fixture.employeeId()).getFirst().id();
        } else {
            jdbcTemplate.update("DELETE FROM hr_employee_assignment WHERE tenant_id=? AND employee_code='E1'", tenant);
            payrollOrgEvent(tenant, 1, "EMPLOYEE_SOURCE_CREATE", "source-actor", "2026-10-26T06:48:27.684558");
        }
        jdbcTemplate.update("INSERT INTO hr_organization_state(tenant_id,version) VALUES(?,2)", tenant);
        jdbcTemplate.update("""
                INSERT INTO hr_employee_source_binding(tenant_id,employee_code,source_system,
                    source_tenant_key,source_employee_id)
                VALUES(?,'E1','FEISHU','DEFAULT','staff-1')
                """, tenant);
        var incoming = new com.rigour.hr.api.v1.model.ExternalEmployeeRowCommand(
                null, "DEFAULT", "staff-1", "source-account", "来源员工", null, null, null,
                null, null, null, null, null, "ACTIVE", Instant.parse("2026-10-24T03:00:00Z"),
                null, null, null, "payroll-assignment-update", "{}");
        var codes = new com.rigour.shared.core.code.BusinessCodeGenerator();

        var result = employeeStore.syncExternalEmployees(tenant, "FEISHU", List.of(incoming), "source-actor", codes);

        assertThat(result.failed()).isZero();
        assertThat(result.updated()).isEqualTo(1);
        var terms = organizations.assignments(tenant, fixture.employeeId());
        assertThat(terms).singleElement().satisfies(term -> {
            assertThat(term.effectiveFrom()).isEqualTo(Instant.parse("2026-10-23T16:00:00Z"));
            assertThat(term.departmentId()).isEqualTo(fixture.first());
            assertThat(term.effectiveTo()).isNull();
        });
        if (legacyLateRegistration) assertThat(terms.getFirst().id()).isEqualTo(existingAssignmentId);
        assertThat(payroll.departmentAt(tenant, "E1", LocalDate.of(2026, 10, 31))).isEqualTo(fixture.first());

        var retry = employeeStore.syncExternalEmployees(tenant, "FEISHU", List.of(incoming), "source-actor", codes);
        assertThat(retry.unchanged()).isEqualTo(1);
        assertThat(organizations.assignments(tenant, fixture.employeeId())).isEqualTo(terms);
        assertThat(assignmentDateRepairCount(tenant, "E1")).isEqualTo(legacyLateRegistration ? 1 : 0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2025-10-20", "2025-10-27"})
    void employeeEntryDateCorrectionRealignsTheExistingFirstAssignment(String correctedDate) {
        String tenant = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','销售','ACTIVE')
                """, tenant);
        var department = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                        null, "入职日期测试部", 0, "ACTIVE", 0, null, null, null), "hr");
        Instant original = Instant.parse("2025-10-24T03:00:00Z");
        long employeeId = organizations.saveEmployee(
                tenant, null, employeeWithEntryDate(department.id(), original, 0), "hr");
        var first = organizations.assignments(tenant, employeeId).getFirst();
        assertThat(first.effectiveFrom()).isEqualTo(Instant.parse("2025-10-23T16:00:00Z"));

        var businessDay = LocalDate.parse(correctedDate);
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        Instant corrected = businessDay.atTime(11, 0).atZone(zone).toInstant();
        organizations.saveEmployee(tenant, employeeId, employeeWithEntryDate(department.id(), corrected, 1), "hr");

        assertThat(organizations.assignments(tenant, employeeId)).singleElement().satisfies(term -> {
            assertThat(term.id()).isEqualTo(first.id());
            assertThat(term.departmentId()).isEqualTo(first.departmentId());
            assertThat(term.effectiveFrom()).isEqualTo(businessDay.atStartOfDay(zone).toInstant());
            assertThat(term.effectiveTo()).isNull();
        });
        String code = jdbcTemplate.queryForObject(
                "SELECT employee_code FROM hr_employee WHERE tenant_id=? AND id=?", String.class, tenant, employeeId);
        assertThat(payroll.departmentAt(tenant, code, businessDay.minusDays(1))).isNull();
        assertThat(payroll.departmentAt(tenant, code, businessDay)).isEqualTo(department.id());
        assertThat(assignmentDateRepairCount(tenant, code)).isEqualTo(1);
    }

    private static com.rigour.hr.api.v1.model.HrEmployeeCommand employeeWithEntryDate(
            long department, Instant entryDate, int revision) {
        return new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                "入职日期测试员工", department, "SALES", "ACTIVE", null, null,
                entryDate, null, null, revision, null, null);
    }

    private int assignmentDateRepairCount(String tenant, String employeeCode) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM hr_organization_change WHERE tenant_id=? AND object_ref=?
                  AND event_type='EMPLOYEE_FIRST_ASSIGNMENT_DATE_REPAIR'
                """, Integer.class, tenant, employeeCode);
    }

    @Test
    void payrollKeepsTransferDateAndExplicitMonthlyDepartment() {
        var fixture = latePayrollAssignment();
        String tenant = fixture.tenant();
        recordFirstAssignmentAudit(tenant);
        LocalDateTime nextStart = LocalDateTime.parse("2026-12-08T16:00:00");
        jdbcTemplate.update("UPDATE hr_employee_assignment SET effective_to=? WHERE tenant_id=? AND employee_code='E1'",
                nextStart, tenant);
        jdbcTemplate.update("UPDATE hr_employee SET department_id=? WHERE tenant_id=? AND employee_code='E1'",
                fixture.next(), tenant);
        addPayrollAssignment(tenant, fixture.next(), nextStart, null, "transfer-actor");
        payrollOrgEvent(tenant, 3, "EMPLOYEE_UPDATE", "transfer-actor", "2026-12-08T16:00:00");

        assertThat(payroll.payrollDepartmentAt(tenant, "E1", LocalDate.of(2026, 10, 31)))
                .isEqualTo(fixture.first());
        LocalDate transferDay = LocalDate.of(2026, 12, 9);
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", transferDay.minusDays(1)))
                .isEqualTo(fixture.first());
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", transferDay)).isEqualTo(fixture.next());
        assertThat(payroll.payrollDepartmentsDuring(tenant, "E1", transferDay.minusDays(1), transferDay))
                .containsExactlyInAnyOrder(fixture.first(), fixture.next());

        jdbcTemplate.update("""
                INSERT INTO hr_payroll_input(tenant_id,employee_code,payroll_month,deduction,reason,
                                             updated_by,department_override_id)
                VALUES(?,'E1','2026-12',0,'人工核定','payroll',?)
                """, tenant, fixture.first());
        assertThat(payroll.preparationDepartments(tenant, List.of("E1"), "2026-12", transferDay))
                .containsEntry("E1", fixture.first());

        var beforeEntry = new HrPayrollStore.DepartmentDate("E1", LocalDate.of(2026, 10, 23));
        var entry = new HrPayrollStore.DepartmentDate("E1", LocalDate.of(2026, 10, 24));
        var beforeTransfer = new HrPayrollStore.DepartmentDate("E1", transferDay.minusDays(1));
        var onTransfer = new HrPayrollStore.DepartmentDate("E1", transferDay);
        var missing = new HrPayrollStore.DepartmentDate("UNKNOWN", transferDay);
        var dates = List.of(beforeEntry, entry, beforeTransfer, onTransfer, missing, onTransfer);
        assertThat(payroll.payrollDepartmentsAt(tenant, dates)).containsExactlyInAnyOrderEntriesOf(Map.of(
                entry, fixture.first(), beforeTransfer, fixture.first(), onTransfer, fixture.next()));
        assertThat(payroll.payrollDepartmentsAt(UUID.randomUUID().toString(), dates)).isEmpty();
        addPayrollAssignment(tenant, fixture.first(), nextStart.plusHours(2), nextStart.plusHours(4), "overlapping-record");
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", transferDay)).isNull();
        assertThat(payroll.payrollDepartmentsAt(tenant, dates)).containsExactlyInAnyOrderEntriesOf(Map.of(
                entry, fixture.first(), beforeTransfer, fixture.first()));
        assertThat(payroll.payrollDepartmentEvidenceAt(tenant, dates))
                .containsEntry(beforeEntry, new HrPayrollStore.DepartmentEvidence(null, 0, false, true))
                .containsEntry(onTransfer, new HrPayrollStore.DepartmentEvidence(null, 2, false))
                .doesNotContainKey(missing);

        var leaveTime = nextStart.plusDays(3).plusHours(8);
        jdbcTemplate.update("UPDATE hr_employee SET employment_status='LEFT',leave_date=? WHERE tenant_id=? AND employee_code='E1'",
                leaveTime, tenant);
        jdbcTemplate.update("UPDATE hr_employee_assignment SET effective_to=? WHERE tenant_id=? AND employee_code='E1' AND effective_from=?",
                leaveTime, tenant, nextStart);
        var leaveDay = new HrPayrollStore.DepartmentDate("E1", transferDay.plusDays(3));
        var afterLeave = new HrPayrollStore.DepartmentDate("E1", transferDay.plusDays(4));
        assertThat(payroll.payrollDepartmentEvidenceAt(tenant, List.of(leaveDay, afterLeave)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        leaveDay, new HrPayrollStore.DepartmentEvidence(fixture.next(), 1, false),
                        afterLeave, new HrPayrollStore.DepartmentEvidence(null, 0, true)));
    }

    @Test
    void payrollLeavesAnUnverifiedFirstAssignmentGapAndRehireGapUnresolved() {
        var fixture = latePayrollAssignment();
        String tenant = fixture.tenant();
        LocalDate monthEnd = LocalDate.of(2026, 10, 31);
        payrollOrgEvent(tenant, 1, "EMPLOYEE_CREATE", "onboarding", "2026-10-26T06:48:27.684558");
        payrollOrgEvent(tenant, 2, "EMPLOYEE_UPDATE", "different-actor", "2026-11-03T05:52:47.360127");
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", monthEnd)).isNull();
        assertThat(payroll.preparationDepartments(tenant, List.of("E1"), "2026-10", monthEnd)).isEmpty();
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", LocalDate.of(2026, 11, 3)))
                .isEqualTo(fixture.first());

        jdbcTemplate.update("DELETE FROM hr_organization_change WHERE tenant_id=?", tenant);
        recordFirstAssignmentAudit(tenant);
        payrollOrgEvent(tenant, 3, "EMPLOYEE_UPDATE", "registration", "2026-11-03T05:52:48");
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", monthEnd)).isNull();

        var rehired = latePayrollAssignment();
        recordFirstAssignmentAudit(rehired.tenant());
        addPayrollAssignment(rehired.tenant(), rehired.next(), LocalDateTime.parse("2026-08-31T16:00:00"),
                LocalDateTime.parse("2026-09-30T16:00:00"), "earlier-actor");
        assertThat(payroll.payrollDepartmentAt(rehired.tenant(), "E1", monthEnd)).isNull();
        assertThat(payroll.preparationDepartments(rehired.tenant(), List.of("E1"), "2026-10", monthEnd))
                .isEmpty();
    }

    @Test
    void exactOrderTimeSeparatesSameDayTransfersAndRejectsTrueOverlaps() {
        var entry = LocalDateTime.parse("2026-08-02T16:00:00");
        var fixture = latePayrollAssignment(entry, entry);
        String tenant = fixture.tenant();
        var transfer = LocalDateTime.parse("2026-09-16T05:12:08.123456");
        jdbcTemplate.update("UPDATE hr_employee_assignment SET effective_to=? WHERE tenant_id=? AND employee_code='E1'",
                transfer, tenant);
        addPayrollAssignment(tenant, fixture.next(), transfer, null, "transfer");
        var day = new HrPayrollStore.DepartmentDate("E1", LocalDate.of(2026, 9, 16));
        assertThat(payroll.payrollDepartmentEvidenceAt(tenant, List.of(day)).get(day).departmentCount()).isEqualTo(2);
        var justBefore = new HrPayrollStore.DepartmentInstant("E1", transfer.minusNanos(1_000));
        var atTransfer = new HrPayrollStore.DepartmentInstant("E1", transfer);
        var overlappingTime = new HrPayrollStore.DepartmentInstant("E1", transfer.plusHours(1));
        var dates = List.of(justBefore, atTransfer, overlappingTime);
        assertThat(payroll.payrollDepartmentsAtOrderTime(tenant, dates)).containsExactlyInAnyOrderEntriesOf(Map.of(
                justBefore, fixture.first(), atTransfer, fixture.next(), overlappingTime, fixture.next()));
        assertThat(payroll.payrollDepartmentsAtOrderTime(UUID.randomUUID().toString(), dates)).isEmpty();

        addPayrollAssignment(tenant, fixture.first(), transfer.plusMinutes(30), transfer.plusHours(2), "overlap");
        assertThat(payroll.payrollDepartmentsAtOrderTime(tenant, dates)).containsExactlyInAnyOrderEntriesOf(Map.of(
                justBefore, fixture.first(), atTransfer, fixture.next()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ROSTER_IMPORT", "SHIFTED_UPDATE", "DUPLICATE_CREATION",
            "COMPETING_REGISTRATION", "WRONG_ACTOR", "REHIRE", "OUTSIDE_LEGACY_BATCH"})
    void payrollAcceptsOnlyUniqueAuditedLegacyRosterRegistration(String scenario) {
        var entry = LocalDateTime.parse("2026-08-02T16:00:00");
        var registration = LocalDateTime.parse("2026-09-16T02:18:20.125000");
        if (scenario.equals("OUTSIDE_LEGACY_BATCH")) registration = registration.plusDays(1);
        var fixture = latePayrollAssignment(entry, registration);
        String tenant = fixture.tenant();
        var localAudit = registration.plusHours(8).plusNanos(850_000);
        if (scenario.equals("SHIFTED_UPDATE")) {
            payrollOrgEvent(tenant, 1, "EMPLOYEE_CREATE", "onboarding", registration.minusDays(2).toString());
            payrollOrgEvent(tenant, 2, "EMPLOYEE_UPDATE", "registration", localAudit.toString());
        } else {
            String actor = scenario.equals("WRONG_ACTOR") ? "unrelated" : "registration";
            payrollOrgEvent(tenant, 1, "EMPLOYEE_ROSTER_IMPORT", actor, localAudit.toString());
            payrollOrgEvent(tenant, 2, "EMPLOYEE_UPDATE", "profile-update", registration.plusDays(7).toString());
        }
        if (scenario.equals("DUPLICATE_CREATION"))
            payrollOrgEvent(tenant, 3, "EMPLOYEE_SOURCE_CREATE", "external-source", registration.plusDays(10).toString());
        if (scenario.equals("COMPETING_REGISTRATION"))
            payrollOrgEvent(tenant, 3, "EMPLOYEE_UPDATE", "registration", registration.plusSeconds(1).toString());
        if (scenario.equals("REHIRE"))
            addPayrollAssignment(tenant, fixture.next(), entry.minusMonths(3), entry.minusMonths(1), "earlier-actor");

        var entryDay = LocalDate.of(2026, 8, 3);
        var beforeEntry = new HrPayrollStore.DepartmentDate("E1", entryDay.minusDays(1));
        var onEntry = new HrPayrollStore.DepartmentDate("E1", entryDay);
        var historicalOrder = new HrPayrollStore.DepartmentDate("E1", LocalDate.of(2026, 9, 10));
        Long expectedDepartment = scenario.equals("ROSTER_IMPORT") ? fixture.first() : null;
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", beforeEntry.date())).isNull();
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", onEntry.date())).isEqualTo(expectedDepartment);
        assertThat(payroll.payrollDepartmentAt(tenant, "E1", historicalOrder.date())).isEqualTo(expectedDepartment);
        var matches = payroll.payrollDepartmentEvidenceAt(tenant, List.of(beforeEntry, onEntry, historicalOrder));
        assertThat(matches.get(beforeEntry).departmentId()).isNull();
        assertThat(matches.get(onEntry).departmentId()).isEqualTo(expectedDepartment);
        assertThat(matches.get(historicalOrder).departmentId()).isEqualTo(expectedDepartment);

        var stored = jdbcTemplate.queryForObject("""
                SELECT effective_from FROM hr_employee_assignment
                WHERE tenant_id=? AND employee_code='E1' AND department_id=?
                """, LocalDateTime.class, tenant, fixture.first());
        assertThat(stored).isEqualTo(registration);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"VERIFIED", "ACTIVE", "HAS_ASSIGNMENT", "WRONG_SOURCE",
            "WRONG_SOURCE_ENTRY", "WRONG_HIRE_SERIAL", "WRONG_LEAVE_SERIAL", "DUPLICATE_DEPARTMENT", "DUPLICATE_IMPORT",
            "PREHIRE_ORDER", "POST_LEAVE_ORDER", "OTHER_IMPORT_DATE", "SOURCE_REWRITTEN"})
    void onlyCommissionReadsAuditedRosterCityForFormerEmployeesWithNoAssignments(String scenario) {
        var entry = LocalDateTime.parse("2026-08-02T16:00:00");
        var leave = LocalDateTime.parse("2026-09-06T08:00:00");
        var fixture = latePayrollAssignment(entry, LocalDateTime.parse("2026-09-16T02:18:20.125000"));
        String tenant = fixture.tenant();
        var excelEpoch = LocalDate.of(1899, 12, 30);
        long hireSerial = excelEpoch.until(LocalDate.of(2026, 8, 3), java.time.temporal.ChronoUnit.DAYS);
        long leaveSerial = excelEpoch.until(LocalDate.of(2026, 9, 6), java.time.temporal.ChronoUnit.DAYS);
        if (!scenario.equals("HAS_ASSIGNMENT"))
            jdbcTemplate.update("DELETE FROM hr_employee_assignment WHERE tenant_id=?", tenant);
        jdbcTemplate.update("UPDATE hr_department SET department_name='东莞市' WHERE tenant_id=? AND id=?",
                tenant, fixture.first());
        jdbcTemplate.update("""
                UPDATE hr_employee SET employment_status=?,leave_date=?,department_id=?,city_name='金华',
                  source_system=?,source_created_at=?,source_payload_json=JSON_OBJECT('城市','东莞','入职日期',?,'离职日期',?)
                WHERE tenant_id=? AND employee_code='E1'
                """, scenario.equals("ACTIVE") ? "ACTIVE" : "LEFT", scenario.equals("ACTIVE") ? null : leave,
                fixture.next(), scenario.equals("WRONG_SOURCE") ? "DINGHUOBAO" : "FEISHU",
                scenario.equals("WRONG_SOURCE_ENTRY") ? entry.plusDays(1) : entry,
                scenario.equals("WRONG_HIRE_SERIAL") ? hireSerial + 1 : hireSerial,
                scenario.equals("WRONG_LEAVE_SERIAL") ? leaveSerial + 1 : leaveSerial, tenant);
        payrollOrgEvent(tenant, 1, "EMPLOYEE_ROSTER_IMPORT", "roster",
                scenario.equals("OTHER_IMPORT_DATE") ? "2026-09-17T10:18:20" : "2026-09-16T10:18:20");
        payrollOrgEvent(tenant, 2, "EMPLOYEE_UPDATE", "profile", "2026-10-02T02:00:00");
        if (scenario.equals("DUPLICATE_IMPORT"))
            payrollOrgEvent(tenant, 3, "EMPLOYEE_SOURCE_CREATE", "source", "2026-10-03T02:00:00");
        if (scenario.equals("SOURCE_REWRITTEN"))
            payrollOrgEvent(tenant, 3, "EMPLOYEE_SOURCE_UPDATE", "source", "2026-10-03T02:00:00");
        if (scenario.equals("DUPLICATE_DEPARTMENT"))
            jdbcTemplate.update("UPDATE hr_department SET department_name='东莞' WHERE tenant_id=? AND id=?",
                    tenant, fixture.next());
        var orderDate = switch (scenario) {
            case "PREHIRE_ORDER" -> LocalDate.of(2026, 8, 2);
            case "POST_LEAVE_ORDER" -> LocalDate.of(2026, 9, 7);
            default -> LocalDate.of(2026, 8, 20);
        };
        var key = new HrPayrollStore.DepartmentDate("E1", orderDate);

        var actual = payroll.commissionRosterDepartments(tenant, List.of(key));
        if (scenario.equals("VERIFIED")) {
            assertThat(actual).containsExactlyEntriesOf(Map.of(key,
                    new HrPayrollStore.CommissionRosterDepartment(fixture.first(), "东莞")));
            assertThat(payroll.commissionRosterDepartments(UUID.randomUUID().toString(), List.of(key))).isEmpty();
            assertThat(payroll.payrollDepartmentAt(tenant, "E1", orderDate)).isNull();
            assertThat(payroll.payrollDepartmentEvidenceAt(tenant, List.of(key)).get(key).departmentId()).isNull();
        } else {
            assertThat(actual).isEmpty();
        }
    }

    private record LatePayrollAssignment(String tenant, long employeeId, long first, long next) {}

    private LatePayrollAssignment latePayrollAssignment() {
        return latePayrollAssignment(LocalDateTime.parse("2026-10-23T16:00:00"),
                LocalDateTime.parse("2026-11-03T05:52:47.359832"));
    }

    private LatePayrollAssignment latePayrollAssignment(LocalDateTime entry, LocalDateTime registration) {
        String tenant = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO hr_department(tenant_id,department_code,department_name)
                VALUES(?,'FIRST','首任部门'),(?,'NEXT','调入部门')
                """, tenant, tenant);
        long first = jdbcTemplate.queryForObject(
                "SELECT id FROM hr_department WHERE tenant_id=? AND department_code='FIRST'", Long.class, tenant);
        long next = jdbcTemplate.queryForObject(
                "SELECT id FROM hr_department WHERE tenant_id=? AND department_code='NEXT'", Long.class, tenant);
        jdbcTemplate.update("""
                INSERT INTO hr_position(tenant_id,position_code,position_name,status_code)
                VALUES(?,'SALES','销售','ACTIVE')
                """, tenant);
        jdbcTemplate.update("""
                INSERT INTO hr_employee(tenant_id,employee_code,employee_name,department_id,
                                        primary_position_code,entry_date,payroll_category)
                VALUES(?,'E1','新入职销售',?,'SALES',?,'SALES')
                """, tenant, first, entry);
        long employeeId = jdbcTemplate.queryForObject(
                "SELECT id FROM hr_employee WHERE tenant_id=? AND employee_code='E1'", Long.class, tenant);
        addPayrollAssignment(tenant, first, registration, null, "registration");
        return new LatePayrollAssignment(tenant, employeeId, first, next);
    }

    private void addPayrollAssignment(
            String tenant, long department, LocalDateTime start, LocalDateTime end, String actor) {
        jdbcTemplate.update("""
                INSERT INTO hr_employee_assignment(tenant_id,employee_code,department_id,
                    department_name_snapshot,position_code,position_name_snapshot,effective_from,effective_to,actor_id)
                VALUES(?,'E1',?,'部门快照','SALES','销售',?,?,?)
                """, tenant, department, start, end, actor);
    }

    private void recordFirstAssignmentAudit(String tenant) {
        payrollOrgEvent(tenant, 1, "EMPLOYEE_CREATE", "onboarding", "2026-10-26T06:48:27.684558");
        payrollOrgEvent(tenant, 2, "EMPLOYEE_UPDATE", "registration", "2026-11-03T05:52:47.360127");
    }

    private void payrollOrgEvent(String tenant, long version, String type, String actor, String timestamp) {
        jdbcTemplate.update("""
                INSERT INTO hr_organization_change(tenant_id,version,event_type,object_ref,actor_id,created_time)
                VALUES(?,?,?,'E1',?,?)
                """, tenant, version, type, actor, LocalDateTime.parse(timestamp));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void cancelFutureDeparturePreservesAssignmentUntilAnyActualTransfer(boolean transfer) {
        String tenant = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "INSERT INTO hr_position(tenant_id,position_code,position_name,status_code)"
                    + " VALUES(?, 'SALES', '业务员', 'ACTIVE')", tenant);
        var firstDepartment = organizations.saveDepartment(
                tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                        null, "原部门", 0, "ACTIVE", 0, null, null, null), "admin");
        var nextDepartment = organizations.saveDepartment(
                tenant, null, new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                        null, "调入部门", 0, "ACTIVE", 0, null, null, null), "admin");
        var entryDate = Instant.parse("2025-10-23T16:00:00Z");
        var businessZone = java.time.ZoneId.of("Asia/Shanghai");
        var leaveDate = java.time.LocalDate.now(businessZone).plusDays(5)
                .atStartOfDay(businessZone).toInstant();
        long employee = organizations.saveEmployee(
                tenant, null, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "预登记离职测试员工", firstDepartment.id(), "SALES", "ACTIVE", null, null,
                        entryDate, null, null, 0, null, null), "admin");
        organizations.saveEmployee(
                tenant, employee, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "预登记离职测试员工", firstDepartment.id(), "SALES", "LEFT", null, null,
                        entryDate, leaveDate, null, 1, null, null), "admin");
        var scheduled = organizations.assignments(tenant, employee).getFirst();
        assertThat(scheduled.effectiveTo()).isAfter(Instant.now());

        organizations.saveEmployee(
                tenant, employee, new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                        "预登记离职测试员工", transfer ? nextDepartment.id() : firstDepartment.id(),
                        "SALES", "ACTIVE", null, null, entryDate, null, null, 2, null, null), "admin");

        var assignments = organizations.assignments(tenant, employee);
        assertThat(assignments).hasSize(transfer ? 2 : 1);
        assertThat(assignments.getLast().id()).isEqualTo(scheduled.id());
        assertThat(assignments.getLast().effectiveFrom()).isEqualTo(entryDate);
        assertThat(assignments.getFirst().effectiveTo()).isNull();
        if (transfer) {
            assertThat(assignments.getFirst().departmentId()).isEqualTo(nextDepartment.id());
            assertThat(assignments.getLast().effectiveTo()).isEqualTo(assignments.getFirst().effectiveFrom());
            assertThat(assignments.getLast().effectiveTo()).isBefore(scheduled.effectiveTo());
        }
    }

    @Test
    void employeeProfileIsDetailOnlyAndDepartmentFilterIncludesDescendantsBeforePaging() {
        String tenant=java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','销售','ACTIVE')",tenant);
        var root=organizations.saveDepartment(tenant,null,new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"总部",0,"ACTIVE",0,null,null,null),"creator");
        var child=organizations.saveDepartment(tenant,null,new com.rigour.hr.api.v1.model.HrDepartmentCommand(root.id(),"杭州",0,"ACTIVE",0,null,null,null),"creator");
        var outside=organizations.saveDepartment(tenant,null,new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"其他",0,"ACTIVE",0,null,null,null),"creator");
        var profile=new com.rigour.hr.api.v1.model.HrEmployeeProfile("11010519491231002X",java.time.LocalDate.of(2027,1,1),"本科","测试户籍","居民户口","测试住址","0000000000000000","测试银行","公积金","测试联系人","00000000000","测试大学","测试专业","8000+8000","8000","3个月");
        var entry=java.time.Instant.parse("2020-01-01T00:00:00Z");
        long first=organizations.saveEmployee(tenant,null,new com.rigour.hr.api.v1.model.HrEmployeeCommand("测试甲",child.id(),"SALES","ACTIVE","00000000000",null,entry,null,"测试备注",0,profile,"S1"),"creator");
        long second=organizations.saveEmployee(tenant,null,employee("测试乙",root.id(),"ACTIVE",0),"creator");
        organizations.saveEmployee(tenant,null,employee("测试丙",outside.id(),"ACTIVE",0),"creator");
        var detail=employeeStore.employee(tenant,first).orElseThrow();
        assertThat(detail.profile()).isEqualTo(profile);
        assertThat(detail.jobGrade()).isEqualTo("S1");
        var gradeFilter = new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(
                null,null,null,null,null,null,null,null,null,null,root.id(),"SALES","S1",null);
        assertThat(employeeStore.employees(tenant,0,1,gradeFilter).total()).isEqualTo(1);
        assertThat(employeeStore.employees(tenant,0,1,gradeFilter).items()).extracting(e -> e.employeeName()).containsExactly("测试甲");
        var otherPosition = new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(
                null,null,null,null,null,null,null,null,null,null,root.id(),"OTHER","S1",null);
        assertThat(employeeStore.employees(tenant,0,20,otherPosition).total()).isZero();
        assertThat(employeeStore.employees("other-tenant",0,20,gradeFilter).total()).isZero();
        assertThat(detail.departmentId()).isEqualTo(child.id());
        var filter=new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(null,null,null,null,null,null,null,null,null,null,root.id(),null,null,null);
        var page=employeeStore.employees(tenant,0,1,filter);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(1).allMatch(e->e.profile()==null);
        assertThat(employeeStore.employees(tenant,1,1,filter).items()).hasSize(1);
        assertThat(employeeStore.employees("another-tenant",0,20,filter).total()).isZero();
        var leader=employeeStore.employee(tenant,second).orElseThrow();
        organizations.saveDepartment(tenant,child.id(),new com.rigour.hr.api.v1.model.HrDepartmentCommand(root.id(),"杭州",0,"ACTIVE",child.revision(),leader.employeeCode(),null,null),"editor");
        assertThat(employeeStore.employee(tenant,first).orElseThrow().departmentLeaderName()).isEqualTo("测试乙");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->organizations.saveDepartment("another-tenant",null,new com.rigour.hr.api.v1.model.HrDepartmentCommand(null,"越租户负责人",0,"ACTIVE",0,leader.employeeCode(),null,null),"editor"))
                .hasMessageContaining("当前企业");
        organizations.saveEmployee(tenant,first,new com.rigour.hr.api.v1.model.HrEmployeeCommand("测试甲",child.id(),"SALES","LEFT",null,null,entry,java.time.Instant.parse("2026-01-01T00:00:00Z"),null,detail.revision(),profile,"S1"),"editor");
        var updated=employeeStore.employee(tenant,first).orElseThrow();
        assertThat(updated.createdBy()).isEqualTo("creator");
        assertThat(updated.createdTime()).isEqualTo(detail.createdTime());
        assertThat(updated.updatedBy()).isEqualTo("editor");
        assertThat(updated.profile()).isEqualTo(profile);
    }

    private static com.rigour.hr.api.v1.model.HrEmployeeCommand employee(
            String name, Long department, String status, int revision) {
        return new com.rigour.hr.api.v1.model.HrEmployeeCommand(
                name, department, "SALES", status, null, null, null, null, null, revision, null, null);
    }

    @Autowired private com.rigour.hr.application.port.out.HrEmployeeStore employeeStore;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.rigour.tenant.iam.client.SupplyAuthorizationClient authorizations;

    @Test
    void employeeDepartmentScopeFiltersBeforePaginationAndProtectsDetails() {
        var tenantId = java.util.UUID.randomUUID();
        String tenant = tenantId.toString();
        jdbcTemplate.update(
                "INSERT INTO"
                    + " hr_position(tenant_id,position_code,position_name,status_code)"
                    + " VALUES(?, 'SALES', '业务员', 'ACTIVE')",
                tenant);
        var parent =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                null, "管理范围", 0, "ACTIVE", 0, null, null, null),
                        "admin");
        var child =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                parent.id(), "下级部门", 0, "ACTIVE", 0, null, null, null),
                        "admin");
        var other =
                organizations.saveDepartment(
                        tenant,
                        null,
                        new com.rigour.hr.api.v1.model.HrDepartmentCommand(
                                null, "范围之外", 1, "ACTIVE", 0, null, null, null),
                        "admin");
        organizations.saveEmployee(
                tenant, null, employee("可见一", parent.id(), "ACTIVE", 0), "admin");
        organizations.saveEmployee(tenant, null, employee("可见二", child.id(), "ACTIVE", 0), "admin");
        long hidden =
                organizations.saveEmployee(
                        tenant, null, employee("不可见", other.id(), "ACTIVE", 0), "admin");
        var user = java.util.UUID.randomUUID();
        var caller =
                new com.rigour.shared.context.CallerIdentity(
                        "TENANT",
                        user,
                        tenantId,
                        user,
                        null,
                        java.util.UUID.randomUUID(),
                        0,
                        0,
                        0,
                        java.util.Set.of(),
                        java.util.Set.of("hr:employee:read"));
        var none =
                new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit(
                        "NONE", java.util.List.of());
        var departments =
                new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit(
                        "SPECIFIED", java.util.List.of(parent.id().toString()));
        var clause =
                new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Clause(
                        java.util.UUID.randomUUID(),
                        "EMPLOYEE",
                        "DEPARTMENT",
                        departments,
                        none,
                        none,
                        true);
        org.mockito.Mockito.when(authorizations.authorization(caller, "hr:employee:read"))
                .thenReturn(
                        new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView(
                                "ACTIVE",
                                tenantId,
                                user,
                                "EMP-MANAGER",
                                1,
                                1,
                                1,
                                1,
                                java.util.Set.of("hr:employee:read"),
                                "hr:employee:read",
                                true,
                                java.util.List.of(clause),
                                none,
                                none));
        org.mockito.Mockito.when(authorizations.authorization(caller, "hr:employee:delete"))
                .thenReturn(new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView(
                        "ACTIVE", tenantId, user, "EMP-MANAGER", 1, 1, 1, 1,
                        java.util.Set.of("hr:employee:delete"), "hr:employee:delete", true,
                        java.util.List.of(clause), none, none));
        com.rigour.shared.context.TestAuthorizationContext.set(caller);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteEmployee(tenant, hidden, 1, user.toString()))
                    .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
            assertThat(jdbcTemplate.queryForObject("SELECT deleted FROM hr_employee WHERE tenant_id=? AND id=?", Integer.class, tenant, hidden)).isZero();
            var criteria =
                    new com.rigour.hr.application.port.out.HrEmployeeStore.EmployeeSearchCriteria(
                            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
            var page = employeeStore.employees(tenant, 0, 1, criteria);
            assertThat(page.total()).isEqualTo(2);
            assertThat(page.items()).hasSize(1);
            assertThat(employeeStore.employee(tenant, hidden)).isEmpty();
            assertThat(organizations.identities(tenant, null, 0, 1).total()).isEqualTo(2);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> organizations.assignments(tenant, hidden))
                    .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        } finally {
            com.rigour.shared.context.TestAuthorizationContext.clear();
        }
    }

    @Test
    void identityReportsOnlyTheHighestActiveDepartmentsActuallyManagedByTheEmployee() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')", tenant);
        var parent = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "苏州战区", 0, "ACTIVE", 0, null, null, null), "admin");
        var home = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(parent.id(), "苏州市", 0, "ACTIVE", 0, null, null, null), "admin");
        var other = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "独立区域", 0, "ACTIVE", 0, null, null, null), "admin");
        var disabled = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "已停用区域", 0, "INACTIVE", 0, null, null, null), "admin");
        long id = organizations.saveEmployee(tenant, null, employee("战区负责人", home.id(), "ACTIVE", 0), "admin");
        String code = employeeStore.employee(tenant, id).orElseThrow().employeeCode();
        jdbcTemplate.update("UPDATE hr_department SET leader_employee_code=? WHERE tenant_id=? AND id IN (?,?,?,?)",
                code, tenant, parent.id(), home.id(), other.id(), disabled.id());
        var identity = organizations.identity(tenant, code).orElseThrow();
        assertThat(identity.departmentId()).isEqualTo(home.id());
        assertThat(identity.managedDepartmentIds()).containsExactlyInAnyOrder(parent.id(), other.id());
        jdbcTemplate.update("UPDATE hr_department SET leader_employee_code=NULL WHERE tenant_id=? AND id=?", tenant, parent.id());
        assertThat(organizations.identity(tenant, code).orElseThrow().managedDepartmentIds())
                .containsExactlyInAnyOrder(home.id(), other.id());
    }

    @Test
    void employeeDeletePreservesHistoryAndSourceTombstone() {
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("INSERT INTO hr_position(tenant_id,position_code,position_name,status_code) VALUES(?,'SALES','业务员','ACTIVE')", tenant);
        var dept = organizations.saveDepartment(tenant, null,
                new com.rigour.hr.api.v1.model.HrDepartmentCommand(null, "删除测试部", 0, "ACTIVE", 0, null, null, null), "admin");
        long id = organizations.saveEmployee(tenant, null, employee("删除测试员工", dept.id(), "ACTIVE", 0), "admin");
        var before = employeeStore.employee(tenant, id).orElseThrow();
        jdbcTemplate.update("""
                INSERT INTO hr_employee_source_binding(tenant_id,employee_code,source_system,
                    source_tenant_key,source_employee_id,source_employee_name)
                VALUES(?,?,'DINGHUOBAO','test-source','delete-source','删除测试员工')
                """, tenant, before.employeeCode());
        long accessVersion = organizations.identity(tenant, before.employeeCode()).orElseThrow().accessVersion();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteEmployee(tenant, id, before.revision() + 1, "admin"))
                .hasMessage("员工已修改，请刷新");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteEmployee(java.util.UUID.randomUUID().toString(), id, before.revision(), "admin"))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        jdbcTemplate.update("UPDATE hr_department SET leader_employee_code=? WHERE tenant_id=? AND id=?", before.employeeCode(), tenant, dept.id());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteEmployee(tenant, id, before.revision(), "admin"))
                .hasMessage("请先调整部门负责人或直属下级");
        jdbcTemplate.update("UPDATE hr_department SET leader_employee_code=NULL WHERE tenant_id=? AND id=?", tenant, dept.id());
        long subordinate = organizations.saveEmployee(tenant, null, employee("下级员工", dept.id(), "ACTIVE", 0), "admin");
        jdbcTemplate.update("UPDATE hr_employee SET leader_employee_code=? WHERE tenant_id=? AND id=?", before.employeeCode(), tenant, subordinate);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> organizations.deleteEmployee(tenant, id, before.revision(), "admin"))
                .hasMessage("请先调整部门负责人或直属下级");
        jdbcTemplate.update("UPDATE hr_employee SET leader_employee_code=NULL WHERE tenant_id=? AND id=?", tenant, subordinate);
        organizations.deleteEmployee(tenant, id, before.revision(), "admin");
        assertThat(employeeStore.employee(tenant, id)).isEmpty();
        assertThat(organizations.identity(tenant, before.employeeCode())).isEmpty();
        var deleted = jdbcTemplate.queryForMap("SELECT deleted,revision,access_version,updated_by FROM hr_employee WHERE tenant_id=? AND id=?", tenant, id);
        assertThat(((Number) deleted.get("deleted")).intValue()).isEqualTo(1);
        assertThat(((Number) deleted.get("revision")).intValue()).isEqualTo(before.revision() + 1);
        assertThat(((Number) deleted.get("access_version")).longValue()).isEqualTo(accessVersion + 1);
        assertThat(deleted.get("updated_by")).isEqualTo("admin");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND employee_code=? AND effective_to IS NOT NULL", Integer.class, tenant, before.employeeCode())).isPositive();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND employee_code=? AND effective_to IS NULL", Integer.class, tenant, before.employeeCode())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_organization_change WHERE tenant_id=? AND object_ref=? AND event_type='EMPLOYEE_DELETE'", Integer.class, tenant, before.employeeCode())).isEqualTo(1);
        assertThat(employeeStore.resolveExternalEmployees(tenant, "DINGHUOBAO", "test-source",
                java.util.List.of("delete-source"), java.util.List.of())).isEmpty();
        assertThat(employeeStore.employee(tenant, id)).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee_source_binding WHERE tenant_id=? AND employee_code=?", Integer.class, tenant, before.employeeCode())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM hr_employee WHERE tenant_id=?", Integer.class, tenant)).isEqualTo(2);
    }

    @Test
    void contextLoadsAndMigratesHrTables() {
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT COUNT(*) FROM information_schema.tables
                                 WHERE table_schema = DATABASE() AND table_name IN (
                                   'hr_employee', 'hr_position', 'hr_employee_source_binding'
                                 )
                                """,
                                Integer.class))
                .isEqualTo(3);
        assertThat(
                        jdbcTemplate.queryForList(
                                """
                                SELECT column_name FROM information_schema.columns
                                 WHERE table_schema = DATABASE() AND table_name = 'hr_employee'
                                """,
                                String.class))
                .contains(
                        "employee_code",
                        "employment_status",
                        "job_category",
                        "primary_position_code",
                        "region_name",
                        "city_name",
                        "source_system",
                        "source_document_no",
                        "source_payload_json");
    }


    @org.springframework.beans.factory.annotation.Autowired
    com.rigour.hr.infrastructure.persistence.mapper.HrEmployeeMapper employeeMapper;

    @Test
    void fieldworkJoinsLegacyEmployeeKeysToCityHistory() throws Exception {
        String tenant = java.util.UUID.randomUUID().toString();
        String otherTenant = java.util.UUID.randomUUID().toString();
        String code = "MIXED-COLLATION";
        var at = java.time.Instant.parse("2026-10-01T01:00:00Z");
        var time = java.time.LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC);
        try (var connection = java.sql.DriverManager.getConnection(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            // Mirror legacy DEV columns in a separate schema in the disposable test container.
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE fieldwork_legacy_fixture");
            }
            connection.setCatalog("fieldwork_legacy_fixture");
            var dataSource = new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true);
            var legacyJdbc = new JdbcTemplate(dataSource);
            legacyJdbc.execute("""
                    CREATE TABLE hr_employee (
                      tenant_id VARCHAR(64), employee_code VARCHAR(50), employee_name VARCHAR(100),
                      updated_time DATETIME(6), department_id BIGINT, department_name_snapshot VARCHAR(128)
                    ) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci
                    """);
            legacyJdbc.execute("""
                    CREATE TABLE hr_employee_assignment (
                      id BIGINT, tenant_id VARCHAR(64), employee_code VARCHAR(50), department_id BIGINT,
                      department_name_snapshot VARCHAR(128), effective_from DATETIME(6), effective_to DATETIME(6)
                    ) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci
                    """);
            legacyJdbc.execute("""
                    CREATE TABLE hr_employee_city_history (
                      tenant_id VARCHAR(64), employee_code VARCHAR(50), effective_at DATETIME(6),
                      city_name VARCHAR(80), PRIMARY KEY (tenant_id,employee_code,effective_at)
                    ) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci
                    """);
            legacyJdbc.update("INSERT INTO hr_employee (tenant_id,employee_code,employee_name) VALUES (?,?,?)",
                    tenant, code, "测试员工");
            legacyJdbc.update("INSERT INTO hr_employee_city_history VALUES (?,?,?,?),(?,?,?,?)",
                    tenant, code, time, "杭州", otherTenant, code, time.plusSeconds(1), "宁波");
            var query = new com.rigour.hr.infrastructure.persistence.repository.FieldworkOrganizationQuery(
                    new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(legacyJdbc));

            assertThat(query.find(tenant, at.plusSeconds(1), java.util.List.of(code))).singleElement()
                    .satisfies(organization -> assertThat(organization.city()).isEqualTo("杭州"));
            assertThat(query.find(otherTenant, at, java.util.List.of(code))).isEmpty();
        }
    }

    @org.junit.jupiter.api.Test
    void teamRosterUsesBusinessDatesAndTenantPositionNames() {
        var query = new com.rigour.hr.infrastructure.persistence.repository.FieldworkOrganizationQuery(
                new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbcTemplate));
        String tenant = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO hr_employee(tenant_id,employee_code,employee_name,employment_status,
                primary_position_name_snapshot,entry_date,leave_date)
                VALUES (?,'EXIT','甲','LEFT','业务员','2026-11-01','2026-11-15'),
                       (?,'NEW','乙','ACTIVE','业务员','2026-11-15',NULL),
                       (?,'MANAGER','丙','ACTIVE','城市总','2026-11-01',NULL)
                """,tenant,tenant,tenant);
        var before = java.time.Instant.parse("2026-11-14T15:59:59Z");
        var after = before.plusSeconds(1);
        assertThat(query.salesMembers(tenant,before,List.of("业务员")))
                .extracting(com.rigour.hr.api.v1.model.HrFieldworkOrganization.Member::code).containsExactly("EXIT");
        assertThat(query.salesMembers(tenant,after,List.of("业务员")))
                .extracting(com.rigour.hr.api.v1.model.HrFieldworkOrganization.Member::code).containsExactly("NEW");
        assertThat(query.salesMembers(tenant,after,List.of("城市总"))).hasSize(1);
        assertThat(query.salesMembers("other",after,List.of("业务员"))).isEmpty();
    }

    @org.junit.jupiter.api.Test
    void fieldworkKeepsCityAsOfTheWorkDayAndSeparatesTenants() {
        var query=new com.rigour.hr.infrastructure.persistence.repository.FieldworkOrganizationQuery(
                new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbcTemplate));
        String code="CITY-HISTORY",tenant=java.util.UUID.randomUUID().toString();
        var first=java.time.Instant.parse("2026-10-01T01:00:00Z");
        var second=first.plus(java.time.Duration.ofDays(15));
        jdbcTemplate.update("INSERT INTO hr_employee(tenant_id,employee_code,employee_name,employment_status) VALUES(?,?,'测试员工','ACTIVE')",tenant,code);
        employeeMapper.recordCity(tenant,code,java.time.LocalDateTime.ofInstant(first,java.time.ZoneOffset.UTC),"杭州");
        employeeMapper.recordCity(tenant,code,java.time.LocalDateTime.ofInstant(second,java.time.ZoneOffset.UTC),"宁波");
        org.assertj.core.api.Assertions.assertThat(query.find(tenant,first.minusSeconds(1),java.util.List.of(code)).getFirst().city()).isNull();
        org.assertj.core.api.Assertions.assertThat(query.find(tenant,first,java.util.List.of(code)).getFirst().city()).isEqualTo("杭州");
        org.assertj.core.api.Assertions.assertThat(query.find(tenant,second,java.util.List.of(code)).getFirst().city()).isEqualTo("宁波");
        org.assertj.core.api.Assertions.assertThat(query.find("another-tenant",second,java.util.List.of(code))).isEmpty();
        var firstUtc=java.time.LocalDateTime.ofInstant(first,java.time.ZoneOffset.UTC);
        var secondUtc=java.time.LocalDateTime.ofInstant(second,java.time.ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO hr_department(tenant_id,department_code,department_name) VALUES(?,'X','一组')",tenant);
        long department=jdbcTemplate.queryForObject("SELECT id FROM hr_department WHERE tenant_id=?",Long.class,tenant);
        jdbcTemplate.update("UPDATE hr_employee SET department_id=?, department_name_snapshot='一组',updated_time=? WHERE tenant_id=?",department,firstUtc,tenant);
        jdbcTemplate.update("INSERT INTO hr_department_parent_history(tenant_id,department_id,effective_at,parent_id,department_name) VALUES(?,?,?,?,?),(?,?,?,?,?),(?,?,?,?,?),(?,?,?,?,?)",
            tenant,department,firstUtc,9001L,"一组",tenant,9001L,firstUtc,null,"北区",tenant,9002L,firstUtc,null,"南区",tenant,department,secondUtc,9002L,"新一组");
        org.assertj.core.api.Assertions.assertThat(query.find(tenant,first,java.util.List.of(code)).getFirst().departmentAncestors()).containsEntry(9001L,"北区").doesNotContainKey(9002L);
        org.assertj.core.api.Assertions.assertThat(query.find(tenant,second,java.util.List.of(code)).getFirst().departmentAncestors()).containsEntry(9002L,"南区").doesNotContainKey(9001L);

        // Recreate a mixed legacy schema in the isolated MySQL database.
        jdbcTemplate.execute("ALTER TABLE hr_employee_city_history CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        try {
            assertThat(query.find(tenant,first,java.util.List.of(code)).getFirst().city()).isEqualTo("杭州");
            assertThat(query.find(tenant,second,java.util.List.of(code)).getFirst().city()).isEqualTo("宁波");
        } finally {
            jdbcTemplate.execute("ALTER TABLE hr_employee_city_history CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        }
    }

    @org.junit.jupiter.api.Test
    void crmDeparturesRequireTenantLeftAndEffectiveDate() {
        var tenant=java.util.UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO hr_employee(tenant_id,employee_code,employee_name,employment_status,leave_date,deleted)
                VALUES (?,'DONE','已离职','LEFT',UTC_TIMESTAMP()-INTERVAL 1 DAY,0),
                   (?,'STILL','在职','ACTIVE',UTC_TIMESTAMP()-INTERVAL 1 DAY,0),
                   (?,'LATER','未生效','LEFT',UTC_TIMESTAMP()+INTERVAL 1 DAY,0),
                   (?,'MISSING','无离职时间','LEFT',NULL,0),
                   (?,'REMOVED','删除','LEFT',UTC_TIMESTAMP()-INTERVAL 1 DAY,1)
                """,tenant,tenant,tenant,tenant,tenant);
        var ids=jdbcTemplate.queryForList("SELECT id FROM hr_employee WHERE tenant_id=? ORDER BY id",Long.class,tenant);
        var store=new com.rigour.hr.infrastructure.persistence.repository.JdbcHrOrganizationStore(jdbcTemplate,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbcTemplate.getDataSource()),null,null,null);
        org.assertj.core.api.Assertions.assertThat(store.departed(tenant,ids)).containsExactly(ids.getFirst());
        org.assertj.core.api.Assertions.assertThat(store.departed("other",ids)).isEmpty();
    }
}
