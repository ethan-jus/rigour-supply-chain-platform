package com.rigour.order.application.service;

import com.rigour.order.api.v1.model.OrderCollectionSourceView;
import com.rigour.order.api.v1.model.OrderCommissionSourceLineView;
import com.rigour.order.api.v1.model.OrderDeliveryCostSourceView;
import com.rigour.order.api.v1.model.OrderPayrollBatchQuery;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.order.application.port.out.OrderCostSourceStore;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

@Service
public final class OrderCostSourceService {
    public List<com.rigour.order.api.v1.model.OrderCityCollectionSourceView> cityCollections(
            String city, LocalDate from, LocalDate to) {
        String tenant = tenant("order:payroll:source-read");
        if (city == null
                || city.isBlank()
                || city.length() > 64
                || from == null
                || to == null
                || to.isBefore(from)
                || java.time.temporal.ChronoUnit.DAYS.between(from, to) > 31)
            throw new com.rigour.shared.core.exception.BusinessException(
                    com.rigour.shared.core.api.ErrorCode.BAD_REQUEST, "城市或核算期间无效", List.of());
        return store.cityCollections(tenant, city, from, to);
    }

    public List<OrderCollectionSourceView> collections(
            String employee, LocalDate from, LocalDate to) {
        String tenant = tenant("order:payroll:source-read");
        if (employee == null
                || employee.isBlank()
                || from == null
                || to == null
                || to.isBefore(from)
                || java.time.temporal.ChronoUnit.DAYS.between(from, to) > 31)
            throw new IllegalArgumentException("核算期间无效");
        return store.collections(tenant, employee, from, to);
    }

    private final OrderCostSourceStore store;

    public OrderCostSourceService(OrderCostSourceStore store) {
        this.store = store;
    }

    private String tenant(String permission) {
        var a = AuthorizationContext.requireCurrent();
        if (a.tenantId() == null || !"SERVICE".equals(a.principalScope()))
            throw new AuthorizationDeniedException(permission);
        AuthorizationContext.requirePermission(permission);
        return a.tenantId().toString();
    }

    public List<OrderDeliveryCostSourceView> deliveries(String keyword, List<Long> ids) {
        if (ids != null && ids.size() > 100) throw new IllegalArgumentException("最多100张来源单据");
        return store.deliveries(
                tenant("order:cost:source-read"), keyword, ids == null ? List.of() : ids);
    }

    public List<OrderCommissionSourceLineView> commissions(
            String employeeCode, String cityCode, LocalDate through) {
        if (((employeeCode == null || employeeCode.isBlank())
                        == (cityCode == null || cityCode.isBlank()))
                || through == null) throw new IllegalArgumentException("请选择员工或城市之一，并提供核算日期");
        return store.commissions(
                tenant("order:payroll:source-read"), employeeCode, cityCode, through);
    }

    public List<com.rigour.order.api.v1.model.OrderPayrollLineView> payrollLines(
            String employeeCode, String cityCode, LocalDate through) {
        if (((employeeCode == null || employeeCode.isBlank())
                        == (cityCode == null || cityCode.isBlank()))
                || through == null) throw new IllegalArgumentException("请选择员工或城市之一，并提供核算日期");
        return store.payrollLines(
                tenant("order:payroll:source-read"), employeeCode, cityCode, through);
    }

    public List<OrderPayrollSettlementView> payrollSettlements(
            String employeeCode, LocalDate from, LocalDate to) {
        String tenant = tenant("order:payroll:source-read");
        if (employeeCode == null
                || employeeCode.isBlank()
                || employeeCode.length() > 50
                || from == null
                || to == null
                || to.isBefore(from)
                || ChronoUnit.DAYS.between(from, to) > 365) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "员工或回款核算期间无效", List.of());
        }
        return store.payrollSettlements(tenant, employeeCode.trim(), from, to);
    }

    public Map<String, List<OrderPayrollLineView>> payrollLinesBatch(OrderPayrollBatchQuery query) {
        String tenant = tenant("order:payroll:source-read");
        var employees = payrollBatchEmployees(query);
        var historical = query.historicalOrderIds() == null ? List.<Long>of() : query.historicalOrderIds();
        if (historical.size() > 10000 || historical.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "历史订单编号或数量无效", List.of());
        }
        return store.payrollLinesBatch(tenant, employees, query.from(), query.to(),
                historical.stream().distinct().toList());
    }

    public Map<String, List<OrderPayrollSettlementView>> payrollSettlementsBatch(OrderPayrollBatchQuery query) {
        String tenant = tenant("order:payroll:source-read");
        return store.payrollSettlementsBatch(tenant, payrollBatchEmployees(query), query.from(), query.to());
    }

    private static List<String> payrollBatchEmployees(OrderPayrollBatchQuery query) {
        if (query == null || query.employeeCodes() == null || query.employeeCodes().isEmpty()
                || query.employeeCodes().size() > 50
                || query.employeeCodes().stream().anyMatch(code -> code == null || code.isBlank() || code.length() > 50)
                || query.from() == null || query.to() == null || query.to().isBefore(query.from())
                || ChronoUnit.DAYS.between(query.from(), query.to()) > 31) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "批量核算人员或期间无效", List.of());
        }
        return query.employeeCodes().stream().map(String::trim).distinct().toList();
    }

    public List<OrderDeliveryCostSourceView> deliveries(
            String keyword, List<Long> ids, String city, int begin, String action) {
        if (action == null) return deliveries(keyword, ids);
        if (!java.util.Set.of(
                        "order:logistics-cost:read",
                        "order:logistics-cost:write",
                        "order:logistics-cost:confirm",
                        "order:logistics-cost:void")
                .contains(action)) throw new AuthorizationDeniedException(action);
        var caller = AuthorizationContext.requireCurrent();
        AuthorizationContext.requirePermission(action);
        if (caller.tenantId() == null) throw new AuthorizationDeniedException(action);
        if (keyword == null
                || keyword.length() > 200
                || city != null && city.length() > 64
                || begin < 0
                || begin > 100000
                || ids != null && ids.size() > 100) throw new IllegalArgumentException("来源查询参数无效");
        return store.deliveries(
                caller.tenantId().toString(),
                keyword,
                ids == null ? List.of() : ids,
                city,
                begin,
                action);
    }
}
