package com.rigour.hr.infrastructure.integration;

import com.rigour.erp.api.v1.model.ErpPayrollCategoryView;
import com.rigour.erp.api.v1.model.ErpPayrollProductView;
import com.rigour.hr.application.port.out.HrPayrollSource;
import com.rigour.merchant.api.v1.model.DictionaryView;
import com.rigour.merchant.api.v1.model.PageView;
import com.rigour.order.api.v1.model.OrderCollectionSourceView;
import com.rigour.order.api.v1.model.OrderCommissionSourceLineView;
import com.rigour.order.api.v1.model.OrderPayrollBatchQuery;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.sales.api.v1.model.SalesPayrollEvidenceView;
import com.rigour.settings.client.EffectiveDictionaryClient;
import com.rigour.shared.context.OutboundContextHeaders;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Component
public final class HttpHrPayrollSource implements HrPayrollSource {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final EffectiveDictionaryClient dictionaries;
    private final String order, erp, sales, settings, crm;

    public HttpHrPayrollSource(
            RestClient.Builder builder,
            TrustedContextSigner signer,
            @Value("${rigour.sales.base-url:http://rigour-sales-work-service}") String sales,
            @Value("${rigour.order.base-url:http://rigour-order-center-service}") String order,
            @Value("${rigour.erp.base-url:http://rigour-erp-core-service}") String erp,
            @Value("${rigour.settings.base-url:http://rigour-business-settings-service}")
                    String settings,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String crm) {
        this.client = builder.build();
        this.signer = signer;
        this.order = order;
        this.erp = erp;
        this.sales = sales;
        this.settings = settings;
        this.crm = crm;
        this.dictionaries =
                new EffectiveDictionaryClient(
                        builder, signer, settings, "rigour-hr-payroll-service");
    }

    @Override
    public Map<String, String> orderCityNames(String tenant) {
        var names = new HashMap<String, String>();
        int step = 200;
        int begin = 0;
        while (true) {
            var uri = UriComponentsBuilder.fromUriString(crm)
                    .path("/api/v1/crm/customer-areas")
                    .queryParam("begin", begin).queryParam("step", step).build().toUri();
            var headers = OutboundContextHeaders.service(
                    signer, "GET", uri, "rigour-hr-payroll-service", tenant, "crm:customer:read");
            var response = client.get().uri(uri).headers(h -> headers.forEach(h::set)).retrieve()
                    .body(new ParameterizedTypeReference<ApiResponse<PageView<DictionaryView>>>() {});
            if (response == null || !"OK".equals(response.code()) || response.data() == null)
                throw new IllegalStateException("订单地区名称暂不可用");
            var rows = response.data().items();
            rows.forEach(row -> names.put(row.code(), row.name()));
            begin += rows.size();
            if (rows.isEmpty() || begin >= response.data().total()) return names;
        }
    }

    public com.rigour.settings.api.v1.model.StatutoryCalendarView statutoryCalendar(
            String tenant, int year) {
        var uri =
                java.net.URI.create(
                        settings + "/api/v1/business-settings/statutory-calendars/" + year);
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "business-settings:dict:read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<
                                                com.rigour.settings.api.v1.model
                                                        .StatutoryCalendarView>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("法定节假日日历暂不可用");
        return response.data();
    }

    public SalesPayrollEvidenceView performanceEvidence(
            String tenant, String employee, LocalDate from, LocalDate to) {
        var uri =
                UriComponentsBuilder.fromUriString(sales)
                        .path("/api/v1/sales/payroll-evidence")
                        .queryParam("employeeCode", employee)
                        .queryParam("from", from)
                        .queryParam("to", to)
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "sales:payroll:source-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<SalesPayrollEvidenceView>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("过程考核依据暂不可用");
        return response.data();
    }

    public List<com.rigour.order.api.v1.model.OrderCityCollectionSourceView> cityCollections(
            String tenant, String city, LocalDate from, LocalDate to) {
        var uri =
                UriComponentsBuilder.fromUriString(order)
                        .path("/api/v1/orders/cost-sources/city-settlements")
                        .queryParam("cityCode", city)
                        .queryParam("from", from)
                        .queryParam("to", to)
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "order:payroll:source-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<
                                                List<
                                                        com.rigour.order.api.v1.model
                                                                .OrderCityCollectionSourceView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new BusinessException(ErrorCode.BAD_REQUEST, "城市结清依据暂不可用", List.of());
        return response.data();
    }

    public List<OrderCollectionSourceView> collections(
            String tenant, String employee, LocalDate from, LocalDate to) {
        var uri =
                UriComponentsBuilder.fromUriString(order)
                        .path("/api/v1/orders/cost-sources/collections")
                        .queryParam("employeeCode", employee)
                        .queryParam("from", from)
                        .queryParam("to", to)
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "order:payroll:source-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<List<OrderCollectionSourceView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("回款考核依据暂不可用");
        return response.data();
    }

    public List<OrderCommissionSourceLineView> commissions(
            String tenant, String employee, String city, LocalDate through) {
        var uri =
                UriComponentsBuilder.fromUriString(order)
                        .path("/api/v1/orders/cost-sources/commissions")
                        .queryParamIfPresent("employeeCode", Optional.ofNullable(employee))
                        .queryParamIfPresent("cityCode", Optional.ofNullable(city))
                        .queryParam("through", through)
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "order:payroll:source-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<List<OrderCommissionSourceLineView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("提成来源暂不可用");
        return response.data();
    }

