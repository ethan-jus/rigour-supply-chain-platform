package com.rigour.order.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.rigour.order.api.v1.model.OrderCollectionSourceView;
import com.rigour.order.api.v1.model.OrderCommissionSourceLineView;
import com.rigour.order.api.v1.model.OrderDeliveryCostSourceView;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.order.application.port.out.OrderCostSourceStore;
import com.rigour.order.infrastructure.persistence.entity.InternalSalesOrderEntity;
import com.rigour.order.infrastructure.persistence.mapper.OrderCostSourceMapper;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

@Repository
public class MybatisPlusOrderCostSourceRepository implements OrderCostSourceStore {
    private static final int PAYROLL_SOURCE_LIMIT = 20000;
    private static final int PAYROLL_BATCH_SOURCE_LIMIT = 60000;
    private static final int ORDER_PRODUCT_BATCH_SIZE = 1000;
    private final OrderCostSourceMapper mapper;
    private final LogisticsWarehouseDataScope scope;

    public MybatisPlusOrderCostSourceRepository(
            OrderCostSourceMapper mapper, LogisticsWarehouseDataScope scope) {
        this.mapper = mapper;
        this.scope = scope;
    }

    @Override
    public List<OrderCollectionSourceView> collections(
            String tenant, String employee, LocalDate from, LocalDate to) {
        return mapper.collections(
                tenant,
                employee,
                from.atStartOfDay().minusHours(8),
                to.plusDays(1).atStartOfDay().minusHours(8));
    }

    @Override
    @Transactional(readOnly = true)
    public List<com.rigour.order.api.v1.model.OrderCityCollectionSourceView> cityCollections(
            String tenant, String city, LocalDate from, LocalDate to) {
        var rows =
                mapper.cityCollections(
                        tenant,
                        city,
                        from.atStartOfDay().minusHours(8),
                        to.plusDays(1).atStartOfDay().minusHours(8));
        if (rows.size() > 20000)
            throw new com.rigour.shared.core.exception.BusinessException(
                    com.rigour.shared.core.api.ErrorCode.BAD_REQUEST,
                    "城市结清业绩来源超过上限，请分期核对",
                    List.of());
        return rows;
    }

    @Override
    public List<OrderDeliveryCostSourceView> deliveries(
            String tenant, String keyword, List<Long> ids) {
        return deliveries(tenant, keyword, ids, null, 0, null);
    }

