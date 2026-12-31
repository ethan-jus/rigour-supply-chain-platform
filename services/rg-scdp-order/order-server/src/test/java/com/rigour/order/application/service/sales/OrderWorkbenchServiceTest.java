package com.rigour.order.application.service.sales;

import com.rigour.order.application.port.out.OrderWorkbenchStore;
import com.rigour.shared.context.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrderWorkbenchServiceTest {
    OrderWorkbenchStore store = mock(OrderWorkbenchStore.class);
    com.rigour.order.application.port.out.EmployeeBusinessTargetClient targets = mock(com.rigour.order.application.port.out.EmployeeBusinessTargetClient.class);
    Clock clock = Clock.fixed(Instant.parse("2026-11-29T16:00:00Z"), ZoneOffset.UTC);
    OrderWorkbenchService service = new OrderWorkbenchService(store, targets, clock);
    UUID tenant = UUID.randomUUID();
    LocalDate from = LocalDate.of(2026,11,1), to = LocalDate.of(2026,11,30);
    void caller(String... permissions) {
        var user = UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(permissions)));
    }
    private com.rigour.order.application.port.out.EmployeeBusinessTargetClient.Targets businessTargets(String sales, String receipts) {
        return new com.rigour.order.application.port.out.EmployeeBusinessTargetClient.Targets(new java.math.BigDecimal(sales), new java.math.BigDecimal(receipts));
    }
    @AfterEach void clear() { TestAuthorizationContext.clear(); }
    @Test void blocksOutsideHistoryBeforeQueryingOrdersTargetsOrCustomerCohorts() {
        caller("order:read", "order:payment:read");
        var bad = com.rigour.shared.core.exception.BusinessException.class;
        var early = LocalDate.of(2025,12,31);
        assertThatThrownBy(() -> service.summary("self",early,to)).isInstanceOf(bad);
        assertThatThrownBy(() -> service.performance("self",from,to.plusDays(1))).isInstanceOf(bad);
        assertThatThrownBy(() -> service.details("self","orders",early,to,0,20)).isInstanceOf(bad);
        assertThatThrownBy(() -> service.customerSummary("self",from,to.plusDays(1))).isInstanceOf(bad);
        assertThatThrownBy(() -> service.customers("self","NEW",early,to,"",0,20)).isInstanceOf(bad);
        verifyNoInteractions(store,targets);
        service.details("self","orders",LocalDate.of(2026,1,1),to,0,20);
        verify(store).details(tenant.toString(),"self","order:read","orders",
                Instant.parse("2025-12-31T16:00:00Z"),Instant.parse("2026-11-30T16:00:00Z"),0,20);
    }
    @Test void receiptRequiresReceiptPermissionAndDateWindowIsChinaHalfOpen() {
        caller("order:read");
        assertThatThrownBy(() -> service.details("self","receipts",from,to,0,20)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
        caller("order:payment:read"); service.details("self","receipts",from,to,0,20);
        verify(store).details(tenant.toString(),"self","order:payment:read","receipts",
                Instant.parse("2026-10-31T16:00:00Z"),Instant.parse("2026-11-30T16:00:00Z"),0,20);
    }
    @Test void cashSummaryIsOwnerOnlyAndDoesNotReadHrTargetsOrCustomerRows() {
        caller("order:read");
        assertThatThrownBy(() -> service.details("self","receipts",from,to,0,1,true))
                .isInstanceOf(AuthorizationDeniedException.class);
        caller("order:read","order:payment:read");
        var bad=com.rigour.shared.core.exception.BusinessException.class;
        assertThatThrownBy(() -> service.details("self","receipts",from,to,0,0,true)).isInstanceOf(bad);
        assertThatThrownBy(() -> service.details("self","receipts",from,to,1,1,true)).isInstanceOf(bad);
        assertThatThrownBy(() -> service.details("self","orders",from,to,0,1,true)).isInstanceOf(bad);
        assertThatThrownBy(() -> service.details("self","receipts",from,to.plusDays(1),0,1,true)).isInstanceOf(bad);
        verifyNoInteractions(store,targets);
        doThrow(new AuthorizationDeniedException("self")).when(store).requireSelf("other","order:payment:read");
        for (boolean compact : new boolean[]{true,false}) {
            assertThatThrownBy(() -> service.details("other","receipts",from,to,0,1,compact))
                    .isInstanceOf(AuthorizationDeniedException.class);
        }
        verify(store, never()).details(anyString(),anyString(),anyString(),anyString(),any(),any(),anyInt(),anyInt());
        service.details(" self ","receipts",from,to,0,1,true);
        verify(store).requireSelf("self","order:payment:read");
        verify(store).details(tenant.toString(),"self","order:payment:read","receipts",
                Instant.parse("2026-10-31T16:00:00Z"),Instant.parse("2026-11-30T16:00:00Z"),0,0);
        verifyNoInteractions(targets);
    }
    @Test void badRangeAndPagingCannotReachStore() {
        caller("order:read");
        assertThatThrownBy(() -> service.details("self","orders",to,from,0,20)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        assertThatThrownBy(() -> service.details("self","orders",from,to,0,1000)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        assertThatThrownBy(() -> service.details("","orders",from,to,0,20)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        verifyNoInteractions(store);
    }
    @Test void performanceUsesMonthlyHrTargetAndRejectsAnotherEmployeesTarget() {
        caller("order:payment:read");
        var page = new OrderWorkbenchStore.Totals(2, new java.math.BigDecimal("300"));
        when(store.performanceTotals(anyString(), eq("self"), anyString(), any(), any())).thenReturn(page);
        when(targets.values(tenant.toString(), "self", "2026-11", "2026-11")).thenReturn(businessTargets("40000", "20000"));
        var result = service.performance("self", from, to);
        assertThat(result.completedAmount()).isEqualByComparingTo("300");
        assertThat(result.targetAmount()).isEqualByComparingTo("20000");
        verify(store).requireSelf("self", "order:payment:read");
        verify(store, never()).details(anyString(), anyString(), anyString(), anyString(), any(), any(), anyInt(), anyInt());
        when(targets.values(tenant.toString(), "self", "2026-11", "2026-11")).thenReturn(businessTargets("45000", "25000"));
        assertThat(service.performance("self", from, to).targetAmount()).isEqualByComparingTo("25000");
        doThrow(new AuthorizationDeniedException("own")).when(store).requireSelf("other", "order:payment:read");
        assertThatThrownBy(() -> service.performance("other", from, to)).isInstanceOf(AuthorizationDeniedException.class);
        verify(targets, never()).values(anyString(), eq("other"), anyString(), anyString());
        caller("order:read");
        assertThatThrownBy(() -> service.performance("self", from, to)).isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test void summaryUsesDedicatedAggregateAndValidatesBeforeAccess() {
        caller("order:read");
        var aggregate = new com.rigour.order.api.v1.OrderWorkbenchApi.Summary(new java.math.BigDecimal("300"), 2, new java.math.BigDecimal("50"), 1, 0, null, null);
        when(store.summary(anyString(), eq("self"), anyString(), any(), any())).thenReturn(aggregate);
        when(targets.values(tenant.toString(), "self", "2026-11", "2026-11")).thenReturn(businessTargets("40000", "20000"));
        var result = service.summary(" self ", from, to);
        assertThat(result.tradeAmount()).isEqualByComparingTo("300");
        assertThat(result.pendingAmount()).isEqualByComparingTo("50");
        assertThat(result.salesTargetAmount()).isEqualByComparingTo("40000");
        verify(store).requireSelf("self", "order:read");
        when(targets.values(tenant.toString(), "self", "2026-11", "2026-11")).thenReturn(businessTargets("45000", "25000"));
        assertThat(service.summary("self", from, to).salesTargetAmount()).isEqualByComparingTo("45000");
        doThrow(new AuthorizationDeniedException("own")).when(store).requireSelf("other", "order:read");
        assertThatThrownBy(() -> service.summary("other", from, to)).isInstanceOf(AuthorizationDeniedException.class);
        verify(targets, never()).values(anyString(), eq("other"), anyString(), anyString());
        verify(store, times(2)).summary(tenant.toString(), "self", "order:read",
                Instant.parse("2026-10-31T16:00:00Z"), Instant.parse("2026-11-30T16:00:00Z"));
        verify(store, never()).details(anyString(), anyString(), anyString(), anyString(), any(), any(), anyInt(), anyInt());
        assertThatThrownBy(() -> service.summary("self", to, from)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        caller();
        assertThatThrownBy(() -> service.summary("self", from, to)).isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test void customerMetricsUseOrderMenuPermissionAndValidateAllFiltersBeforeQuerying() {
        caller("crm:pool:private-read");
        assertThatThrownBy(() -> service.customerSummary("self",from,to)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.customers("self","NEW",from,to,"",0,20)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.customerOrders("self","C1",0,20)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
        caller("order:read");
        service.customerSummary(" self ",from,to);
        verify(store).customerSummary(eq(tenant.toString()),eq("self"),any(),any());
        service.customers("self","RETURNING",from,to," 台球 ",0,20);
        verify(store).customers(eq(tenant.toString()),eq("self"),eq("RETURNING"),any(),any(),eq("台球"),eq(0),eq(20));
        service.customerOrders("self","C1",0,20);
        verify(store).customerOrders(tenant.toString(),"self","C1",0,20);
        clearInvocations(store);
        assertThatThrownBy(() -> service.customers("self","INVALID",from,to,"",0,20)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        assertThatThrownBy(() -> service.customerOrders("self","C1 OR 1=1",0,20)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        assertThatThrownBy(() -> service.customerOrders("self","C1",-1,20)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        verifyNoInteractions(store);
    }
}
