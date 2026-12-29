package com.rigour.order.api.controller;

import com.rigour.order.api.v1.OrderHistorySyncApi;
import com.rigour.order.api.v1.model.HistorySyncModels.*;
import com.rigour.order.application.service.sales.OrderHistorySyncService;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.web.bind.annotation.RestController;

/** 门店对账、组关联和回款归属入口。 */
@RestController
public class OrderHistorySyncController implements OrderHistorySyncApi {
    private final OrderHistorySyncService service;

    public OrderHistorySyncController(OrderHistorySyncService service) {
        this.service = service;
    }

    @Override
    public ApiResponse<Intake> recheckSalesReturns(java.util.UUID connectorId) {
        return ApiResponse.success(service.recheckSalesReturns(connectorId));
    }

    @Override
    public ApiResponse<Intake> saveSalesReturn(SalesReturn document) {
        return ApiResponse.success(service.saveSalesReturn(document));
    }

    @Override
    public ApiResponse<java.util.List<String>> pendingReversals(java.util.UUID connectorId) {
        return ApiResponse.success(service.pendingReversals(connectorId));
    }

    @Override
    public ApiResponse<Intake> reconcileReversals(ReversalEvidence evidence) {
        return ApiResponse.success(service.reconcileReversals(evidence));
    }

    public ApiResponse<java.util.List<String>> knownSources(java.util.UUID connectorId, String sourceNo) {
        return ApiResponse.success(service.knownSources(connectorId, sourceNo));
    }

    public ApiResponse<java.util.Map<String,String>> inactiveSources(java.util.UUID connectorId) {
        return ApiResponse.success(service.inactiveSources(connectorId));
    }

    public ApiResponse<java.util.List<SourceLifecycleEvent>> lifecycle(long orderId) {
        return ApiResponse.success(service.lifecycle(orderId));
    }

    public ApiResponse<StoreView> overview(Long id) {
        return ApiResponse.success(service.overview(id));
    }

    public ApiResponse<Intake> sourceOrder(SourceOrder c) {
        return ApiResponse.success(service.sourceOrder(c));
    }

    public ApiResponse<Intake> cancelSourceOrder(CancelSourceOrder c) {
        return ApiResponse.success(service.cancelSourceOrder(c));
    }

    public ApiResponse<Void> confirmNew(NewOrder c) {
        service.confirmNew(c);
        return ApiResponse.success(null);
    }

    public ApiResponse<Void> confirmHistoricalNew(NewOrder c) {
        service.confirmHistoricalNew(c);
        return ApiResponse.success(null);
    }

    public ApiResponse<Void> deleteUnlinkedHistory(DeleteUnlinkedHistory c) {
        service.deleteUnlinkedHistory(c);
        return ApiResponse.success(null);
    }

    public ApiResponse<java.util.Map<String, Long>> normalizeGroup(NormalizeGroup c) {
        return ApiResponse.success(service.normalizeGroup(c));
    }

    public ApiResponse<String> bind(Bind c) {
        return ApiResponse.success(service.bind(c));
    }

    public ApiResponse<Intake> receipt(Receipt c) {
        return ApiResponse.success(service.receipt(c));
    }

    public ApiResponse<Intake> historicalReceiptStatus(Receipt c) {
        return ApiResponse.success(service.historicalReceiptStatus(c));
    }

    public ApiResponse<Intake> historicalPaymentStatus(FundPaymentStatus c) {
        return ApiResponse.success(service.historicalPaymentStatus(c));
    }

    public ApiResponse<Intake> receiptVouchers(ReceiptVouchers c) {
        return ApiResponse.success(service.receiptVouchers(c));
    }

    public ApiResponse<java.util.List<VoucherBackfillCandidate>> claimVoucherBackfill(VoucherBackfillClaim c) {
        return ApiResponse.success(service.claimVoucherBackfill(c));
    }
    public ApiResponse<Void> finishVoucherBackfill(VoucherBackfillResult c) {
        service.finishVoucherBackfill(c);
        return ApiResponse.success(null);
    }

    public ApiResponse<Void> allocate(Allocate c) {
        service.allocate(c);
        return ApiResponse.success(null);
    }

    public ApiResponse<Void> allocateProducts(AllocateProducts c) {
        service.allocateProducts(c);
        return ApiResponse.success(null);
    }

    public ApiResponse<Performance> performance(String month) {
        return ApiResponse.success(service.performance(month));
    }

    public ApiResponse<Void> confirmOwner(OwnerReview c) {
        service.confirmOwner(c);
        return ApiResponse.success(null);
    }
}
