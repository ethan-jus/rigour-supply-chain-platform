package com.rigour.merchant.infrastructure.integration;

import com.rigour.shared.context.*;
import com.rigour.merchant.application.service.CrmMasterDataSyncService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class HttpHrEmployeeDirectoryClientTest {
    @Test
    void defaultCityOwnerUsesUniqueDepartmentLeaderAndSignedIdentityPermission() {
        var builder=RestClient.builder(); var server=MockRestServiceServer.bindTo(builder).build();
        var trust=new ContextTrustProperties();
        trust.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        var client=new HttpHrEmployeeDirectoryClient(builder,new TrustedContextSigner(trust),"https://hr.test");
        server.expect(requestTo("https://hr.test/api/v1/hr/departments"))
                .andRespond(withSuccess("""
                {"code":"OK","data":[{"id":22,"departmentName":"沈阳市","statusCode":"ACTIVE","sortOrder":0,"revision":1,"leaderEmployeeCode":"E1"},
                 {"id":23,"departmentName":"重复市","statusCode":"ACTIVE","sortOrder":0,"revision":1,"leaderEmployeeCode":"E2"},
                 {"id":24,"departmentName":"重复市","statusCode":"ACTIVE","sortOrder":0,"revision":1,"leaderEmployeeCode":"E3"}]}
                """,MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://hr.test/api/v1/hr/employee-identities/E1"))
                .andExpect(request -> assertThat(request.getHeaders().getFirst(RequestHeaders.PERMISSIONS)).contains("hr:employee:identity-read"))
                .andRespond(withSuccess("""
                {"code":"OK","data":{"employeeCode":"E1","employeeName":"城市负责人","positionName":"见习城市总",
                 "departmentId":22,"departmentName":"沈阳市","departmentAncestorIds":[22],"employeeRevision":1,"organizationVersion":1,"accessVersion":1,"usable":true}}
                """,MediaType.APPLICATION_JSON));
        var result=client.cityManagers(CrmMasterDataSyncService.tenantServiceCaller(UUID.randomUUID()),List.of("沈阳","重复市","不存在市"));
        assertThat(result).containsOnlyKeys("沈阳");
        assertThat(result.get("沈阳").employeeCode()).isEqualTo("E1");
        assertThat(result.get("沈阳").departmentId()).isEqualTo(22L);
        server.verify();
    }
}
