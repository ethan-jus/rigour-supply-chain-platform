package com.rigour.integration.infrastructure.domain;

import com.rigour.integration.application.port.out.OrderSalesOrderProjectionClient;
import com.rigour.order.api.v1.OrderFundDocumentApi;
import com.rigour.order.api.v1.OrderSalesOrderApi;
import com.rigour.order.api.v1.OrderSalesPaymentRecordApi;
import com.rigour.order.api.v1.OrderSalesRefundRecordApi;
import com.rigour.order.api.v1.OrderSalesShipmentApi;
import com.rigour.order.api.v1.model.FundDocumentCommand;
import com.rigour.order.api.v1.model.FundDocumentDetailView;
import com.rigour.order.api.v1.model.OrderPageView;
import com.rigour.order.api.v1.model.SalesOrderCommand;
import com.rigour.order.api.v1.model.SalesOrderDetailView;
import com.rigour.order.api.v1.model.SalesOrderSourceProjectionCommand;
import com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand;
import com.rigour.order.api.v1.model.SalesOrderSummaryView;
import com.rigour.order.api.v1.model.SalesPaymentRecordCommand;
import com.rigour.order.api.v1.model.SalesPaymentRecordDetailView;
import com.rigour.order.api.v1.model.SalesRefundRecordCommand;
import com.rigour.order.api.v1.model.SalesRefundRecordDetailView;
import com.rigour.order.api.v1.model.SalesShipmentCommand;
import com.rigour.order.api.v1.model.SalesShipmentDetailView;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.context.RequestHeaders;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Integration到Order销售订单的HTTP客户端；只投影到自研业务接口。 */
public final class HttpOrderSalesOrderProjectionClient implements OrderSalesOrderProjectionClient {
    private static final TypeReference<ApiResponse<SalesOrderDetailView>> SALES_ORDER_RESPONSE =
            new TypeReference<>() {};
    private static final TypeReference<ApiResponse<OrderPageView<SalesOrderSummaryView>>>
            SALES_ORDER_PAGE_RESPONSE = new TypeReference<>() {};
    private static final TypeReference<ApiResponse<SalesPaymentRecordDetailView>>
            SALES_PAYMENT_RESPONSE = new TypeReference<>() {};
    private static final TypeReference<ApiResponse<SalesRefundRecordDetailView>>
            SALES_REFUND_RESPONSE = new TypeReference<>() {};
    private static final TypeReference<ApiResponse<FundDocumentDetailView>> FUND_DOCUMENT_RESPONSE =
            new TypeReference<>() {};
    private static final TypeReference<ApiResponse<SalesShipmentDetailView>>
            SALES_SHIPMENT_RESPONSE = new TypeReference<>() {};

    private final RestClient restClient;
    private final TrustedContextSigner signer;
    private final URI baseUri;

    public HttpOrderSalesOrderProjectionClient(
            RestClient.Builder builder, TrustedContextSigner signer, String baseUrl) {
        this.restClient = Objects.requireNonNull(builder, "RestClient.Builder不能为空").build();
        this.signer = Objects.requireNonNull(signer, "TrustedContextSigner不能为空");
        this.baseUri = baseUri(baseUrl);
    }

