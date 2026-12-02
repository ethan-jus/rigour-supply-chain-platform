package com.rigour.order.api;

import com.rigour.order.api.v1.OrderCostSourceApi;
import com.rigour.order.api.v1.model.OrderCollectionSourceView;
import com.rigour.order.api.v1.model.OrderCommissionSourceLineView;
import com.rigour.order.api.v1.model.OrderDeliveryCostSourceView;
import com.rigour.order.api.v1.model.OrderPayrollBatchQuery;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.order.application.service.OrderCostSourceService;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
public final class OrderCostSourceController implements OrderCostSourceApi {
    @Override
    public ApiResponse<List<com.rigour.order.api.v1.model.OrderCityCollectionSourceView>>
            cityCollections(String cityCode, LocalDate from, LocalDate to) {
        return ApiResponse.success(service.cityCollections(cityCode, from, to));
    }

    @Override
    public ApiResponse<List<OrderCollectionSourceView>> collections(
            String employeeCode, LocalDate from, LocalDate to) {
        return ApiResponse.success(service.collections(employeeCode, from, to));
    }

    private final OrderCostSourceService service;

    public OrderCostSourceController(OrderCostSourceService service) {
        this.service = service;
    }

    @Override
    public ApiResponse<List<OrderDeliveryCostSourceView>> deliveries(
            String keyword, List<Long> ids, String cityCode, int begin, String action) {
        return ApiResponse.success(service.deliveries(keyword, ids, cityCode, begin, action));
    }

    @Override
    public ApiResponse<List<OrderCommissionSourceLineView>> commissions(
            String employeeCode, String cityCode, LocalDate through) {
        return ApiResponse.success(service.commissions(employeeCode, cityCode, through));
    }

    @Override
    public ApiResponse<List<com.rigour.order.api.v1.model.OrderPayrollLineView>> payrollLines(
            String employeeCode, String cityCode, LocalDate through) {
        return ApiResponse.success(service.payrollLines(employeeCode, cityCode, through));
    }

    @Override
    public ApiResponse<List<OrderPayrollSettlementView>> payrollSettlements(
            String employeeCode, LocalDate from, LocalDate to) {
        return ApiResponse.success(service.payrollSettlements(employeeCode, from, to));
    }

    @Override
    public ApiResponse<Map<String, List<OrderPayrollLineView>>> payrollLinesBatch(OrderPayrollBatchQuery query) {
        return ApiResponse.success(service.payrollLinesBatch(query));
    }

    @Override
    public ApiResponse<Map<String, List<OrderPayrollSettlementView>>> payrollSettlementsBatch(OrderPayrollBatchQuery query) {
        return ApiResponse.success(service.payrollSettlementsBatch(query));
    }
}
