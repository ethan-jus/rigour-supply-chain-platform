package com.rigour.order.infrastructure.persistence.repository;

import static com.rigour.order.infrastructure.persistence.repository.MybatisPlusSalesOrderRepository.reductionTime;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.rigour.order.infrastructure.persistence.entity.InternalSalesOrderEntity;
import com.rigour.shared.core.exception.BusinessException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class OrderSettlementReductionTest {
    private final Instant change = Instant.parse("2026-11-30T16:00:00Z");

    @Test
    void onlyActualReductionOfAnOpenOrderSetsTheFloor() {
        var order = new InternalSalesOrderEntity();
        order.setPayableAmount(BigDecimal.TEN);
        order.setPaymentStatusCode("PARTIAL_PAID");
        var at = reductionTime(order, BigDecimal.ONE, change);
        assertThat(at).isEqualTo(LocalDateTime.of(2026, 11, 30, 16, 0));
        order.setSettlementNotBefore(at);
        assertThat(reductionTime(order, BigDecimal.TEN, change.plusSeconds(30))).isNull();
        assertThat(reductionTime(order, BigDecimal.ZERO, change)).isNull();
        assertThatThrownBy(() -> reductionTime(order, BigDecimal.ONE, null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> reductionTime(order, BigDecimal.ONE, change.minusSeconds(1)))
                .isInstanceOf(BusinessException.class);
        order.setPaymentStatusCode("PAID");
        assertThat(reductionTime(order, BigDecimal.ONE, change.plusSeconds(60))).isNull();
        order.setPaymentStatusCode("PARTIAL_PAID");
        order.setOrderStatusCode("CANCELLED");
        assertThat(reductionTime(order, BigDecimal.ONE, change)).isNull();
    }
}