    public List<com.rigour.order.api.v1.model.OrderPayrollLineView> payrollLines(
            String tenant, String employee, String city, LocalDate through) {
        var uri =
                UriComponentsBuilder.fromUriString(order)
                        .path("/api/v1/orders/cost-sources/payroll-lines")
                        .queryParamIfPresent("employeeCode", Optional.ofNullable(employee))
                        .queryParamIfPresent("cityCode", Optional.ofNullable(city))
                        .queryParam("through", through)
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "order:payroll:source-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<
                                                List<
                                                        com.rigour.order.api.v1.model
                                                                .OrderPayrollLineView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("提成来源暂不可用");
        return response.data();
    }

    @Override
    public List<OrderPayrollSettlementView> payrollSettlements(
            String tenant, String employee, LocalDate from, LocalDate to) {
        var uri =
                UriComponentsBuilder.fromUriString(order)
                        .path("/api/v1/orders/cost-sources/payroll-closing-settlements")
                        .queryParam("employeeCode", employee)
                        .queryParam("from", from)
                        .queryParam("to", to)
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "order:payroll:source-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<List<OrderPayrollSettlementView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("回款人整单付清来源暂不可用");
        return response.data();
    }

    @Override
    public Map<String, List<OrderPayrollLineView>> payrollLinesBatch(
            String tenant, List<String> employees, LocalDate from, LocalDate to, List<Long> historicalOrderIds) {
        return orderPayrollBatch(tenant, "payroll-lines/batch",
                new OrderPayrollBatchQuery(employees, from, to, historicalOrderIds),
                new ParameterizedTypeReference<ApiResponse<Map<String, List<OrderPayrollLineView>>>>() {});
    }

    @Override
    public Map<String, List<OrderPayrollSettlementView>> payrollSettlementsBatch(
            String tenant, List<String> employees, LocalDate from, LocalDate to) {
        return orderPayrollBatch(tenant, "payroll-closing-settlements/batch",
                new OrderPayrollBatchQuery(employees, from, to, List.of()),
                new ParameterizedTypeReference<ApiResponse<Map<String, List<OrderPayrollSettlementView>>>>() {});
    }

    private <T> Map<String, List<T>> orderPayrollBatch(
            String tenant, String resource, OrderPayrollBatchQuery query,
            ParameterizedTypeReference<ApiResponse<Map<String, List<T>>>> type) {
        var uri = UriComponentsBuilder.fromUriString(order)
                .path("/api/v1/orders/cost-sources/" + resource).build().encode().toUri();
        var headers = OutboundContextHeaders.service(signer, "POST", uri, "rigour-hr-payroll-service",
                tenant, "order:payroll:source-read");
        var response = client.post().uri(uri).headers(h -> headers.forEach(h::set))
                .body(query).retrieve().body(type);
        if (response == null || !"OK".equals(response.code()) || response.data() == null
                || !response.data().keySet().equals(Set.copyOf(query.employeeCodes()))
                || response.data().values().stream().anyMatch(Objects::isNull))
            throw new IllegalStateException("订单业绩批量来源未完整返回，无法导出");
        return response.data();
    }

    public Set<String> dictionary(String tenant, String code) {
        return dictionaries.activeCodes(tenant, code);
    }

    public List<ErpPayrollProductView> products(
            String tenant, String keyword, Long variant, Long categoryId) {
        return products(tenant, keyword, variant, categoryId, 0);
    }

    public List<ErpPayrollProductView> products(
            String tenant, String keyword, Long variant, Long categoryId, int begin) {
        var builder =
                UriComponentsBuilder.fromUriString(erp)
                        .path("/api/v1/erp/payroll-products")
                        .queryParam("keyword", keyword);
        if (variant != null) builder.queryParam("productVariantId", variant);
        if (categoryId != null) builder.queryParam("categoryId", categoryId);
        if (begin > 0) builder.queryParam("begin", begin);
        var uri = builder.build().encode().toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "erp:payroll:product-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<List<ErpPayrollProductView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("商品目录暂不可用");
        return response.data();
    }

    public List<ErpPayrollProductView> productsByVariants(String tenant, List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        var uri =
                UriComponentsBuilder.fromUriString(erp)
                        .path("/api/v1/erp/payroll-products/by-variants")
                        .queryParam("ids", ids.toArray())
                        .build()
                        .encode()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "erp:payroll:product-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<List<ErpPayrollProductView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("商品分类暂不可用");
        return response.data();
    }

    public List<ErpPayrollCategoryView> productCategories(String tenant) {
        var uri =
                UriComponentsBuilder.fromUriString(erp)
                        .path("/api/v1/erp/payroll-products/categories")
                        .build()
                        .toUri();
        var headers =
                OutboundContextHeaders.service(
                        signer,
                        "GET",
                        uri,
                        "rigour-hr-payroll-service",
                        tenant,
                        "erp:payroll:product-read");
        var response =
                client.get()
                        .uri(uri)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(
                                new ParameterizedTypeReference<
                                        ApiResponse<List<ErpPayrollCategoryView>>>() {});
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("商品分类暂不可用");
        return response.data();
    }

    public ErpPayrollProductView requireProduct(
            String tenant, Long product, Long variant, String unit) {
        return products(tenant, "", variant, null).stream()
                .filter(
                        p ->
                                Objects.equals(p.productId(), product)
                                        && Objects.equals(p.productVariantId(), variant)
                                        && Objects.equals(p.unitCode(), unit))
                .findFirst()
                .orElseThrow(
                        () ->
                                new BusinessException(
                                        ErrorCode.BAD_REQUEST, "商品规格或计奖单位已变化，请重新选择", List.of()));
    }
}
