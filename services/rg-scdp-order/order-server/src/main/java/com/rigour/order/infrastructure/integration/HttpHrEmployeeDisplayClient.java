package com.rigour.order.infrastructure.integration;

import com.rigour.order.application.port.out.HrEmployeeDisplayClient;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.context.RequestHeaders;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/** Order到HR员工主档的HTTP客户端；按员工编码补齐页面展示名。 */
public final class HttpHrEmployeeDisplayClient implements HrEmployeeDisplayClient {
    private final RestClient restClient;
    private final TrustedContextSigner signer;
    private final URI baseUri;

    public HttpHrEmployeeDisplayClient(RestClient.Builder builder,
                                       TrustedContextSigner signer,
                                       String baseUrl) {
        this.restClient = Objects.requireNonNull(builder, "RestClient.Builder不能为空").build();
        this.signer = Objects.requireNonNull(signer, "TrustedContextSigner不能为空");
        this.baseUri = baseUri(baseUrl);
    }

    @Override
    public List<EmployeeLabel> historicalLabels(CallerIdentity caller, Set<String> codes) {
        var uri = UriComponentsBuilder.fromUri(baseUri)
                .path("/internal/v1/hr/employee-identities/labels").build().toUri();
        var keys = codes.stream().filter(c -> c != null && !c.isBlank() && c.length() <= 50).sorted().toList();
        var labels = new ArrayList<EmployeeLabel>();
        for (int begin = 0; begin < keys.size(); begin += 500) {
            var batch = keys.subList(begin, Math.min(keys.size(), begin + 500));
            ApiResponse<List<EmployeeLabel>> response;
            try {
                response = restClient.post().uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId()).body(batch)
                        .retrieve().body(new ParameterizedTypeReference<>() {});
            } catch (org.springframework.web.client.RestClientException failure) {
                throw new IllegalStateException("HR员工展示批量查询失败", failure);
            }
            if (response == null || !"OK".equals(response.code()) || response.data() == null)
                throw new IllegalStateException("HR员工展示批量查询失败");
            labels.addAll(response.data());
        }
        return List.copyOf(labels);
    }

    @Override
    public List<EmployeeDisplay> resolve(CallerIdentity caller, Set<String> employeeCodes) {
        if (caller == null || caller.tenantId() == null) {
            throw new IllegalArgumentException("HR员工展示查询必须携带租户上下文");
        }
        if (employeeCodes == null || employeeCodes.isEmpty()) return List.of();
        List<EmployeeDisplay> result = new ArrayList<>();
        for (String employeeCode : employeeCodes.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::strip)
                .distinct()
                .limit(200)
                .toList()) {
            EmployeeDisplay display = resolveOne(caller, employeeCode);
            if (display != null) result.add(display);
        }
        return List.copyOf(result);
    }

    @Override
    public Set<Long> departmentIdsInScope(
            CallerIdentity caller, Long departmentId, Boolean includeSubDepartments) {
        if (caller == null || caller.tenantId() == null) {
            throw new IllegalArgumentException("HR部门范围查询必须携带租户上下文");
        }
        if (departmentId == null) return Set.of();
        if (!Boolean.TRUE.equals(includeSubDepartments)) return Set.of(departmentId);
        URI uri = UriComponentsBuilder.fromUri(baseUri)
                .path("/api/v1/hr/employee-departments")
                .build()
                .encode()
                .toUri();
        List<Map<String, Object>> rows = fetchDepartments(caller, uri);
        Map<Long, Long> parents = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Long id = longValue(row.get("id"));
            if (id == null) continue;
            parents.put(id, longValue(row.get("parentId")));
        }
        Set<Long> scope = new LinkedHashSet<>();
        scope.add(departmentId);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Map.Entry<Long, Long> entry : parents.entrySet()) {
                if (scope.contains(entry.getKey())) continue;
                if (entry.getValue() != null && scope.contains(entry.getValue())) {
                    scope.add(entry.getKey());
                    grew = true;
                }
            }
        }
        return Set.copyOf(scope);
    }

    @Override
    public List<DepartmentDisplay> departments(CallerIdentity caller) {
        URI uri = UriComponentsBuilder.fromUri(baseUri).path("/api/v1/hr/employee-departments").build().toUri();
        return fetchDepartments(caller, uri).stream().map(row -> new DepartmentDisplay(
                longValue(row.get("id")), longValue(row.get("parentId")),
                text(row.get("departmentName")), text(row.get("statusCode")))).toList();
    }

    @Override
    public Set<String> departmentEmployeeCodes(CallerIdentity caller, Long departmentId, Boolean includeSubDepartments) {
        if (caller == null || caller.tenantId() == null) throw new IllegalArgumentException("HR查询必须携带租户上下文");
        if (departmentId == null) return Set.of();
        Set<String> codes = new LinkedHashSet<>();
        for (int begin = 0; ; begin += 200) {
            URI uri = UriComponentsBuilder.fromUri(baseUri).path("/api/v1/hr/employees")
                    .queryParam("begin", begin).queryParam("step", 200)
                    .queryParam("departmentId", departmentId)
                    .queryParam("includeSubDepartments", Boolean.TRUE.equals(includeSubDepartments))
                    .build().encode().toUri();
            EmployeePage page = fetchEmployees(caller, uri);
            if (page.items() == null || (page.items().isEmpty() && begin < page.total())) {
                throw new IllegalStateException("HR部门人员分页不完整");
            }
            for (Map<String, Object> row : page.items()) {
                String code = text(row.get("employeeCode"));
                if (code != null) codes.add(code);
            }
            if (begin + 200 >= page.total()) return Set.copyOf(codes);
        }
    }

    private List<Map<String, Object>> fetchDepartments(CallerIdentity caller, URI uri) {
        ApiResponse<List<Map<String, Object>>> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .retrieve()
                        .body(new ParameterizedTypeReference<>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("HR部门范围查询返回空响应");
        }
        return response.data();
    }

    private static Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        String text = text(value);
        if (text == null) return null;
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    @Override
    public Assignment assignmentAt(CallerIdentity caller, String employeeCode, java.time.Instant at) {
        return assignment(caller, employeeCode, at, false);
    }

    @Override
    public Assignment paymentAssignment(CallerIdentity caller, String employeeCode, java.time.Instant at) {
        return assignment(caller, employeeCode, at, true);
    }

    private Assignment assignment(CallerIdentity caller, String employeeCode, java.time.Instant at, boolean payment) {
        URI employee = UriComponentsBuilder.fromUri(baseUri).path("/api/v1/hr/employees")
                .queryParam("begin",0).queryParam("step",2).queryParam("employeeCode",employeeCode)
                .build().encode().toUri();
        var rows=fetchEmployees(caller,employee).items().stream()
                .filter(r -> employeeCode.equals(text(r.get("employeeCode")))).toList();
        if (rows.size()!=1) return null;
        Long id=longValue(rows.getFirst().get("id"));
        if (id==null) return null;
        URI uri=UriComponentsBuilder.fromUri(baseUri).path("/api/v1/hr/employees/{id}/assignments")
                .buildAndExpand(id).toUri();
        var person = rows.getFirst();
        var leave = payment && "LEFT".equals(text(person.get("employmentStatus"))) ? text(person.get("leaveDate")) : null;
        return selectAssignment(fetchDepartments(caller, uri), at, leave == null ? null : java.time.Instant.parse(leave));
    }

    // 只对离职后到账回溯，销售归属仍精确按成交时刻。HR 办结时间可能晚于实际离职日。
    static Assignment selectAssignment(List<Map<String,Object>> history, java.time.Instant at, java.time.Instant left) {
        boolean departed = left != null && !at.isBefore(left);
        var point = departed ? left.minusNanos(1) : at;
        var matches = history.stream().filter(r -> {
            var from = java.time.Instant.parse(text(r.get("effectiveFrom")));
            var to = text(r.get("effectiveTo"));
            return !point.isBefore(from) && (to == null || point.isBefore(java.time.Instant.parse(to)));
        }).toList();
        if (departed && matches.isEmpty()) {
            // 提前办结时，取离职前最后一段已闭合的有效任职。同一结束时间存在歧义则不猜。
            var closed = history.stream().filter(r -> text(r.get("effectiveTo")) != null).filter(r -> {
                var end = java.time.Instant.parse(text(r.get("effectiveTo")));
                return !end.isAfter(left) && end.isAfter(java.time.Instant.parse(text(r.get("effectiveFrom"))));
            }).toList();
            var last = closed.stream().map(r -> java.time.Instant.parse(text(r.get("effectiveTo"))))
                    .max(java.time.Instant::compareTo).orElse(null);
            matches = closed.stream().filter(r -> java.time.Instant.parse(text(r.get("effectiveTo"))).equals(last)).toList();
        }
        if (matches.size() != 1) return null;
        var row = matches.getFirst();
        Long id = longValue(row.get("id")), department = longValue(row.get("departmentId"));
        String name = text(row.get("departmentName"));
        return id == null || department == null || name == null ? null : new Assignment(id, department, name, departed);
    }

    private EmployeeDisplay resolveOne(CallerIdentity caller, String employeeCode) {
        URI uri = UriComponentsBuilder.fromUri(baseUri)
                .path("/api/v1/hr/employees")
                .queryParam("begin", 0)
                .queryParam("step", 1)
                .queryParam("employeeCode", employeeCode)
                .build()
                .encode()
                .toUri();
        EmployeePage page = fetchEmployees(caller, uri);
        List<Map<String, Object>> rows = page.items();
        if (rows == null || rows.isEmpty()) return null;
        Map<String, Object> row = rows.getFirst();
        String code = text(row.get("employeeCode"));
        String name = text(row.get("employeeName"));
        if (code == null || name == null) return null;
        return new EmployeeDisplay(
                code, name, text(row.get("employmentStatus")), text(row.get("departmentName")));
    }

    private EmployeePage fetchEmployees(CallerIdentity caller, URI uri) {
        ApiResponse<EmployeePage> response = restClient.get().uri(uri)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                .header(RequestHeaders.REQUEST_ID, requestId())
                .retrieve()
                .body(new ParameterizedTypeReference<>() { });
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("HR员工展示查询返回空响应");
        }
        return response.data();
    }

    private Map<String, String> signedHeaders(String method, URI uri, CallerIdentity caller) {
        Map<String, String> headers = new LinkedHashMap<>();
        put(headers, RequestHeaders.PRINCIPAL_SCOPE, caller.principalScope());
        put(headers, RequestHeaders.PRINCIPAL_ID, caller.principalId());
        put(headers, RequestHeaders.TENANT_ID, caller.tenantId());
        put(headers, RequestHeaders.USER_ID, caller.userId());
        put(headers, RequestHeaders.PLATFORM_USER_ID, caller.platformUserId());
        put(headers, RequestHeaders.SESSION_ID, caller.sessionId());
        put(headers, RequestHeaders.SESSION_VERSION, caller.sessionVersion());
        put(headers, RequestHeaders.USER_SECURITY_VERSION, caller.userSecurityVersion());
        put(headers, RequestHeaders.TENANT_POLICY_VERSION, caller.tenantPolicyVersion());
        put(headers, RequestHeaders.ROLES, joined(caller.roles()));
        put(headers, RequestHeaders.PERMISSIONS, joined(caller.permissions()));
        TrustedContextSigner.SignedContext signed = signer.sign(method, uri.getRawPath(), uri.getRawQuery(), headers);
        headers.put(RequestHeaders.CONTEXT_KEY_ID, signed.keyId());
        headers.put(RequestHeaders.CONTEXT_TIMESTAMP, signed.timestamp());
        headers.put(RequestHeaders.CONTEXT_SIGNATURE, signed.signature());
        return headers;
    }

    private static URI baseUri(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("HR服务地址不能为空");
        URI uri = URI.create(value.strip().replaceAll("/+$", "") + "/");
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("HR服务地址必须使用http或https");
        }
        return uri;
    }

    private static void put(Map<String, String> target, String name, Object value) {
        if (value != null && !String.valueOf(value).isBlank()) target.put(name, String.valueOf(value));
    }

    private static String joined(Set<String> values) {
        return values == null || values.isEmpty() ? null : String.join(",", new TreeSet<>(values));
    }

    private static String requestId() {
        String value = RequestContext.getRequestId();
        return value == null || value.isBlank() ? UUID.randomUUID().toString() : value;
    }

    private static String text(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).strip();
    }

    private record EmployeePage(long total, int begin, int step, List<Map<String, Object>> items) {
    }
}
