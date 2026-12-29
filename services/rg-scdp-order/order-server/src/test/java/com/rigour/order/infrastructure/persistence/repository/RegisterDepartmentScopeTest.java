package com.rigour.order.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.order.application.port.out.HrEmployeeDisplayClient;
import com.rigour.order.application.port.out.HrEmployeeDisplayClient.DepartmentDisplay;
import com.rigour.order.application.service.sales.RegisterDepartments;
import com.rigour.order.application.service.sales.RegisterPage;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.*;
import com.rigour.tenant.iam.client.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RegisterDepartmentScopeTest {
    @Test
    void paymentsRequireEvidenceAndExportCannotBorrowWiderReadScope() {
        String read = "order:register-payments:read", export = "order:payment:export";
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var caller = new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),
                1,1,1,Set.of(),Set.of(read,export));
        var all = new Limit("ALL",List.of());
        var root = new Clause(UUID.randomUUID(),"ORDER","DEPARTMENT",
                new Limit("SPECIFIED",List.of("43","12")),all,all,true);
        var city = new Clause(UUID.randomUUID(),"ORDER","DEPARTMENT",
                new Limit("SPECIFIED",List.of("12")),all,all,false);
        SupplyAuthorizationClient client = (actor,action) -> new SupplyAuthorizationView("ACTIVE",
                tenant,user,"manager",1,1,1,1,caller.permissions(),action,true,
                List.of(export.equals(action) ? city : root),all,all);
        var hr = mock(HrEmployeeDisplayClient.class);
        when(hr.departments(any())).thenReturn(List.of(
                new DepartmentDisplay(43L,null,"西安战区","ACTIVE"),
                new DepartmentDisplay(12L,43L,"西安市","ACTIVE"),
                new DepartmentDisplay(41L,43L,"乌鲁木齐市","ACTIVE"),
                new DepartmentDisplay(50L,41L,"销售一组","ACTIVE"),
                new DepartmentDisplay(51L,43L,"停用组","DISABLED"),
                new DepartmentDisplay(60L,null,"重庆市","ACTIVE")));
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:register_dept;MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE payments(payment_owner_department_id BIGINT,payment_owner_evidence VARCHAR)");
        jdbc.execute("INSERT INTO payments VALUES(12,'Y'),(41,'Y'),(50,'Y'),(51,'Y'),(60,'Y'),(12,NULL)");
        var scope = new OrderDataScope(client,jdbc,new RegisterDepartments(hr));
        TestAuthorizationContext.set(caller);
        try (var context = SupplyAuthorizationContext.open(client, caller, client.authorization(caller,read))) {
            assertThat(visible(jdbc,scope)).containsExactlyInAnyOrder(12L,41L,50L);
            assertThat(RegisterPage.duringExport(export, () -> visible(jdbc,scope))).containsExactly(12L);
            assertThat(visible(jdbc,scope)).containsExactlyInAnyOrder(12L,41L,50L);
            assertThat(scope.registerDepartmentIds(RegisterPage.PAYMENTS)).containsExactlyInAnyOrder(43L,12L,41L,50L);
            verify(hr,times(1)).departments(any());
        } finally {
            TestAuthorizationContext.clear();
        }
    }

    @Test
    void unassignedCancelledReceiptsCannotBeExportedWithOnlyDepartmentExportPermission() {
        String read = "order:register-payments:read", export = "order:payment:export";
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var caller = new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),
                1,1,1,Set.of(),Set.of(read,export));
        var all = new Limit("ALL",List.of());
        var full = new Clause(UUID.randomUUID(),"ORDER","ALL",all,all,all,false);
        var city = new Clause(UUID.randomUUID(),"ORDER","DEPARTMENT",
                new Limit("SPECIFIED",List.of("12")),all,all,false);
        SupplyAuthorizationClient client = (actor,action) -> new SupplyAuthorizationView("ACTIVE",
                tenant,user,"manager",1,1,1,1,caller.permissions(),action,true,
                List.of(export.equals(action) ? city : full),all,all);
        var scopes = new OrderDataScope(client,null);
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
        var criteria = new com.rigour.order.application.port.out.OrderRegisterStore.PaymentCriteria(
                null,null,null,null,null,null,null,null,null,null,null,null,
                "CANCELLED",null,null,null,null,null,null,null,null,null,Map.of(), null, null, null);
        var page = new com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPage<
                com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPaymentView>(
                        0,0,20,List.of(),Map.of(),null);
        TestAuthorizationContext.set(caller);
        try (var context = SupplyAuthorizationContext.open(client,caller,client.authorization(caller,read))) {
            RegisterPage.duringExport(export, () -> CancelledSourceReceiptQuery.merge(
                    jdbc,scopes,tenant.toString(),0,20,criteria,page));
            verify(jdbc).queryForObject(contains("s.department_id=?"),eq(Long.class),
                    eq(tenant.toString()),eq(tenant.toString()),eq("12"));
        } finally {
            TestAuthorizationContext.clear();
        }
    }

    private List<Long> visible(JdbcTemplate jdbc, OrderDataScope scopes) {
        var p = scopes.registerPredicate(RegisterPage.PAYMENTS);
        return jdbc.queryForList("SELECT payment_owner_department_id FROM payments p WHERE " + p.sql(),
                Long.class,p.args().toArray());
    }
}
