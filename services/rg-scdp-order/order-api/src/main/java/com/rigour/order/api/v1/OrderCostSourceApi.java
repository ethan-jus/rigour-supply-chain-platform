package com.rigour.order.api.v1;

import com.rigour.order.api.v1.model.OrderCollectionSourceView;
import com.rigour.order.api.v1.model.OrderCommissionSourceLineView;
import com.rigour.order.api.v1.model.OrderDeliveryCostSourceView;
import com.rigour.order.api.v1.model.OrderPayrollBatchQuery;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public interface OrderCostSourceApi {
    @GetMapping("/api/v1/orders/cost-sources/city-settlements")
    ApiResponse<List<com.rigour.order.api.v1.model.OrderCityCollectionSourceView>> cityCollections(
            @RequestParam String cityCode,
            @RequestParam LocalDate from,
            @RequestParam LocalDate to);

    @GetMapping("/api/v1/orders/cost-sources/collections")
    ApiResponse<List<OrderCollectionSourceView>> collections(
            @RequestParam String employeeCode,
            @RequestParam LocalDate from,
            @RequestParam LocalDate to);

    @GetMapping("/api/v1/orders/cost-sources/deliveries")
    ApiResponse<List<OrderDeliveryCostSourceView>> deliveries(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(required = false) List<Long> ids,
            @RequestParam(required = false) String cityCode,
            @RequestParam(defaultValue = "0") int begin,
            @RequestParam(required = false) String action);

    @GetMapping("/api/v1/orders/cost-sources/commissions")
    ApiResponse<List<OrderCommissionSourceLineView>> commissions(
            @RequestParam(required = false) String employeeCode,
            @RequestParam(required = false) String cityCode,
            @RequestParam LocalDate through);

    @GetMapping("/api/v1/orders/cost-sources/payroll-lines")
    ApiResponse<List<com.rigour.order.api.v1.model.OrderPayrollLineView>> payrollLines(
            @RequestParam(required = false) String employeeCode,
            @RequestParam(required = false) String cityCode,
            @RequestParam LocalDate through);

    @GetMapping("/api/v1/orders/cost-sources/payroll-closing-settlements")
    ApiResponse<List<OrderPayrollSettlementView>> payrollSettlements(
            @RequestParam String employeeCode,
            @RequestParam LocalDate from,
            @RequestParam LocalDate to);

    @PostMapping("/api/v1/orders/cost-sources/payroll-lines/batch")
    ApiResponse<Map<String, List<OrderPayrollLineView>>> payrollLinesBatch(
            @RequestBody OrderPayrollBatchQuery query);

    @PostMapping("/api/v1/orders/cost-sources/payroll-closing-settlements/batch")
    ApiResponse<Map<String, List<OrderPayrollSettlementView>>> payrollSettlementsBatch(
            @RequestBody OrderPayrollBatchQuery query);
}
