package com.rigour.merchant.infrastructure.integration;

import com.rigour.hr.api.v1.model.ExternalEmployeeResolveCommand;
import com.rigour.hr.api.v1.model.ExternalEmployeeResolvedView;
import com.rigour.merchant.application.port.out.HrEmployeeDirectoryClient;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.RequestHeaders;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/** CRM 到 HR 员工主档内部解析接口的 HTTP 客户端。 */
public final class HttpHrEmployeeDirectoryClient implements HrEmployeeDirectoryClient {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final URI baseUri;

    public HttpHrEmployeeDirectoryClient(RestClient.Builder builder,
                                         TrustedContextSigner signer,
                                         String hrBaseUrl) {
        this.client = Objects.requireNonNull(builder, "RestClient.Builder不能为空").build();
        this.signer = Objects.requireNonNull(signer, "TrustedContextSigner不能为空");
        this.baseUri = baseUri(hrBaseUrl);
    }

    @Override
    public List<ResolvedEmployee> resolveDinghuobaoEmployees(CallerIdentity caller,
                                                             String sourceTenantKey,
                                                             List<String> sourceStaffIds) {
        if (sourceStaffIds == null || sourceStaffIds.isEmpty()) return List.of();
        URI uri = UriComponentsBuilder.fromUri(baseUri)
                .path("/internal/v1/hr/employees/source-resolve")
                .build()
                .encode()
                .toUri();
        ApiResponse<List<ExternalEmployeeResolvedView>> response = client.post().uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> SignedIntegrationRequest.signedHeaders(signer, "POST", uri, caller)
                        .forEach(headers::set))
                .header(RequestHeaders.REQUEST_ID, SignedIntegrationRequest.requestId())
                .body(new ExternalEmployeeResolveCommand("DINGHUOBAO", sourceTenantKey,
                        sourceStaffIds, List.of()))
                .retrieve()
                .body(new ParameterizedTypeReference<>() { });
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("HR员工解析返回空响应");
        }
        return response.data().stream()
                .map(item -> new ResolvedEmployee(item.sourceTenantKey(), item.sourceEmployeeId(),
                        item.employeeCode(), item.employeeName(), item.employmentStatus()))
                .toList();
    }

    @Override
    public java.util.Map<String, CityManager> cityManagers(CallerIdentity caller, List<String> cities) {
        if (cities.isEmpty()) return java.util.Map.of();
        var departments = get(caller, "/api/v1/hr/departments",
                new ParameterizedTypeReference<List<com.rigour.hr.api.v1.model.HrDepartmentView>>() {});
        var result = new java.util.LinkedHashMap<String, CityManager>();
        for (String city : cities.stream().distinct().toList()) {
            var matches = departments.stream().filter(d -> "ACTIVE".equals(d.statusCode())
                    && cityKey(city).equals(cityKey(d.departmentName()))).toList();
            if (matches.size() != 1 || matches.getFirst().leaderEmployeeCode() == null) continue;
            var department = matches.getFirst();
            var owner = get(caller, "/api/v1/hr/employee-identities/" + department.leaderEmployeeCode(),
                    new ParameterizedTypeReference<com.rigour.hr.api.v1.model.HrEmployeeIdentityView>() {});
            if (!owner.usable() || !("城市总".equals(owner.positionName()) || "见习城市总".equals(owner.positionName()))
                    || !department.leaderEmployeeCode().equals(owner.employeeCode())) continue;
            result.put(city, new CityManager(owner.employeeCode(), owner.employeeName(), department.id(), department.departmentName()));
        }
        return result;
    }

    private static String cityKey(String value) {
        return value == null ? "" : value.strip().replaceFirst("市$", "");
    }

    private <T> T get(CallerIdentity caller, String path, ParameterizedTypeReference<T> type) {
        URI uri = UriComponentsBuilder.fromUri(baseUri).path(path).build().encode().toUri();
        ApiResponse<T> response = client.get().uri(uri).accept(MediaType.APPLICATION_JSON)
                .headers(headers -> SignedIntegrationRequest.signedHeaders(signer, "GET", uri, caller).forEach(headers::set))
                .header(RequestHeaders.REQUEST_ID, SignedIntegrationRequest.requestId()).retrieve()
                .body(ParameterizedTypeReference.forType(org.springframework.core.ResolvableType.forClassWithGenerics(
                        ApiResponse.class, org.springframework.core.ResolvableType.forType(type.getType())).getType()));
        // The nested generic must retain T for record deserialization.
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("HR城市负责人核验返回空响应");
        return response.data();
    }

    private static URI baseUri(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("HR地址不能为空");
        URI uri = URI.create(value.strip().replaceAll("/+$", "") + "/");
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("HR地址必须使用http或https");
        }
        return uri;
    }
}
