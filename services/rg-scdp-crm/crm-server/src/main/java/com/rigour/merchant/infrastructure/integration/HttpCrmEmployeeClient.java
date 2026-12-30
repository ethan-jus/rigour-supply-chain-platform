package com.rigour.merchant.infrastructure.integration;

import com.rigour.hr.api.v1.model.HrEmployeeIdentityView;
import com.rigour.merchant.application.port.out.CrmEmployeeClient;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** HR 身份只读调用，签名权限限定为身份核验。 */
@Component
public final class HttpCrmEmployeeClient implements CrmEmployeeClient {
    private static final long DEPARTMENT_CACHE_TTL_MS = 60_000L;
    private record CachedDepartments(long expiresAt, List<Department> items) {}

    private final RestClient client;
    private final TrustedContextSigner signer;
    private final URI base;
    private final ConcurrentHashMap<String, CachedDepartments> departmentCache = new ConcurrentHashMap<>();

    public HttpCrmEmployeeClient(
            TrustedContextSigner signer,
            @Value(
                            "${rigour.hr.base-url:${rigour.crm.hr-base-url:${HR_PAYROLL_BASE_URL:http://rigour-hr-payroll-service}}}")
                    String base,
            RestClient.Builder restClientBuilder) {
        this.signer = signer;
        this.base = URI.create(base.replaceAll("/+$", ""));
        var factory =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        client = restClientBuilder.requestFactory(factory).build();
    }