    public List<OrderDeliveryCostSourceView> deliveries(
            String tenant, String keyword, List<Long> ids, String city, int begin, String action) {
        var q =
                new QueryWrapper<InternalSalesOrderEntity>()
                        .eq("o.tenant_id", tenant)
                        .eq("o.deleted", 0)
                        .notIn("o.order_status_code", "DRAFT", "CANCELLED", "DELETED");
        // 导入订单可能尚未关联仓库。仍执行原仓库范围：指定仓库角色不会匹配 NULL，
        // 全仓角色可选择后在费用中补录实际仓库，不回写销售订单。
        q.eq(city != null && !city.isBlank(), "o.region_code", city);
        if (action != null) {
            var predicate = scope.predicate(action, "o.selected_warehouse_id");
            MybatisPlusOrderLogisticsCostRepository.bind(q, predicate.sql(), predicate.args());
            scope.applyCity(q, action, "o.region_code");
        }
        if (ids.isEmpty())
            q.and(
                    w ->
                            w.like("o.order_no", keyword)
                                    .or()
                                    .like("o.customer_name_snapshot", keyword)
                                    .or()
                                    .like("o.source_order_no", keyword));
        else q.in("o.id", ids);
        return mapper.deliveries(
                q.orderByDesc("o.id")
                        .last(ids.isEmpty() ? "LIMIT 50 OFFSET " + begin : "LIMIT 100"));
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderCommissionSourceLineView> commissions(
            String tenant, String employee, String city, LocalDate through) {
        var rows =
                mapper.commissions(
                        tenant, employee, city, through.plusDays(1).atStartOfDay().minusHours(8));
        if (rows.size() > 20000) throw new IllegalStateException("提成来源超过上限，请分期核对");
        return rows;
    }

    @Override
    @Transactional(readOnly = true)
    public List<com.rigour.order.api.v1.model.OrderPayrollLineView> payrollLines(
            String tenant, String employee, String city, LocalDate through) {
        var rows =
                mapper.payrollLines(
                        tenant, employee, city, through.plusDays(1).atStartOfDay().minusHours(8));
        if (rows.size() > 20000) throw new IllegalStateException("付清订单来源超过上限，请分期核对");
        return rows;
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderPayrollSettlementView> payrollSettlements(
            String tenant, String employee, LocalDate from, LocalDate to) {
        var settlements =
                mapper.payrollSettlements(
                        tenant, employee, from.atStartOfDay().minusHours(8),
                        to.plusDays(1).atStartOfDay().minusHours(8));
        requireSourceLimit(settlements.size(), PAYROLL_SOURCE_LIMIT, "回款核算来源超过上限，请分期核对");
        var products = settlementProducts(tenant, settlements, PAYROLL_SOURCE_LIMIT);
        return settlements.stream().map(row -> settlementView(row, products)).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, List<OrderPayrollLineView>> payrollLinesBatch(
            String tenant, List<String> employees, LocalDate from, LocalDate to, List<Long> historicalOrderIds) {
        var rows = mapper.queryPayrollLines(tenant, null, null, employees, historicalOrderIds,
                from.atStartOfDay().minusHours(8), to.plusDays(1).atStartOfDay().minusHours(8),
                PAYROLL_BATCH_SOURCE_LIMIT + 1);
        return groupedPayrollRows(employees, rows, OrderPayrollLineView::employeeCode,
                "付清订单来源超过上限，请缩小导出范围");
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, List<OrderPayrollSettlementView>> payrollSettlementsBatch(
            String tenant, List<String> employees, LocalDate from, LocalDate to) {
        var rows = mapper.queryPayrollSettlements(tenant, employees,
                from.atStartOfDay().minusHours(8), to.plusDays(1).atStartOfDay().minusHours(8),
                PAYROLL_BATCH_SOURCE_LIMIT + 1);
        var grouped = groupedPayrollRows(employees, rows, OrderCostSourceMapper.PayrollSettlement::requestedEmployeeCode,
                "回款核算来源超过上限，请缩小导出范围");
        var products = settlementProducts(tenant, rows, PAYROLL_BATCH_SOURCE_LIMIT);
        Map<String, List<OrderPayrollSettlementView>> result = new LinkedHashMap<>();
        grouped.forEach((employee, settlements) -> {
            var views = settlements.stream().map(row -> settlementView(row, products)).toList();
            requireSourceLimit(views.stream().mapToInt(view -> view.lines().size()).sum(),
                    PAYROLL_SOURCE_LIMIT, "回款核算来源超过上限，请缩小导出范围");
            result.put(employee, views);
        });
        return result;
    }

    private static <T> Map<String, List<T>> groupedPayrollRows(
            List<String> employees, List<T> rows, Function<T, String> employeeOf, String limitMessage) {
        requireSourceLimit(rows.size(), PAYROLL_BATCH_SOURCE_LIMIT, limitMessage);
        Map<String, List<T>> grouped = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var row : rows) grouped.computeIfAbsent(employeeOf.apply(row), ignored -> new ArrayList<>()).add(row);
        Map<String, List<T>> result = new LinkedHashMap<>();
        for (var employee : employees) {
            var selected = grouped.getOrDefault(employee, List.of());
            requireSourceLimit(selected.size(), PAYROLL_SOURCE_LIMIT, limitMessage);
            result.put(employee, List.copyOf(selected));
        }
        return result;
    }

    private Map<Long, List<OrderPayrollSettlementView.ProductLine>> settlementProducts(
            String tenant, List<OrderCostSourceMapper.PayrollSettlement> settlements, int limit) {
        var ids = settlements.stream().map(OrderCostSourceMapper.PayrollSettlement::orderId).distinct().toList();
        Map<Long, List<OrderPayrollSettlementView.ProductLine>> linesByOrder = new HashMap<>();
        int total = 0;
        for (int begin = 0; begin < ids.size(); begin += ORDER_PRODUCT_BATCH_SIZE) {
            var products = mapper.payrollProductLines(tenant,
                    ids.subList(begin, Math.min(begin + ORDER_PRODUCT_BATCH_SIZE, ids.size())), limit - total + 1);
            total += products.size();
            requireSourceLimit(total, limit, "回款核算商品来源超过上限，请缩小导出范围");
            for (var product : products) {
                linesByOrder.computeIfAbsent(product.orderId(), ignored -> new ArrayList<>())
                        .add(new OrderPayrollSettlementView.ProductLine(
                                product.lineId(), product.productId(), product.productVariantId(),
                                product.productName(), product.unit(), product.quantity(), product.lineAmount()));
            }
        }
        linesByOrder.replaceAll((id, rows) -> List.copyOf(rows));
        return linesByOrder;
    }

    // 商品行金额作为分摊权重。件数按累计份额取整后相减，跨员工分页也不会多算尾差。
    private static BigDecimal quantityShare(BigDecimal quantity, OrderCostSourceMapper.PayrollSettlement row) {
        if (quantity == null || row.wholeAmount().compareTo(row.orderAmount()) == 0) return quantity;
        var before = row.throughShare().subtract(row.orderAmount());
        int scale = Math.max(6, quantity.scale());
        return quantity.multiply(row.throughShare()).divide(row.wholeAmount(), scale, RoundingMode.HALF_UP)
                .subtract(quantity.multiply(before).divide(row.wholeAmount(), scale, RoundingMode.HALF_UP));
    }

    private static OrderPayrollSettlementView settlementView(OrderCostSourceMapper.PayrollSettlement settlement,
            Map<Long, List<OrderPayrollSettlementView.ProductLine>> linesByOrder) {
        return new OrderPayrollSettlementView(
                Long.toString(settlement.orderId()), settlement.orderNo(), settlement.originalEmployeeCode(),
                settlement.paymentId(), settlement.paymentNo(), settlement.paymentOwnerCode(),
                settlement.paymentOwnerName(), settlement.paymentOwnerEvidence(),
                settlement.fullyPaidDate(), settlement.actualCashDate(), settlement.orderAmount(),
                settlement.refundedAmount(), settlement.qualityStatus(),
                linesByOrder.getOrDefault(settlement.orderId(), List.of()).stream()
                        .map(line -> new OrderPayrollSettlementView.ProductLine(line.lineId(), line.productId(),
                                line.productVariantId(), line.productName(), line.unit(),
                                quantityShare(line.quantity(), settlement), line.lineAmount())).toList(),
                settlement.orderCityCode(),
                settlement.orderDate(), settlement.originalDepartmentId(), settlement.verifiedPaidAmount(),
                settlement.orderAtUtc(), settlement.bookedEmployeeCode(), settlement.settlementMethod(),
                settlement.returnNos(), settlement.reversalNos(), settlement.refundNos());
    }

    private static void requireSourceLimit(int count, int limit, String message) {
        if (count > limit) throw new BusinessException(ErrorCode.BAD_REQUEST, message, List.of());
    }
}
