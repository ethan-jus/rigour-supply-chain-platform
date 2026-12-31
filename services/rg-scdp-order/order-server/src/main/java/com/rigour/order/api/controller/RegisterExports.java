package com.rigour.order.api.controller;

import com.rigour.order.api.v1.OrderRegisterApi;
import com.rigour.order.application.service.sales.RegisterPage;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.export.*;
import com.rigour.tenant.iam.client.*;

import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping(OrderRegisterApi.BASE_PATH + "/exports")
public class RegisterExports extends ExportEndpoints {
    private final OrderRegisterController register;
    private final SupplyAuthorizationClient iam;

    public RegisterExports(OrderRegisterController register, SupplyAuthorizationClient iam) {
        this.register = register;
        this.iam = iam;
    }

    private Object policy(String page, String permission) {
        var caller = AuthorizationContext.requireCurrent();
        AuthorizationContext.requirePermission(page);
        AuthorizationContext.requirePermission(permission);
        var policies = iam.authorizations(caller, List.of(page, permission));
        if (policies.size() != 2
                || policies.stream()
                        .anyMatch(
                                p ->
                                        !p.functionAllowed()
                                                || !caller.tenantId().equals(p.tenantId())
                                                || !caller.userId().equals(p.userId()))
                || !policies.stream()
                        .map(p -> p.action())
                        .collect(java.util.stream.Collectors.toSet())
                        .equals(Set.of(page, permission)))
            throw new AuthorizationDeniedException(permission);
        return policies;
    }

    private ApiResponse<ExportJobs.Status> submit(
            String name, Object filters, String page, String permission, ExportJobs.Writer write) {
        return ApiResponse.success(
                jobs.submit(
                        name,
                        filters,
                        false,
                        () -> policy(page, permission),
                        (progress, out) -> {
                            var caller = AuthorizationContext.requireCurrent();
                            var initial = iam.authorization(caller, "supply:application:access");
                            if (!caller.permissions().equals(initial.permissions()))
                                throw new AuthorizationStateChangedException();
                            try (var state =
                                    SupplyAuthorizationContext.open(iam, caller, initial)) {
                                RegisterPage.duringExport(
                                        permission,
                                        () -> {
                                            SupplyAuthorizationContext.requireAction(page);
                                            register.snapshot(
                                                    () -> {
                                                        try {
                                                            write.write(progress, out);
                                                        } catch (RuntimeException e) {
                                                            throw e;
                                                        } catch (Exception e) {
                                                            throw new IllegalStateException(e);
                                                        }
                                                    });
                                            return null;
                                        });
                            }
                        }));
    }

    public record OrdersFilter(
            String orderNo,
            Long customerId,
            String customerName,
            String customerCode,
            String regionCode,
            String ownerEmployeeCode,
            Long departmentId,
            Boolean includeSubDepartments,
            Instant orderDateFrom,
            Instant orderDateTo,
            String orderStatusCode,
            String paymentStatusCode,
            Boolean hasUnpaid,
            String invoiceStatusCode,
            Boolean dhbLinked,
            String dhbOrderNo,
            Boolean hasDiscount,
            String sortBy,
            String sortDirection,
            String createdBy,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode,
            String paymentOwnerEmployeeCode, Long storeId) {}

    @PostMapping("/orders")
    public ApiResponse<ExportJobs.Status> orders(@RequestBody OrdersFilter q) {
        return submit(
                "订单台账.csv",
                q,
                "order:register-orders:read",
                "order:export",
                (progress, out) ->
                        register.writeOrders(
                                new RegisterCsv(progress, out),
                                q.orderNo(),
                                q.customerId(),
                                q.customerName(),
                                q.customerCode(),
                                q.regionCode(),
                                q.ownerEmployeeCode(),
                                q.departmentId(),
                                q.includeSubDepartments(),
                                q.orderDateFrom(),
                                q.orderDateTo(),
                                q.orderStatusCode(),
                                q.paymentStatusCode(),
                                q.hasUnpaid(),
                                q.invoiceStatusCode(),
                                q.dhbLinked(),
                                q.dhbOrderNo(),
                                q.hasDiscount(),
                                q.sortBy(),
                                q.sortDirection(),
                                q.createdBy(),
                                q.paymentTimeFrom(),
                                q.paymentTimeTo(),
                                q.settledFrom(),
                                q.settledTo(),
                                q.settlementMethodCode(),
                                q.paymentOwnerEmployeeCode(), q.storeId()));
    }