    @Override
    public SalesOrderDetailView salesOrder(CallerIdentity caller, Long id) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesOrderId无效");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse, SALES_ORDER_RESPONSE, "Order销售订单查询"));
        return requiredResponse(response);
    }

    @Override
    public Optional<SalesOrderDetailView> findSalesOrderBySource(
            CallerIdentity caller, String sourceSystemCode, String sourceOrderNo) {
        requireCaller(caller);
        if (sourceSystemCode == null
                || sourceSystemCode.isBlank()
                || sourceOrderNo == null
                || sourceOrderNo.isBlank()) {
            return Optional.empty();
        }
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .queryParam("begin", 0)
                        .queryParam("step", 20)
                        .queryParam("sourceOrderNo", sourceOrderNo.strip())
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<OrderPageView<SalesOrderSummaryView>> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_ORDER_PAGE_RESPONSE,
                                                "Order销售订单来源查询"));
        OrderPageView<SalesOrderSummaryView> page = requiredSalesOrderPageResponse(response);
        var matches =
                page.items().stream()
                        .filter(item -> sourceSystemCode.equalsIgnoreCase(item.sourceSystemCode()))
                        .filter(item -> sourceOrderNo.strip().equals(item.sourceOrderNo()))
                        .toList();
        if (matches.size() > 1 || page.total() > page.items().size())
            throw new IllegalStateException("来源销售单查询存在多笔或分页未完整，不能自动关联 " + sourceOrderNo);
        return matches.stream().findFirst().map(item -> salesOrder(caller, item.id()));
    }

    @Override
    public SalesOrderDetailView createSalesOrder(CallerIdentity caller, SalesOrderCommand command) {
        requireCaller(caller);
        if (command == null) throw new IllegalArgumentException("salesOrder command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse, SALES_ORDER_RESPONSE, "Order销售订单创建"));
        return requiredResponse(response);
    }

    @Override
    public SalesOrderDetailView updateSalesOrder(
            CallerIdentity caller, Long id, SalesOrderCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesOrderId无效");
        if (command == null) throw new IllegalArgumentException("salesOrder command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse, SALES_ORDER_RESPONSE, "Order销售订单更新"));
        return requiredResponse(response);
    }

    @Override
    public SalesOrderDetailView updateSalesOrderSourceStatus(
            CallerIdentity caller, Long id, SalesOrderSourceStatusCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesOrderId无效");
        if (command == null)
            throw new IllegalArgumentException("salesOrder source status command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .path("/{id}/source-status")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_ORDER_RESPONSE,
                                                "Order销售订单来源状态更新"));
        return requiredResponse(response);
    }

    @Override
    public SalesOrderDetailView updateSalesOrderSourceProjection(
            CallerIdentity caller, Long id, SalesOrderSourceProjectionCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesOrderId无效");
        if (command == null)
            throw new IllegalArgumentException("salesOrder source projection command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .path("/{id}/source-projection")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_ORDER_RESPONSE,
                                                "Order销售订单来源投影更新"));
        return requiredResponse(response);
    }

    @Override
    public SalesOrderDetailView cancelSalesOrder(CallerIdentity caller, Long id, int revision) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesOrderId无效");
        if (revision < 1) throw new IllegalArgumentException("revision必须大于0");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .path("/{id}/cancellations")
                        .queryParam("revision", revision)
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse, SALES_ORDER_RESPONSE, "Order销售订单取消"));
        return requiredResponse(response);
    }

    @Override
    public SalesOrderDetailView cancelSalesOrderBySource(
            CallerIdentity caller, Long id, int revision) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesOrderId无效");
        if (revision < 1) throw new IllegalArgumentException("revision必须大于0");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesOrderApi.BASE_PATH)
                        .path("/{id}/source-cancellations")
                        .queryParam("revision", revision)
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesOrderDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_ORDER_RESPONSE,
                                                "Order销售订单来源取消"));
        return requiredResponse(response);
    }

    @Override
    public SalesPaymentRecordDetailView salesPayment(CallerIdentity caller, Long id) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesPaymentId无效");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesPaymentRecordApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesPaymentRecordDetailView> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_PAYMENT_RESPONSE,
                                                "Order销售回款查询"));
        return requiredPaymentResponse(response);
    }

    @Override
    public Optional<SalesPaymentRecordDetailView> findSalesPaymentBySource(
            CallerIdentity caller, String sourceSystemCode, String sourceDocumentNo) {
        requireCaller(caller);
        if (!hasText(sourceSystemCode) || !hasText(sourceDocumentNo)) return Optional.empty();
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesPaymentRecordApi.BASE_PATH)
                        .path("/source")
                        .queryParam("sourceSystemCode", sourceSystemCode)
                        .queryParam("sourceDocumentNo", sourceDocumentNo)
                        .build()
                        .encode()
                        .toUri();
        try {
            ApiResponse<SalesPaymentRecordDetailView> response =
                    restClient
                            .get()
                            .uri(uri)
                            .accept(MediaType.APPLICATION_JSON)
                            .headers(
                                    headers ->
                                            signedHeaders("GET", uri, caller).forEach(headers::set))
                            .header(RequestHeaders.REQUEST_ID, requestId())
                            .exchange(
                                    (request, httpResponse) ->
                                            SignedDomainRequest.readResponse(
                                                    httpResponse,
                                                    SALES_PAYMENT_RESPONSE,
                                                    "Order销售回款来源查询"));
            return response == null || response.data() == null
                    ? Optional.empty()
                    : Optional.of(response.data());
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 404) return Optional.empty();
            throw exception;
        }
    }

    @Override
    public SalesPaymentRecordDetailView createSalesPayment(
            CallerIdentity caller, SalesPaymentRecordCommand command) {
        requireCaller(caller);
        if (command == null) throw new IllegalArgumentException("salesPayment command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesPaymentRecordApi.BASE_PATH)
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<SalesPaymentRecordDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_PAYMENT_RESPONSE,
                                                "Order销售回款创建"));
        return requiredPaymentResponse(response);
    }

    @Override
    public SalesPaymentRecordDetailView updateSalesPayment(
            CallerIdentity caller, Long id, SalesPaymentRecordCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesPaymentId无效");
        if (command == null) throw new IllegalArgumentException("salesPayment command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesPaymentRecordApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesPaymentRecordDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_PAYMENT_RESPONSE,
                                                "Order销售回款更新"));
        return requiredPaymentResponse(response);
    }

    @Override
    public FundDocumentDetailView fundDocument(CallerIdentity caller, Long id) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("fundDocumentId无效");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderFundDocumentApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<FundDocumentDetailView> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                FUND_DOCUMENT_RESPONSE,
                                                "Order资金单查询"));
        return requiredFundDocumentResponse(response);
    }

    @Override
    public FundDocumentDetailView createFundDocument(
            CallerIdentity caller, FundDocumentCommand command) {
        requireCaller(caller);
        if (command == null) throw new IllegalArgumentException("fundDocument command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderFundDocumentApi.BASE_PATH)
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<FundDocumentDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                FUND_DOCUMENT_RESPONSE,
                                                "Order资金单创建"));
        return requiredFundDocumentResponse(response);
    }

    @Override
    public FundDocumentDetailView updateFundDocument(
            CallerIdentity caller, Long id, FundDocumentCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("fundDocumentId无效");
        if (command == null) throw new IllegalArgumentException("fundDocument command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderFundDocumentApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<FundDocumentDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                FUND_DOCUMENT_RESPONSE,
                                                "Order资金单更新"));
        return requiredFundDocumentResponse(response);
    }

    @Override
    public SalesRefundRecordDetailView salesRefund(CallerIdentity caller, Long id) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesRefundId无效");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesRefundRecordApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesRefundRecordDetailView> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_REFUND_RESPONSE,
                                                "Order销售退款查询"));
        return requiredRefundResponse(response);
    }

    @Override
    public SalesRefundRecordDetailView createSalesRefund(
            CallerIdentity caller, SalesRefundRecordCommand command) {
        requireCaller(caller);
        if (command == null) throw new IllegalArgumentException("salesRefund command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesRefundRecordApi.BASE_PATH)
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<SalesRefundRecordDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_REFUND_RESPONSE,
                                                "Order销售退款创建"));
        return requiredRefundResponse(response);
    }

    @Override
    public SalesRefundRecordDetailView updateSalesRefund(
            CallerIdentity caller, Long id, SalesRefundRecordCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesRefundId无效");
        if (command == null) throw new IllegalArgumentException("salesRefund command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesRefundRecordApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesRefundRecordDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_REFUND_RESPONSE,
                                                "Order销售退款更新"));
        return requiredRefundResponse(response);
    }

    @Override
    public com.rigour.order.api.v1.model.ShipmentTransportModels.Source syncShipmentTransport(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.ShipmentTransportModels.Command command) {
        requireCaller(caller);
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path("/api/v1/orders/shipment-transports")
                        .build()
                        .encode()
                        .toUri();
        var response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(h -> signedHeaders("POST", uri, caller).forEach(h::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                new tools.jackson.core.type.TypeReference<
                                                        ApiResponse<
                                                                com.rigour.order.api.v1.model
                                                                        .ShipmentTransportModels
                                                                        .Source>>() {},
                                                "Order发货运输同步"));
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("Order发货运输同步失败");
        return response.data();
    }

    @Override
    public int backfillShipmentCarrier(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.ShipmentTransportModels.CarrierBackfill command) {
        requireCaller(caller);
        URI uri = UriComponentsBuilder.fromUri(baseUri)
                .path("/api/v1/orders/shipment-transports/carrier-backfill").build().encode().toUri();
        var response = restClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                .header(RequestHeaders.REQUEST_ID, requestId())
                .body(command)
                .exchange((request, result) -> SignedDomainRequest.readResponse(
                        result, new tools.jackson.core.type.TypeReference<ApiResponse<Integer>>() {},
                        "Order发货物流公司回填"));
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new IllegalStateException("Order发货物流公司回填失败");
        return response.data();
    }

    @Override
    public Long historicalShipmentOrder(CallerIdentity caller, UUID connector, String shipmentNo, String sourceOrderNo) {
        requireCaller(caller);
        URI uri = UriComponentsBuilder.fromUri(baseUri).path("/api/v1/orders/sales-shipment-source-snapshots/historical-order")
                .queryParam("connectorId",connector).queryParam("shipmentNo",shipmentNo)
                .queryParam("sourceOrderNo",sourceOrderNo).build().encode().toUri();
        ApiResponse<Long> response = restClient.post().uri(uri)
                .headers(headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                .header(RequestHeaders.REQUEST_ID, requestId())
                .exchange((request, result) -> SignedDomainRequest.readResponse(result,
                        new TypeReference<ApiResponse<Long>>() {}, "Order历史发货归属"));
        if (response == null || !"OK".equals(response.code())) throw new IllegalStateException("历史发货归属查询失败");
        return response.data();
    }

    @Override
    public Long saveShipmentSnapshot(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.SalesShipmentSnapshotCommand command) {
        requireCaller(caller);
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path("/api/v1/orders/sales-shipment-source-snapshots")
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<Long> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                new TypeReference<ApiResponse<Long>>() {},
                                                "Order来源发货留存"));
        if (response == null || response.data() == null)
            throw new IllegalStateException("来源发货资料留存失败");
        return response.data();
    }

    @Override
    public SalesShipmentDetailView salesShipment(CallerIdentity caller, Long id) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesShipmentId无效");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesShipmentApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesShipmentDetailView> response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_SHIPMENT_RESPONSE,
                                                "Order销售发货查询"));
        return requiredShipmentResponse(response);
    }

    @Override
    public SalesShipmentDetailView createSalesShipment(
            CallerIdentity caller, SalesShipmentCommand command) {
        requireCaller(caller);
        if (command == null) throw new IllegalArgumentException("salesShipment command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesShipmentApi.BASE_PATH)
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<SalesShipmentDetailView> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_SHIPMENT_RESPONSE,
                                                "Order销售发货创建"));
        return requiredShipmentResponse(response);
    }

    @Override
    public SalesShipmentDetailView updateSalesShipment(
            CallerIdentity caller, Long id, SalesShipmentCommand command) {
        requireCaller(caller);
        if (id == null || id < 1) throw new IllegalArgumentException("salesShipmentId无效");
        if (command == null) throw new IllegalArgumentException("salesShipment command不能为空");
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(OrderSalesShipmentApi.BASE_PATH)
                        .path("/{id}")
                        .buildAndExpand(id)
                        .encode()
                        .toUri();
        ApiResponse<SalesShipmentDetailView> response =
                restClient
                        .put()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("PUT", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                SALES_SHIPMENT_RESPONSE,
                                                "Order销售发货更新"));
        return requiredShipmentResponse(response);
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake recheckSalesReturns(
            CallerIdentity caller, UUID connectorId) {
        return historyIntake(caller, "/sales-returns/recheck", connectorId);
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake saveSalesReturn(
            CallerIdentity caller, com.rigour.order.api.v1.model.HistorySyncModels.SalesReturn document) {
        return historyIntake(caller, "/sales-returns", document);
    }

    @Override
    public java.util.List<String> pendingReversals(CallerIdentity caller, UUID connectorId) {
        requireCaller(caller);
        var uri = UriComponentsBuilder.fromUri(baseUri).path(com.rigour.order.api.v1.OrderHistorySyncApi.BASE
                + "/reversals/pending").queryParam("connectorId", connectorId).build().encode().toUri();
        var response = restClient.get().uri(uri).accept(MediaType.APPLICATION_JSON)
                .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                .exchange((request, httpResponse) -> SignedDomainRequest.readResponse(httpResponse,
                        new TypeReference<ApiResponse<java.util.List<String>>>() {}, "查询待核对的订货宝退款"));
        return SignedDomainRequest.required(response, "查询待核对的订货宝退款");
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake reconcileReversals(
            CallerIdentity caller, com.rigour.order.api.v1.model.HistorySyncModels.ReversalEvidence evidence) {
        return historyIntake(caller, "/reversals/reconcile", evidence);
    }

    @Override
    public java.util.Map<String,String> inactiveSources(CallerIdentity caller, UUID connectorId) {
        requireCaller(caller);
        var uri=UriComponentsBuilder.fromUri(baseUri).path(com.rigour.order.api.v1.OrderHistorySyncApi.BASE
                + "/source-orders/inactive").queryParam("connectorId",connectorId).build().encode().toUri();
        var response=restClient.get().uri(uri).accept(MediaType.APPLICATION_JSON)
                .headers(headers -> signedHeaders("GET",uri,caller).forEach(headers::set))
                .exchange((request,httpResponse) -> SignedDomainRequest.readResponse(httpResponse,
                        new TypeReference<ApiResponse<java.util.Map<String,String>>>() {}, "来源失效状态"));
        return SignedDomainRequest.required(response,"来源失效状态");
    }

    @Override
    public java.util.List<String> knownSourceOrders(
            CallerIdentity caller, UUID connectorId, String sourceNo) {
        requireCaller(caller);
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(
                                com.rigour.order.api.v1.OrderHistorySyncApi.BASE
                                        + "/source-orders/known")
                        .queryParam("connectorId", connectorId)
                        .queryParamIfPresent("sourceNo", Optional.ofNullable(sourceNo))
                        .build()
                        .encode()
                        .toUri();
        var response =
                restClient
                        .get()
                        .uri(uri)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> signedHeaders("GET", uri, caller).forEach(headers::set))
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                new TypeReference<
                                                        ApiResponse<java.util.List<String>>>() {},
                                                "已同步来源订单"));
        return SignedDomainRequest.required(response, "Order已同步来源订单");
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake cancelSourceOrder(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder command) {
        return historyIntake(caller, "/source-orders/cancel", command);
    }

    public com.rigour.order.api.v1.model.HistorySyncModels.Intake registerSourceOrder(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.HistorySyncModels.SourceOrder command) {
        return historyIntake(caller, "/source-orders", command);
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake registerReceipt(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.HistorySyncModels.Receipt command) {
        return historyIntake(caller, "/receipts", command);
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake syncHistoricalReceiptStatus(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.HistorySyncModels.Receipt command) {
        return historyIntake(caller, "/receipts/historical-status", command);
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake syncHistoricalPaymentStatus(
            CallerIdentity caller, com.rigour.order.api.v1.model.HistorySyncModels.FundPaymentStatus command) {
        return historyIntake(caller, "/payments/historical-status", command);
    }

    @Override
    public com.rigour.order.api.v1.model.HistorySyncModels.Intake syncReceiptVouchers(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers command) {
        return historyIntake(caller, "/receipts/vouchers", command);
    }

    @Override
    public java.util.List<com.rigour.order.api.v1.model.HistorySyncModels.VoucherBackfillCandidate>
            claimVoucherBackfill(
                    CallerIdentity caller,
                    com.rigour.order.api.v1.model.HistorySyncModels.VoucherBackfillClaim command) {
        requireCaller(caller);
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(
                                com.rigour.order.api.v1.OrderHistorySyncApi.BASE
                                        + "/receipts/vouchers/claim")
                        .build()
                        .encode()
                        .toUri();
        var response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                new TypeReference<
                                                        ApiResponse<
                                                                java.util.List<
                                                                        com.rigour.order.api.v1
                                                                                .model
                                                                                .HistorySyncModels
                                                                                .VoucherBackfillCandidate>>>() {},
                                                "凭证补齐"));
        return SignedDomainRequest.required(response, "Order凭证补齐");
    }

    @Override
    public void finishVoucherBackfill(
            CallerIdentity caller,
            com.rigour.order.api.v1.model.HistorySyncModels.VoucherBackfillResult command) {
        requireCaller(caller);
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(
                                com.rigour.order.api.v1.OrderHistorySyncApi.BASE
                                        + "/receipts/vouchers/result")
                        .build()
                        .encode()
                        .toUri();
        var response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                new TypeReference<ApiResponse<Void>>() {},
                                                "凭证补齐结果"));
        if (response == null || !"OK".equals(response.code()))
            throw new IllegalStateException("Order凭证补齐结果未确认");
    }

    private com.rigour.order.api.v1.model.HistorySyncModels.Intake historyIntake(
            CallerIdentity caller, String path, Object command) {
        requireCaller(caller);
        URI uri =
                UriComponentsBuilder.fromUri(baseUri)
                        .path(com.rigour.order.api.v1.OrderHistorySyncApi.BASE + path)
                        .build()
                        .encode()
                        .toUri();
        ApiResponse<com.rigour.order.api.v1.model.HistorySyncModels.Intake> response =
                restClient
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(
                                headers -> signedHeaders("POST", uri, caller).forEach(headers::set))
                        .header(RequestHeaders.REQUEST_ID, requestId())
                        .body(command)
                        .exchange(
                                (request, httpResponse) ->
                                        SignedDomainRequest.readResponse(
                                                httpResponse,
                                                new TypeReference<
                                                        ApiResponse<
                                                                com.rigour.order.api.v1.model
                                                                        .HistorySyncModels
                                                                        .Intake>>() {},
                                                "历史订单保护"));
        return SignedDomainRequest.required(response, "Order历史订单保护");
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
        TrustedContextSigner.SignedContext signed =
                signer.sign(method, uri.getRawPath(), uri.getRawQuery(), headers);
        headers.put(RequestHeaders.CONTEXT_KEY_ID, signed.keyId());
        headers.put(RequestHeaders.CONTEXT_TIMESTAMP, signed.timestamp());
        headers.put(RequestHeaders.CONTEXT_SIGNATURE, signed.signature());
        return headers;
    }

    private static SalesOrderDetailView requiredResponse(
            ApiResponse<SalesOrderDetailView> response) {
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("Order销售订单返回空响应");
        }
        return response.data();
    }

    private static OrderPageView<SalesOrderSummaryView> requiredSalesOrderPageResponse(
            ApiResponse<OrderPageView<SalesOrderSummaryView>> response) {
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("Order销售订单列表返回空响应");
        }
        return response.data();
    }

    private static SalesPaymentRecordDetailView requiredPaymentResponse(
            ApiResponse<SalesPaymentRecordDetailView> response) {
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("Order销售回款记录返回空响应");
        }
        return response.data();
    }

    private static SalesRefundRecordDetailView requiredRefundResponse(
            ApiResponse<SalesRefundRecordDetailView> response) {
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("Order销售退款记录返回空响应");
        }
        return response.data();
    }

    private static FundDocumentDetailView requiredFundDocumentResponse(
            ApiResponse<FundDocumentDetailView> response) {
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("Order资金单据返回空响应");
        }
        return response.data();
    }

    private static SalesShipmentDetailView requiredShipmentResponse(
            ApiResponse<SalesShipmentDetailView> response) {
        if (response == null || !"OK".equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("Order销售发货单返回空响应");
        }
        return response.data();
    }

    private static void requireCaller(CallerIdentity caller) {
        if (caller == null || caller.tenantId() == null) {
            throw new IllegalArgumentException("Order销售订单投影必须携带租户上下文");
        }
    }

    private static URI baseUri(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Order服务地址不能为空");
        URI uri = URI.create(value.strip().replaceAll("/+$", "") + "/");
        if (!"http".equalsIgnoreCase(uri.getScheme())
                && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("Order服务地址必须使用http或https");
        }
        return uri;
    }

    private static void put(Map<String, String> target, String name, Object value) {
        if (value != null && !String.valueOf(value).isBlank())
            target.put(name, String.valueOf(value));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String joined(Set<String> values) {
        return values == null || values.isEmpty() ? null : String.join(",", new TreeSet<>(values));
    }

    private static String requestId() {
        String value = RequestContext.getRequestId();
        return value == null || value.isBlank() ? UUID.randomUUID().toString() : value;
    }
}
