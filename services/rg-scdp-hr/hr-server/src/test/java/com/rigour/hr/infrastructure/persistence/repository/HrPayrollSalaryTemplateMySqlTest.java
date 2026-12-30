package com.rigour.hr.infrastructure.persistence.repository;

import com.rigour.hr.api.v1.model.PayrollProrationPolicy;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.ApplyResult;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.SaveCommand;
import com.rigour.hr.api.v1.model.PayrollSchemeBaseSalary;
import com.rigour.hr.application.port.out.HrPayrollSalaryTemplateStore.Application;
import com.rigour.shared.core.exception.BusinessException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class HrPayrollSalaryTemplateMySqlTest {
    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4").withDatabaseName("hr_salary_template");

    private static final long DEPARTMENT = 35;
    private static final String ACTOR = "salary-admin";
    private static final String DIGEST = "a".repeat(64);
    private static JdbcTemplate jdbc;
    private static JdbcHrPayrollSalaryTemplateStore store;
    private static TransactionTemplate transaction;

    @BeforeAll
    static void migrateExistingHrSchema() {
        var dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var current = Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration").target("31").load();
        current.migrate();
        jdbc = new JdbcTemplate(dataSource);

        String tenant = "migration-sentinel";
        jdbc.update("""
                INSERT INTO hr_employee(tenant_id,employee_code,employee_name,employment_status)
                VALUES(?,'SENTINEL','历史员工','ACTIVE')
                """, tenant);
        jdbc.update("""
                INSERT INTO hr_payroll(id,tenant_id,employee_code,employee_name,payroll_month,
                    status_code,revision,calculation_json,created_by,updated_by)
                VALUES(?,?,'SENTINEL','历史员工','2026-10','CONFIRMED',3,JSON_OBJECT('fixture',true),?,?)
                """, UUID.randomUUID().toString(), tenant, ACTOR, ACTOR);
        var upgraded = Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration", "classpath:db/bootstrap").load();

        // 校验 V31 升级时确实执行薪资模板迁移，同时覆盖后续迁移对已确认工资的保护。
        var pending = upgraded.info().pending();
        assertThat(pending[0].getVersion().getVersion()).isEqualTo("32");
        assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(pending.length);
        assertThat(upgraded.info().pending()).isEmpty();
        upgraded.validate();
        assertThat(jdbc.queryForObject("""
                SELECT employee_name FROM hr_employee WHERE tenant_id=? AND employee_code='SENTINEL'
                """, String.class, tenant)).isEqualTo("历史员工");
        assertThat(jdbc.queryForObject("""
                SELECT CONCAT(status_code,':',revision,':',calculation_json->>'$.fixture')
                  FROM hr_payroll WHERE tenant_id=? AND employee_code='SENTINEL' AND payroll_month='2026-10'
                """, String.class, tenant)).isEqualTo("CONFIRMED:3:true");

        store = new JdbcHrPayrollSalaryTemplateStore(jdbc, JsonMapper.builder().build());
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    void createsIndependentImmutableVersionsAndListsTheCurrentVersionForOneDepartmentAndTenant() {
        String tenant = UUID.randomUUID().toString();
        String otherTenant = UUID.randomUUID().toString();
        var first = store.save(tenant, template(DEPARTMENT, "销售通用", "SALES", "6500", null), ACTOR);
        var latest = store.save(
                tenant, template(DEPARTMENT, "销售通用新版", "SALES", "7200", first.id()), ACTOR);
        store.save(tenant, template(DEPARTMENT + 1, "其他部门", "SALES", "8500", null), ACTOR);
        var independentlyOwned =
                store.save(otherTenant, template(DEPARTMENT, "销售通用新版", "SALES", "8400", null), ACTOR);
        var manager =
                store.save(tenant, template(DEPARTMENT, "销售通用新版", "CITY_MANAGER", "8600", null), ACTOR);

        assertThat(first.version()).isEqualTo(1);
        assertThat(latest.version()).isEqualTo(2);
        assertThat(store.list(tenant, DEPARTMENT)).containsExactly(manager, latest);
        assertThat(store.list(otherTenant, DEPARTMENT)).containsExactly(independentlyOwned);
        assertThat(store.find(otherTenant, latest.id())).isEmpty();
        assertThat(store.find(tenant, first.id())).contains(first);
        assertThat(store.find(tenant, latest.id())).contains(latest);

        assertThatThrownBy(() -> store.save(
                tenant, template(DEPARTMENT, "旧版覆盖", "SALES", "9000", first.id()), ACTOR))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("版本已变更");
        assertThatThrownBy(() -> store.save(
                tenant, template(DEPARTMENT + 1, "跨部门覆盖", "SALES", "9000", latest.id()), ACTOR))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("保留模板的部门和人员身份");
        assertThatThrownBy(() -> store.save(
                tenant, template(DEPARTMENT, "换身份覆盖", "CITY_MANAGER", "9000", latest.id()), ACTOR))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("保留模板的部门和人员身份");
        assertThatThrownBy(() -> store.save(
                tenant, template(DEPARTMENT, latest.name(), "SALES", "9000", null), ACTOR))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已存在同名薪资模板");
    }

    @Test
    void applicationReceiptKeepsImmutableVersionTenantAndBatchIdentityAndCanRollBack() {
        String tenant = UUID.randomUUID().toString();
        String otherTenant = UUID.randomUUID().toString();
        var first = store.save(tenant, template(DEPARTMENT, "销售新员工", "SALES", "6500", null), ACTOR);
        store.save(tenant, template(DEPARTMENT, first.name(), "SALES", "6800", first.id()), ACTOR);
        var result = new ApplyResult(2, 1);

        transaction.executeWithoutResult(status -> {
            store.saveApplication(tenant, "application", first.id(), "2026-12", DIGEST, result, ACTOR);
            assertThat(store.findApplication(tenant, "application"))
                    .contains(new Application(DIGEST, result));
            status.setRollbackOnly();
        });
        assertThat(store.findApplication(tenant, "application")).isEmpty();

        store.saveApplication(tenant, "application", first.id(), "2026-12", DIGEST, result, ACTOR);
        assertThat(store.findApplication(tenant, "application")).contains(new Application(DIGEST, result));
        assertThat(store.findApplication(otherTenant, "application")).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT template_version_id FROM hr_payroll_salary_template_application
                 WHERE tenant_id=? AND request_id='application'
                """, String.class, tenant)).isEqualTo(first.id());
        assertThatThrownBy(() -> store.saveApplication(
                tenant, "application", first.id(), "2026-12", DIGEST, result, ACTOR))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> store.saveApplication(
                otherTenant, "invalid", first.id(), "2026-12", DIGEST, result, ACTOR))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void storesAllowanceInTemplateVersionsAndReadsOldJsonWithoutAnAllowance() {
        String tenant = UUID.randomUUID().toString();
        var old = store.save(tenant, template(DEPARTMENT, "销售模板", "SALES", "6500", null), ACTOR);
        jdbc.update("""
                UPDATE hr_payroll_salary_template_version
                   SET salary_json=JSON_REMOVE(salary_json,'$.allowanceVersionId')
                 WHERE tenant_id=? AND id=?
                """, tenant, old.id());
        assertThat(store.find(tenant, old.id()).orElseThrow().allowanceVersionId()).isNull();

        String allowanceId = UUID.randomUUID().toString();
        var linked = store.save(tenant, new SaveCommand(DEPARTMENT, old.name(), old.role(), old.baseSalary(),
                old.performanceBase(), old.proration(), old.id(), allowanceId), ACTOR);
        assertThat(store.list(tenant, DEPARTMENT)).containsExactly(linked);
        assertThat(store.find(tenant, linked.id()).orElseThrow().allowanceVersionId()).isEqualTo(allowanceId);
        assertThat(store.find(tenant, old.id()).orElseThrow().allowanceVersionId()).isNull();
    }

    private static SaveCommand template(
            long department, String name, String role, String amount, String previousId) {
        var base = new PayrollSchemeBaseSalary("FIXED", new BigDecimal(amount), List.of(), null);
        return new SaveCommand(department, name, role, base, new BigDecimal("3000"),
                new PayrollProrationPolicy("WORKING_DAYS", "WORKING_DAYS", "WORKING_DAYS"), previousId);
    }
}