    public record LinesFilter(
            String orderNo,
            Long customerId,
            String customerName,
            String customerCode,
            String regionCode,
            String ownerEmployeeCode,
            Long departmentId,
            Boolean includeSubDepartments,
            Instant orderDateFrom,
            Instant orderDateTo,
            String orderStatusCode,
            String productKeyword,
            String productCode,
            List<Long> productIds,
            String paymentStatusCode,
            Boolean hasDiscount,
            String sortBy,
            String sortDirection,
            Long productVariantId,
            List<Long> productVariantIds,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            String paymentOwnerEmployeeCode) {}

    @PostMapping("/lines")
    public ApiResponse<ExportJobs.Status> lines(@RequestBody LinesFilter q) {
        return submit(
                "订单明细.csv",
                q,
                "order:register-lines:read",
                "order:line:export",
                (progress, out) ->
                        register.writeLines(
                                new RegisterCsv(progress, out),
                                q.orderNo(),
                                q.customerId(),
                                q.customerName(),
                                q.customerCode(),
                                q.regionCode(),
                                q.ownerEmployeeCode(),
                                q.departmentId(),
                                q.includeSubDepartments(),
                                q.orderDateFrom(),
                                q.orderDateTo(),
                                q.orderStatusCode(),
                                q.productKeyword(),
                                q.productCode(),
                                q.productIds(),
                                q.paymentStatusCode(),
                                q.hasDiscount(),
                                q.sortBy(),
                                q.sortDirection(),
                                q.productVariantId(),
                                q.productVariantIds(),
                                q.paymentTimeFrom(),
                                q.paymentTimeTo(),
                                q.paymentOwnerEmployeeCode()));
    }

    public record PaymentsFilter(
            String orderNo,
            Long customerId,
            String customerName,
            String customerCode,
            String regionCode,
            String ownerEmployeeCode,
            Long departmentId,
            Boolean includeSubDepartments,
            Instant orderDateFrom,
            Instant orderDateTo,
            String orderStatusCode,
            String paymentNo,
            String transactionNo,
            String paymentStatusCode,
            String receiptStatusCode,
            String confirmationStatusCode,
            Instant paymentTimeFrom,
            Instant paymentTimeTo,
            Instant settledFrom,
            Instant settledTo,
            String settlementMethodCode,
            String createdBy,
            List<Long> productIds,
            String sortBy,
            String sortDirection,
            Long productVariantId,
            List<Long> productVariantIds) {}

    @PostMapping("/payments")
    public ApiResponse<ExportJobs.Status> payments(@RequestBody PaymentsFilter q) {
        return submit(
                "回款记录.csv",
                q,
                "order:register-payments:read",
                "order:payment:export",
                (progress, out) ->
                        register.writePayments(
                                new RegisterCsv(progress, out),
                                q.orderNo(),
                                q.customerId(),
                                q.customerName(),
                                q.customerCode(),
                                q.regionCode(),
                                q.ownerEmployeeCode(),
                                q.departmentId(),
                                q.includeSubDepartments(),
                                q.orderDateFrom(),
                                q.orderDateTo(),
                                q.orderStatusCode(),
                                q.paymentNo(),
                                q.transactionNo(),
                                q.paymentStatusCode(),
                                q.receiptStatusCode(),
                                q.confirmationStatusCode(),
                                q.paymentTimeFrom(),
                                q.paymentTimeTo(),
                                q.settledFrom(),
                                q.settledTo(),
                                q.settlementMethodCode(),
                                q.createdBy(),
                                q.productIds(),
                                q.sortBy(),
                                q.sortDirection(),
                                q.productVariantId(),
                                q.productVariantIds()));
    }
}