    @Override
    public Map<String,String> names(String tenant,List<String> codes) {
        var uri=URI.create(base+"/api/v1/hr/employee-identities/resolve");
        var names=new HashMap<String,String>();
        for(int start=0;start<codes.size();start+=100) {
            var result=client.post().uri(uri).headers(h->headers(tenant,uri,"POST").forEach(h::set))
                    .body(codes.subList(start,Math.min(start+100,codes.size()))).retrieve()
                    .body(new ParameterizedTypeReference<ApiResponse<List<HrEmployeeIdentityView>>>() {});
            if(result==null || !"OK".equals(result.code()) || result.data()==null)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"负责人姓名暂时无法查询");
            for(var employee:result.data()) names.put(employee.employeeCode(),employee.employeeName());
        }
        return names;
    }

    @Override
    public Owner owner(String tenant, String code) {
        URI uri =
                UriComponentsBuilder.fromUri(base)
                        .path("/api/v1/hr/employee-identities/{code}")
                        .buildAndExpand(code)
                        .encode()
                        .toUri();
        Map<String, String> h = headers(tenant, uri);
        try {
            ApiResponse<HrEmployeeIdentityView> result =
                    client.get()
                            .uri(uri)
                            .headers(headers -> h.forEach(headers::set))
                            .retrieve()
                            .body(new ParameterizedTypeReference<>() {});
            if (result == null
                    || !"OK".equals(result.code())
                    || result.data() == null
                    || !code.equals(result.data().employeeCode()))
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "客户主责员工暂时无法核验");
            var e = result.data();
            return new Owner(
                    e.employeeCode(),
                    e.employeeName(),
                    e.usable(),
                    e.unavailableReason(),
                    e.employeeRevision(),
                    e.departmentId(),
                    e.departmentName(),
                    e.departmentAncestorIds(),
                    e.organizationVersion(),
                    e.accessVersion());
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "HR 员工核验暂不可用", e);
        }
    }

    @Override
    public List<Owner> search(String tenant, String keyword) {
        URI uri =
                UriComponentsBuilder.fromUri(base)
                        .path("/api/v1/hr/employee-identities")
                        .queryParam("keyword", keyword == null ? "" : keyword)
                        .queryParam("begin", 0)
                        .queryParam("step", 50)
                        .build()
                        .encode()
                        .toUri();
        try {
            ApiResponse<com.rigour.hr.api.v1.model.HrPageView<HrEmployeeIdentityView>> result =
                    client.get()
                            .uri(uri)
                            .headers(h -> headers(tenant, uri).forEach(h::set))
                            .retrieve()
                            .body(new ParameterizedTypeReference<>() {});
            if (result == null || !"OK".equals(result.code()) || result.data() == null)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "HR 员工目录暂不可用");
            return result.data().items().stream()
                    .map(
                            e ->
                                    new Owner(
                                            e.employeeCode(),
                                            e.employeeName(),
                                            e.usable(),
                                            e.unavailableReason(),
                                            e.employeeRevision(),
                                            e.departmentId(),
                                            e.departmentName(),
                                            e.departmentAncestorIds(),
                                            e.organizationVersion(),
                                            e.accessVersion()))
                    .toList();
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "HR 员工目录暂不可用", e);
        }
    }

    @Override
    public List<String> departmentMembers(String tenant, List<String> departments, boolean descendants) {
        URI uri = UriComponentsBuilder.fromUri(base).path("/api/v1/hr/employee-identities/department-members")
                .queryParam("includeDescendants", descendants).build().toUri();
        try {
            ApiResponse<List<String>> response = client.post().uri(uri)
                    .headers(h -> headers(tenant, uri, "POST").forEach(h::set))
                    .body(departments.stream().map(Long::valueOf).toList()).retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (response == null || !"OK".equals(response.code()) || response.data() == null)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "部门人员范围暂时无法核验");
            return response.data();
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "部门人员范围暂时无法核验", e);
        }
    }

    private Map<String, String> headers(String tenant, URI uri) {
        return headers(tenant, uri, "GET");
    }

    private Map<String, String> headers(String tenant, URI uri, String method) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put(RequestHeaders.PRINCIPAL_SCOPE, "SERVICE");
        h.put(
                RequestHeaders.PRINCIPAL_ID,
                UUID.nameUUIDFromBytes(
                                "rigour-crm-owner-reader"
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString());
        h.put(RequestHeaders.TENANT_ID, tenant);
        h.put(RequestHeaders.SESSION_ID, UUID.randomUUID().toString());
        h.put(RequestHeaders.SESSION_VERSION, "0");
        h.put(RequestHeaders.USER_SECURITY_VERSION, "0");
        h.put(RequestHeaders.TENANT_POLICY_VERSION, "0");
        h.put(RequestHeaders.PERMISSIONS, "hr:employee:identity-read");
        var signed = signer.sign(method, uri.getRawPath(), uri.getRawQuery(), h);
        h.put(RequestHeaders.CONTEXT_KEY_ID, signed.keyId());
        h.put(RequestHeaders.CONTEXT_TIMESTAMP, signed.timestamp());
        h.put(RequestHeaders.CONTEXT_SIGNATURE, signed.signature());
        return h;
    }

    @Override
    public List<Department> salesDepartments(String tenant) {
        long now = System.currentTimeMillis();
        var cached = departmentCache.get(tenant);
        if (cached != null && now < cached.expiresAt()) {
            return cached.items();
        }
        var uri = URI.create(base + "/internal/v1/hr/fieldwork/organization/sales-department-tree");
        try {
            var result = client.post().uri(uri).headers(h -> headers(tenant, uri, "POST").forEach(h::set))
                    .retrieve()
                    .body(new ParameterizedTypeReference<ApiResponse<List<com.rigour.hr.api.v1.model.HrFieldworkOrganization.Department>>>() {});
            if (result == null || !"OK".equals(result.code()) || result.data() == null) return List.of();
            var items = result.data().stream().map(d -> new Department(d.id(), d.parentId(), d.name())).toList();
            if (!items.isEmpty()) {
                departmentCache.put(tenant, new CachedDepartments(now + DEPARTMENT_CACHE_TTL_MS, items));
            }
            return items;
        } catch (RestClientException ignored) {
            return cached != null ? cached.items() : List.of();
        }
    }

    @Override
    public List<Long> departed(String tenant, List<Long> ids) {
        var uri = URI.create(base + "/api/v1/hr/employee-identities/departed");
        var result = client.post().uri(uri).headers(h -> headers(tenant, uri, "POST").forEach(h::set))
                .body(ids).retrieve().body(new ParameterizedTypeReference<ApiResponse<List<Long>>>() {});
        if (result == null || !"OK".equals(result.code()) || result.data() == null || !ids.containsAll(result.data()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "离职员工核验失败");
        return result.data();
    }
}
