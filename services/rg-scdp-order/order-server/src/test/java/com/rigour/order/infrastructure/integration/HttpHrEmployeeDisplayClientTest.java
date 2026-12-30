package com.rigour.order.infrastructure.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.rigour.shared.context.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpHrEmployeeDisplayClientTest {
    @Test
    void onlyPostDepartureReceiptsUseTheLastUnambiguousAssignment() {
        var leave = java.time.Instant.parse("2026-11-10T00:00:00Z");
        var paid = leave.plusSeconds(864000);
        Map<String,Object> early = Map.of("id", 1, "departmentId", 10, "departmentName", "苏州",
                "effectiveFrom", "2026-01-01T00:00:00Z", "effectiveTo", "2026-10-01T00:00:00Z");
        Map<String,Object> last = Map.of("id", 2, "departmentId", 11, "departmentName", "杭州",
                "effectiveFrom", "2026-10-01T00:00:00Z", "effectiveTo", "2026-11-15T00:00:00Z");
        var rows = java.util.List.of(last, early);
        var after = HttpHrEmployeeDisplayClient.selectAssignment(rows, paid, leave);
        assertThat(after.departmentId()).isEqualTo(11);
        assertThat(after.beforeDeparture()).isTrue();
        assertThat(HttpHrEmployeeDisplayClient.selectAssignment(rows, paid, null)).isNull();
        assertThat(HttpHrEmployeeDisplayClient.selectAssignment(rows, java.time.Instant.parse("2026-09-01T00:00:00Z"), leave).departmentId()).isEqualTo(10);
        assertThat(HttpHrEmployeeDisplayClient.selectAssignment(rows, paid, paid)).isEqualTo(after);
        assertThat(HttpHrEmployeeDisplayClient.selectAssignment(java.util.List.of(last, last), paid, leave)).isNull();
        assertThat(HttpHrEmployeeDisplayClient.selectAssignment(java.util.List.of(), paid, leave)).isNull();
    }

    @Test
    void batchesHistoricalNamesWithoutDroppingFormerStaffOrTruncatingAfterFirstPage() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var tenant = UUID.randomUUID();
        var properties = new ContextTrustProperties();
        properties.setActiveKeyId("v1");
        properties.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        var client = new HttpHrEmployeeDisplayClient(builder,new TrustedContextSigner(properties),"https://hr.test");
        var caller = new CallerIdentity("SERVICE",UUID.randomUUID(),tenant,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of("hr:employee:identity-read"));
        for (var code : List.of("E000","E500")) {
            server.expect(requestTo("https://hr.test/internal/v1/hr/employee-identities/labels"))
                    .andExpect(method(org.springframework.http.HttpMethod.POST))
                    .andExpect(header(RequestHeaders.TENANT_ID,tenant.toString()))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString(code)))
                    .andRespond(withSuccess("""
                        {"code":"OK","data":[{"employeeCode":"%s","employeeName":"原业务员","employmentStatus":"LEFT"}]}
                        """.formatted(code),MediaType.APPLICATION_JSON));
        }
        var codes = new TreeSet<String>();
        for (int i=0;i<=500;i++) codes.add("E%03d".formatted(i));
        assertThat(client.historicalLabels(caller,codes)).extracting("employeeCode").containsExactly("E000","E500");
        server.verify();
    }

    @Test
    void selectsTheAssignmentEffectiveAtTheSaleIncludingTheTransferBoundary() {
        var builder=RestClient.builder();
        var server=MockRestServiceServer.bindTo(builder).build();
        var tenant=UUID.randomUUID();
        server.expect(requestTo("https://hr.test/api/v1/hr/employees?begin=0&step=2&employeeCode=ZS"))
                .andExpect(header(RequestHeaders.TENANT_ID,tenant.toString()))
                .andRespond(withSuccess("""
                        {"code":"OK","data":{"total":1,"begin":0,"step":2,"items":[{"id":7,"employeeCode":"ZS"}]}}
                        """,MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://hr.test/api/v1/hr/employees/7/assignments"))
                .andRespond(withSuccess("""
                        {"code":"OK","data":[
                          {"id":1,"departmentId":10,"departmentName":"苏州","effectiveFrom":"2026-01-01T00:00:00Z","effectiveTo":"2026-11-01T00:00:00Z"},
                          {"id":2,"departmentId":20,"departmentName":"无锡","effectiveFrom":"2026-11-01T00:00:00Z","effectiveTo":null}]}
                        """,MediaType.APPLICATION_JSON));
        var properties=new ContextTrustProperties();
        properties.setActiveKeyId("v1");
        properties.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        var client=new HttpHrEmployeeDisplayClient(builder,new TrustedContextSigner(properties),"https://hr.test");
        var caller=new CallerIdentity("SERVICE",UUID.randomUUID(),tenant,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of("hr:employee:read"));
        var assignment=client.assignmentAt(caller,"ZS",java.time.Instant.parse("2026-11-01T00:00:00Z"));
        assertThat(assignment.departmentId()).isEqualTo(20);
        assertThat(assignment.id()).isEqualTo(2);
        server.verify();
    }

    @Test
    void expandsDepartmentsUsingEmployeeReadEndpointAndTenantSignature() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        UUID tenant = UUID.randomUUID();
        server.expect(requestTo("https://hr.test/api/v1/hr/employee-departments"))
                .andExpect(header(RequestHeaders.TENANT_ID, tenant.toString()))
                .andExpect(header(RequestHeaders.PERMISSIONS, "hr:employee:read"))
                .andRespond(withSuccess("""
                        {"code":"OK","data":[{"id":1,"parentId":null},{"id":2,"parentId":1},
                        {"id":3,"parentId":2},{"id":4,"parentId":null}]}
                        """, MediaType.APPLICATION_JSON));
        var properties = new ContextTrustProperties();
        properties.setActiveKeyId("v1");
        properties.setKeysBase64(Map.of("v1", Base64.getEncoder().encodeToString(new byte[32])));
        var client = new HttpHrEmployeeDisplayClient(builder, new TrustedContextSigner(properties), "https://hr.test");
        var caller = new CallerIdentity("SERVICE", UUID.randomUUID(), tenant, null, null,
                UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("hr:employee:read"));
        assertThat(client.departmentIdsInScope(caller, 1L, true)).containsExactlyInAnyOrder(1L, 2L, 3L);
        assertThat(client.departmentIdsInScope(caller, 1L, false)).containsExactly(1L);
        server.verify();
    }
    @Test
    void readsAllDepartmentMembersWithExistingEmployeePermission() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var tenant = UUID.randomUUID();
        for (int begin : List.of(0, 200)) {
            server.expect(requestTo("https://hr.test/api/v1/hr/employees?begin=" + begin + "&step=200&departmentId=7&includeSubDepartments=true"))
                    .andExpect(header(RequestHeaders.TENANT_ID, tenant.toString()))
                    .andExpect(header(RequestHeaders.PERMISSIONS, "hr:employee:read"))
                    .andRespond(withSuccess("{\"code\":\"OK\",\"data\":{\"total\":201,\"begin\":" + begin + ",\"step\":200,\"items\":[{\"employeeCode\":\"E" + begin + "\"}]}}", MediaType.APPLICATION_JSON));
        }
        var properties = new ContextTrustProperties();
        properties.setActiveKeyId("v1");
        properties.setKeysBase64(Map.of("v1", Base64.getEncoder().encodeToString(new byte[32])));
        var client = new HttpHrEmployeeDisplayClient(builder, new TrustedContextSigner(properties), "https://hr.test");
        var caller = new CallerIdentity("SERVICE", UUID.randomUUID(), tenant, null, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("hr:employee:read"));
        assertThat(client.departmentEmployeeCodes(caller, 7L, true)).containsExactlyInAnyOrder("E0", "E200");
        server.verify();
    }

}
