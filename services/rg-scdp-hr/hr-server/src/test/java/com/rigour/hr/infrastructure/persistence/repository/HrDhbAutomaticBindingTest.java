package com.rigour.hr.infrastructure.persistence.repository;

import com.rigour.hr.api.v1.model.DhbEmployeeBindingBatch;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class HrDhbAutomaticBindingTest {
    private final HrDataScope scopes = mock(HrDataScope.class);
    private final UUID connector = UUID.randomUUID();
    private JdbcTemplate jdbc;
    private JdbcHrDhbBindingReviewStore store;
    @BeforeEach void setup() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", ""));
        jdbc.execute("CREATE TABLE hr_employee(id BIGINT AUTO_INCREMENT PRIMARY KEY,tenant_id VARCHAR,employee_code VARCHAR,employee_name VARCHAR,mobile VARCHAR,department_name_snapshot VARCHAR,employment_status VARCHAR,deleted INT)");
        jdbc.execute("CREATE TABLE hr_employee_source_binding(id BIGINT AUTO_INCREMENT PRIMARY KEY,tenant_id VARCHAR,employee_code VARCHAR,connector_id BINARY(16),source_system VARCHAR,source_tenant_key VARCHAR,source_employee_id VARCHAR,source_account_name VARCHAR,source_employee_name VARCHAR,source_mobile VARCHAR,source_payload_hash VARCHAR,source_payload_json VARCHAR,review_required INT,review_version BIGINT,created_by VARCHAR,updated_by VARCHAR,created_time TIMESTAMP,updated_time TIMESTAMP,deleted INT,UNIQUE(tenant_id,source_system,source_tenant_key,source_employee_id))");
        jdbc.execute("CREATE TABLE hr_dhb_binding_review_audit(tenant_id VARCHAR,binding_id BIGINT,before_employee_code VARCHAR,after_employee_code VARCHAR,source_employee_name VARCHAR,source_mobile VARCHAR,source_account_name VARCHAR,review_reason VARCHAR,actor_id VARCHAR,reviewed_at TIMESTAMP,review_version BIGINT,UNIQUE(tenant_id,binding_id,review_version))");
        var resource=new org.springframework.core.io.ClassPathResource("db/migration/V33__dhb_unmatched_staff.sql");
        jdbc.execute(resource.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).split(" ENGINE=")[0]);
        store = new JdbcHrDhbBindingReviewStore(jdbc, scopes);
        ReflectionTestUtils.setField(store,"organization",mock(JdbcHrOrganizationStore.class));
        employee("T", "E1", "王朋", "13800000001", "合肥市", "ACTIVE", 0);
    }
    private void employee(String tenant,String code,String name,String phone,String department,String status,int deleted) {
        jdbc.update("INSERT INTO hr_employee VALUES(DEFAULT,?,?,?,?,?,?,?)",tenant,code,name,phone,department,status,deleted);
    }
    private DhbEmployeeBindingBatch.Identity source(String id,String name,String phone,String department) {
        return new DhbEmployeeBindingBatch.Identity(id,"account"+id,name,phone,department,"{\"staff_id\":\""+id+"\"}");
    }
    private List<DhbEmployeeBindingBatch.Outcome> run(DhbEmployeeBindingBatch.Identity... rows) {
        return store.reconcile("T",new DhbEmployeeBindingBatch(connector,List.of(rows)),"test");
    }
    @Test void linksUniqueIdentityOnceWithAuditWithoutChangingEmployee() {
        var before=jdbc.queryForList("SELECT * FROM hr_employee");
        var s=source("12","王朋","+86 13800000001","合肥市");
        assertThat(run(s)).singleElement().satisfies(o -> {assertThat(o.status()).isEqualTo("LINKED");assertThat(o.employeeCode()).isEqualTo("E1");});
        assertThat(run(s)).singleElement().satisfies(o -> assertThat(o.status()).isEqualTo("PRESERVED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_dhb_binding_review_audit",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT * FROM hr_employee")).isEqualTo(before);
    }
    @Test void sameNameWrongPhoneOrDepartmentCannotBind() {
        assertThat(run(source("12","王朋","13800000002","合肥市"),source("13","王朋","13800000001","无锡市")))
                .allSatisfy(o -> assertThat(o.status()).isEqualTo("UNMATCHED"));
        assertThat(run(source("12","另一人","13800000001","合肥市"))).allSatisfy(o -> assertThat(o.status()).isEqualTo("UNMATCHED"));
    }
    @Test void duplicateSourcePhoneOrHrPhoneRequiresReview() {
        assertThat(run(source("12","王朋","13800000001","合肥市"),source("13","王朋","13800000001","合肥市")))
                .allSatisfy(o -> assertThat(o.status()).isEqualTo("UNMATCHED"));
        employee("T","E2","王朋","13800000001","合肥市","ACTIVE",0);
        assertThat(run(source("12","王朋","13800000001","合肥市"))).allSatisfy(o -> assertThat(o.status()).isEqualTo("UNMATCHED"));
    }
    @Test void leftOrDeletedEmployeeCannotBindAndOtherTenantDoesNotMatch() {
        jdbc.update("UPDATE hr_employee SET employment_status='LEFT'");
        assertThat(run(source("12","王朋","13800000001","合肥市"))).allSatisfy(o -> assertThat(o.status()).isEqualTo("LEFT"));
        jdbc.update("UPDATE hr_employee SET employment_status='ACTIVE',deleted=1");
        employee("OTHER","E2","王朋","13800000001","合肥市","ACTIVE",0);
        assertThat(run(source("12","王朋","13800000001","合肥市"))).allSatisfy(o -> assertThat(o.status()).isEqualTo("UNMATCHED"));
    }
    @Test void existingManualReviewAndRemovedBindingAreNeverOverwritten() {
        var s=source("12","王朋","13800000001","合肥市");run(s);
        jdbc.update("UPDATE hr_employee_source_binding SET review_required=1,deleted=1,employee_code='MANUAL'");
        var before=jdbc.queryForList("SELECT * FROM hr_employee_source_binding");
        run(s);
        assertThat(jdbc.queryForList("SELECT * FROM hr_employee_source_binding")).usingRecursiveComparison().isEqualTo(before);
        assertThat(run(source("13","王朋","13800000001","合肥市"))).singleElement()
                .satisfies(o -> assertThat(o.status()).isEqualTo("LINKED"));
    }
    @Test void employeeWithAnotherAccountIsNotAutomaticallyRebound() {
        run(source("12","王朋","13800000001","合肥市"));
        assertThat(run(source("13","王朋","13800000001","合肥市"))).singleElement()
                .satisfies(o -> assertThat(o.status()).isEqualTo("UNMATCHED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_employee_source_binding",Long.class)).isEqualTo(1);
    }

    @Test void manualBindingAndIgnoreAreScopedAndIdempotent() {
        var a=source("12","王朋","13800000002","合肥市");
        var b=source("13","外部人员","13800000003","其他");
        run(a,b);run(a,b);
        assertThat(store.unmatched("T")).isEmpty();
        org.mockito.Mockito.when(scopes.fullEmployeeDirectory(org.mockito.Mockito.anyString())).thenReturn(true);
        var list=store.unmatched("T");
        assertThat(list).hasSize(2);
        assertThat(store.unmatched("OTHER")).isEmpty();
        var link=new com.rigour.hr.application.port.out.HrDhbBindingReviewStore.Decision(1L,false,"核实本人");
        var skip=new com.rigour.hr.application.port.out.HrDhbBindingReviewStore.Decision(null,true,"公共账号");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->store.decide("OTHER",list.getFirst().id(),link,"admin"));
        store.decide("T",list.getFirst().id(),link,"admin");
        store.decide("T",list.getLast().id(),skip,"admin");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->store.decide("T",list.getFirst().id(),link,"admin"));
        assertThat(run(a,b)).extracting(x->x.status()).containsExactly("PRESERVED","IGNORED");
        assertThat(store.unmatched("T")).isEmpty();
        run(a,source("13","新姓名","13800000003","其他"));
        assertThat(store.unmatched("T")).hasSize(1);
    }
    @Test void knownDepartmentAliasStillRequiresIdentityMatch() {
        jdbc.update("UPDATE hr_employee SET department_name_snapshot='KA销售部'");
        assertThat(run(source("12","王朋","13800000001","大客户部")).getFirst().status()).isEqualTo("LINKED");
    }
}
