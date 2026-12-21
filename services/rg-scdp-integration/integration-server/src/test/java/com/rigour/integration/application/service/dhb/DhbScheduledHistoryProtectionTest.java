package com.rigour.integration.application.service.dhb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.integration.application.port.out.*;
import com.rigour.shared.context.CallerIdentity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

class DhbScheduledHistoryProtectionTest {
    @ParameterizedTest
    @ValueSource(strings = {"order", "payment"})
    void historicalBusinessDateIsExcludedBeforeAnyWriteEvenIfOperationIsAfterCutover(String object)
            throws Exception {
        var tenant = UUID.randomUUID();
        var actor =
                new CallerIdentity(
                        "SERVICE",
                        UUID.randomUUID(),
                        tenant,
                        null,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of("DHB_PROTECT_HISTORY"),
                        Set.of());
        var task =
                new DhbSyncStore.SyncTaskContext(
                        tenant,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "orders",
                        "ORDER",
                        "ACTIVE",
                        "https://example.test",
                        "test",
                        "ACTIVE",
                        100,
                        1,
                        0,
                        true);
        var store = mock(DhbSyncStore.class);
        var client = mock(DhbClient.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        when(projection.syncReceiptVouchers(any(), any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED",null,null));
        when(projection.syncHistoricalPaymentStatus(any(), any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED", null, null));
        var hr = mock(HrDhbStaffSyncClient.class);
        var service = new DhbOrderSyncService(store, client, projection, hr);
        var old = Instant.parse("2026-09-02T16:00:00Z");
        var operation = Instant.parse("2026-09-23T08:00:00Z");
        java.lang.reflect.Method method;
        Object outcome;
        if (object.equals("order")) {
            var data =
                    new DhbClient.OrderSummary(
                            "D1",
                            "D1",
                            "cancelled",
                            BigDecimal.ONE,
                            operation,
                            operation,
                            null,
                            null,
                            Map.of("OrderDate", old.getEpochSecond()));
            method =
                    DhbOrderSyncService.class.getDeclaredMethod(
                            "projectOrder",
                            CallerIdentity.class,
                            DhbSyncStore.SyncTaskContext.class,
                            UUID.class,
                            DhbClient.OrderSummary.class,
                            Map.class,
                            Map.class);
            method.setAccessible(true);
            outcome =
                    method.invoke(
                            service,
                            actor,
                            task,
                            UUID.randomUUID(),
                            data,
                            new HashMap<>(),
                            new HashMap<>());
        } else {
            var data =
                    new DhbClient.Payment(
                            "P1",
                            "P1",
                            null,
                            "D1",
                            null,
                            null,
                            null,
                            null,
                            BigDecimal.ONE,
                            "cancelled",
                            old,
                            operation,
                            operation,
                            null,
                            null,
                            null,
                            null,
                            null,
                            Map.of());
            method =
                    DhbOrderSyncService.class.getDeclaredMethod(
                            "projectPayment",
                            CallerIdentity.class,
                            DhbSyncStore.SyncTaskContext.class,
                            UUID.class,
                            DhbClient.Payment.class);
            method.setAccessible(true);
            outcome = method.invoke(service, actor, task, UUID.randomUUID(), data);
        }
        assertThat(outcome).isEqualTo(DhbOrderSyncService.ProjectionOutcome.DUPLICATE);
        // 历史订单先只读检查关联；未关联订单和历史收款仍不得发生任何写入。
        if (object.equals("order")) {
            verify(store).findActiveMapping(tenant, task.connectorId(), "SALES_ORDER", "D1");
            verify(projection).knownSourceOrders(argThat(c -> tenant.equals(c.tenantId())
                    && "SERVICE".equals(c.principalScope())), eq(task.connectorId()), eq("D1"));
        }
        if (object.equals("payment")) verify(store).resolveProjectionIssues(tenant, actor.userId(), "FUND_PAYMENT", "P1");
        verifyNoMoreInteractions(store);
        if (object.equals("payment")) verify(projection).syncHistoricalPaymentStatus(any(), argThat(c -> "P1".equals(c.sourcePaymentNo()) && "CANCELLED".equals(c.sourceStatus())));
        if (object.equals("payment")) verify(projection).syncReceiptVouchers(any(), argThat(c -> c.sourceStatus().equals("CANCELLED") && c.objectKeys().isEmpty()));
        verifyNoMoreInteractions(projection);
        verifyNoInteractions(client, hr);
    }
    @ParameterizedTest
    @ValueSource(strings = {"SYNCED", "HISTORY_REVIEW", "SOURCE_CHANGED_REVIEW", "STALE", "MANUAL_PROTECTED", "ORDER_CANCELLED"})
    void historicalReceiptUsesStatusOnlyEndpointAndRetainsUnresolvedWork(String state) throws Exception {
        var tenant = UUID.randomUUID();
        var actor = new CallerIdentity("SERVICE", UUID.randomUUID(), tenant, null, null,
                UUID.randomUUID(), 0, 0, 0, Set.of("DHB_PROTECT_HISTORY"), Set.of());
        var task = new DhbSyncStore.SyncTaskContext(tenant, UUID.randomUUID(), UUID.randomUUID(),
                "orders", "ORDER", "ACTIVE", "https://example.test", "test", "ACTIVE", 100, 1, 0, true);
        var store = mock(DhbSyncStore.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(store, mock(DhbClient.class), projection, mock(HrDhbStaffSyncClient.class));
        var old = Instant.parse("2026-08-30T16:00:00Z");
        var updated = Instant.parse("2026-09-24T05:10:50Z");
        var data = new DhbClient.Receipt("R1", "R1", "D1", null, null, null, null, new BigDecimal("702"),
                "pend_receipted", old, old, updated, null, null, null, null, null, Map.of());
        var raw = new DhbSyncStore.RawObjectPersistResult(UUID.randomUUID(), "hash", true);
        when(store.persistRawObject(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(raw);
        when(projection.syncHistoricalReceiptStatus(any(), any()))
                .thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake(state, null, "review"));
        var method = DhbOrderSyncService.class.getDeclaredMethod("projectReceipt", CallerIdentity.class,
                DhbSyncStore.SyncTaskContext.class, UUID.class, DhbClient.Receipt.class);
        method.setAccessible(true);
        var result = method.invoke(service, actor, task, UUID.randomUUID(), data);
        assertThat(result).isEqualTo(switch (state) {
            case "SYNCED", "MANUAL_PROTECTED", "ORDER_CANCELLED" -> DhbOrderSyncService.ProjectionOutcome.ACCEPTED;
            case "STALE" -> DhbOrderSyncService.ProjectionOutcome.DUPLICATE;
            case "SOURCE_CHANGED_REVIEW" -> DhbOrderSyncService.ProjectionOutcome.MANUAL_RECEIPT_REVIEW;
            default -> DhbOrderSyncService.ProjectionOutcome.REJECTED;
        });
        verify(projection).syncHistoricalReceiptStatus(any(), argThat(c -> "CONFIRMED".equals(c.status())
                && old.equals(c.occurredAt()) && updated.equals(c.updatedAt())));
        verify(projection, never()).registerReceipt(any(), any());
        verify(projection, never()).createFundDocument(any(), any());
        verify(projection, never()).updateFundDocument(any(), any(), any());
        if (state.endsWith("REVIEW")) verify(store, never()).markRawProcessed(any(), any());
    }

    @org.junit.jupiter.api.Test
    void refundRedReversalProjectsOnlyFundAndNeverCreatesOrderPayment() throws Exception {
        var tenant = UUID.randomUUID();
        var actor = new CallerIdentity("SERVICE", UUID.randomUUID(), tenant, null, null,
                UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of());
        var task = new DhbSyncStore.SyncTaskContext(tenant, UUID.randomUUID(), UUID.randomUUID(),
                "orders", "ORDER", "ACTIVE", "https://example.test", "test", "ACTIVE", 100, 1, 0, true);
        var store = mock(DhbSyncStore.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(store, mock(DhbClient.class), projection, mock(HrDhbStaffSyncClient.class));
        var time = Instant.parse("2026-09-29T05:10:50Z");
        var data = new DhbClient.Receipt("R1", "R1", null, null, null, null, null, new BigDecimal("1146"),
                "pend_receipted", time, time, time, null, null, null, null, null, Map.of("TypeId", "Refund_Red_Reversal", "IncexpId", "6"));
        var raw = new DhbSyncStore.RawObjectPersistResult(UUID.randomUUID(), "hash", true);
        when(store.persistRawObject(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(raw);
        var fund = mock(com.rigour.order.api.v1.model.FundDocumentDetailView.class);
        when(fund.id()).thenReturn(1L);
        when(fund.documentNo()).thenReturn("F1");
        when(projection.createFundDocument(any(), any())).thenReturn(fund);
        var method = DhbOrderSyncService.class.getDeclaredMethod("projectReceipt", CallerIdentity.class,
                DhbSyncStore.SyncTaskContext.class, UUID.class, DhbClient.Receipt.class);
        method.setAccessible(true);
        assertThat(method.invoke(service, actor, task, UUID.randomUUID(), data)).isEqualTo(DhbOrderSyncService.ProjectionOutcome.ACCEPTED);
        verify(projection).createFundDocument(any(), argThat(c -> "REVERSAL".equals(c.businessTypeCode()) && c.amount().compareTo(new BigDecimal("1146")) == 0));
        verify(projection, never()).registerReceipt(any(), any());
        verify(projection, never()).syncHistoricalReceiptStatus(any(), any());
        verify(projection, never()).createSalesPayment(any(), any());
        verify(store).markRawProcessed(tenant, raw.rawLandingId());
    }

    @org.junit.jupiter.api.Test
    void orderRefundRequiresCompleteConfirmedListAndMatchingCustomer() {
        var client=mock(DhbClient.class);
        var connector=new DhbClient.Connector(UUID.randomUUID(),UUID.randomUUID(),null,null);
        var service=new DhbOrderSyncService(mock(DhbSyncStore.class),client,mock(OrderSalesOrderProjectionClient.class),mock(HrDhbStaffSyncClient.class));
        var page=DhbClient.PageRequest.first(100);
        var payment=new DhbClient.Receipt("R","R","DH","C",null,"13",null,BigDecimal.valueOf(545),
                "pend_receipted",null,null,null,null,null,null,null,null,Map.of("TypeId","Offline"));
        var red=new DhbClient.Receipt("X","X","DH","C",null,"9",null,BigDecimal.valueOf(410),
                "pend_receipted",null,null,null,null,null,null,null,"订单变更生成退款红冲收款单",Map.of("TypeId","Refund_Red_Reversal"));
        var detail=new DhbClient.OrderDetail("DH","finished",BigDecimal.valueOf(680),
                Map.of("ClientNO","C","DiscountTotal","135.00","AccountPaid","135.00"));
        when(client.getOrderContent(connector,"DH")).thenReturn(detail);
        when(client.getReceipts(eq(connector),any())).thenReturn(new DhbClient.Page<>(page,2,List.of(payment,red)));
        var result=service.reversalEvidence(connector,"DH");
        assertThat(result.reversals()).containsEntry("X",BigDecimal.valueOf(410));
        assertThat(result.receipts()).containsOnlyKeys("R");
        assertThat(result.netPaid()).isEqualByComparingTo("135");
        when(client.getOrderContent(connector,"DH")).thenReturn(new DhbClient.OrderDetail("DH","finished",null,
                Map.of("ClientNO","OTHER","DiscountTotal","135.00","AccountPaid","135.00")));
        assertThat(service.reversalEvidence(connector,"DH")).isNull();
        when(client.getOrderContent(connector,"DH")).thenReturn(detail);
        when(client.getReceipts(eq(connector),any())).thenReturn(new DhbClient.Page<>(page,3,List.of(payment,red)));
        assertThat(service.reversalEvidence(connector,"DH")).isNull();
    }

}
