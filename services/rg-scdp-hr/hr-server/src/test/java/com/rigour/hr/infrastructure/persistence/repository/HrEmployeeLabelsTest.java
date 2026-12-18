package com.rigour.hr.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;

import com.rigour.hr.api.v1.model.HrEmployeeLabel;
import com.rigour.hr.application.service.HrOrganizationService;
import com.rigour.shared.context.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

class HrEmployeeLabelsTest {
    @Test void returnsFormerStaffOnlyForRequestedTenantAndCodesToServices() throws Exception {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var ds = new DriverManagerDataSource("jdbc:h2:mem:hr_labels;MODE=MySQL", "sa", "");
        try (var connection = ds.getConnection()) {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE hr_employee(tenant_id VARCHAR,employee_code VARCHAR,employee_name VARCHAR,employment_status VARCHAR,deleted INT)");
            jdbc.update("INSERT INTO hr_employee VALUES(?, 'A','离职员工','LEFT',0),(?,'B','其他人','ACTIVE',0),(?,'D','已删除','LEFT',1),('other','A','其他租户','LEFT',0)",
                    tenant.toString(), tenant.toString(), tenant.toString());
            var store = new JdbcHrOrganizationStore(jdbc, new DataSourceTransactionManager(ds), null, null, null);
            var service = new HrOrganizationService(store, null, null);
            TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(), 1,1,1,Set.of(),Set.of("hr:employee:read")));
            assertThatThrownBy(() -> service.employeeLabels(List.of("A"))).isInstanceOf(AuthorizationDeniedException.class);
            TestAuthorizationContext.set(new CallerIdentity("SERVICE", user, tenant, null, null, UUID.randomUUID(), 0,0,0,Set.of(),Set.of("hr:employee:identity-read")));
            assertThat(service.employeeLabels(List.of("A", "A", "D", "missing")))
                    .containsExactly(new HrEmployeeLabel("A", "离职员工", "LEFT"));
        } finally {
            TestAuthorizationContext.clear();
        }
    }
}
