package com.rigour.order.api.v1;

import com.rigour.order.api.v1.model.HistorySyncModels.*;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.web.bind.annotation.*;

/** 历史门店对账及组核销；写操作均要求版本和业务证据。 */
public interface OrderHistorySyncApi {
    String BASE = "/api/v1/orders/history-sync";

    @PostMapping(BASE + "/sales-returns/recheck")
    ApiResponse<Intake> recheckSalesReturns(@RequestBody java.util.UUID connectorId);

    @PostMapping(BASE + "/sales-returns")
    ApiResponse<Intake> saveSalesReturn(@RequestBody SalesReturn document);

    @GetMapping(BASE + "/reversals/pending")
    ApiResponse<java.util.List<String>> pendingReversals(@RequestParam java.util.UUID connectorId);

    @PostMapping(BASE + "/reversals/reconcile")
    ApiResponse<Intake> reconcileReversals(@RequestBody ReversalEvidence evidence);

    @GetMapping(BASE + "/source-orders/known")
    ApiResponse<java.util.List<String>> knownSources(@RequestParam java.util.UUID connectorId, @RequestParam(required = false) String sourceNo);

    @GetMapping(BASE + "/source-orders/inactive")
    ApiResponse<java.util.Map<String,String>> inactiveSources(@RequestParam java.util.UUID connectorId);

    @GetMapping(BASE + "/orders/{orderId}/lifecycle")
    ApiResponse<java.util.List<SourceLifecycleEvent>> lifecycle(@PathVariable long orderId);

    @GetMapping(BASE)
    ApiResponse<StoreView> overview(@RequestParam(required = false) Long customerId);

    @PostMapping(BASE + "/source-orders")
    ApiResponse<Intake> sourceOrder(@RequestBody SourceOrder command);

    @PostMapping(BASE + "/source-orders/cancel")
    ApiResponse<Intake> cancelSourceOrder(@RequestBody CancelSourceOrder command);

    @PostMapping(BASE + "/new-order")
    ApiResponse<Void> confirmNew(@RequestBody NewOrder command);

    @PostMapping(BASE + "/historical-new-order")
    ApiResponse<Void> confirmHistoricalNew(@RequestBody NewOrder command);

    @PostMapping(BASE + "/delete-unlinked-history")
    ApiResponse<Void> deleteUnlinkedHistory(@RequestBody DeleteUnlinkedHistory command);

    @PostMapping(BASE + "/normalize-group")
    ApiResponse<java.util.Map<String, Long>> normalizeGroup(@RequestBody NormalizeGroup command);

    @PostMapping(BASE + "/groups")
    ApiResponse<String> bind(@RequestBody Bind command);

    @PostMapping(BASE + "/receipts")
    ApiResponse<Intake> receipt(@RequestBody Receipt command);

    /** 只推进已存在历史回款的状态，不新增回款或覆盖历史业务事实。 */
    @PostMapping(BASE + "/receipts/historical-status")
    ApiResponse<Intake> historicalReceiptStatus(@RequestBody Receipt command);

    @PostMapping(BASE + "/payments/historical-status")
    ApiResponse<Intake> historicalPaymentStatus(@RequestBody FundPaymentStatus command);

    @PostMapping(BASE + "/receipts/vouchers")
    ApiResponse<Intake> receiptVouchers(@RequestBody ReceiptVouchers command);

    @PostMapping(BASE + "/receipts/vouchers/claim")
    ApiResponse<java.util.List<VoucherBackfillCandidate>> claimVoucherBackfill(@RequestBody VoucherBackfillClaim command);

    @PostMapping(BASE + "/receipts/vouchers/result")
    ApiResponse<Void> finishVoucherBackfill(@RequestBody VoucherBackfillResult command);

    @PostMapping(BASE + "/allocations")
    ApiResponse<Void> allocate(@RequestBody Allocate command);

    @PostMapping(BASE + "/product-allocations")
    ApiResponse<Void> allocateProducts(@RequestBody AllocateProducts command);

    @GetMapping(BASE + "/performance")
    ApiResponse<Performance> performance(@RequestParam String month);

    @PostMapping(BASE + "/receipt-owner")
    ApiResponse<Void> confirmOwner(@RequestBody OwnerReview command);
}
