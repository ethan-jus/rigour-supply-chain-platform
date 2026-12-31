package com.rigour.order.application.port.out;

import com.rigour.merchant.api.v1.model.SourceLink.*;
import java.math.BigDecimal;
import java.util.List;

public interface StoreRehearsal {
    record Order(long id, String number, String customerId, String code, Long at, String bucket,
                 BigDecimal payable, BigDecimal paid, BigDecimal unpaid, String employee, String department,
                 Integer shipments, Integer refunds, BigDecimal refunded, Integer funds) {}
    record Payment(long id, long orderId, String number, String status, BigDecimal amount,
                   String employee, boolean department) {}
    record Snapshot(List<Order> orders, List<Payment> payments, Integer unallocatedFunds) {}

    List<OrderDates> orderDates(String tenant);
    List<History> history(String tenant, String region);
    List<History> linked(String tenant, Long storeId, String code);
    Snapshot read(String tenant, Directory directory);

    interface Evidence {
        Directory directory();
        Basis basis(FactIds ids);
    }
}
