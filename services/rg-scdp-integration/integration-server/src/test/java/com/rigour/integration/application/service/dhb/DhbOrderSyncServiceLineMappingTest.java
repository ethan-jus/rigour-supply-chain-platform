package com.rigour.integration.application.service.dhb;

import com.rigour.integration.application.port.out.DhbClient;
import com.rigour.integration.application.port.out.DhbSyncStore;
import com.rigour.integration.application.port.out.DhbSyncStore.ExternalObjectMapping;
import com.rigour.integration.application.port.out.DhbSyncStore.ManualResolution;
import com.rigour.integration.application.port.out.HrDhbStaffSyncClient;
import com.rigour.integration.application.port.out.OrderSalesOrderProjectionClient;
import com.rigour.integration.application.port.out.ProductMediaStorage;
import com.rigour.order.api.v1.model.FundDocumentCommand;
import com.rigour.order.api.v1.model.SalesOrderCommand;
import com.rigour.order.api.v1.model.SalesOrderDetailView;
import com.rigour.order.api.v1.model.SalesOrderLineCommand;
import com.rigour.order.api.v1.model.SalesOrderLineView;
import com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand;
import com.rigour.order.api.v1.model.SalesShipmentLineCommand;
import com.rigour.settings.client.BusinessDictionaryBatchClient.Observation;
import java.math.BigDecimal;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DhbOrderSyncServiceLineMappingTest {
    @Test void netCreditNeedsOneConfirmedMatchingPaymentAndExactOrderEvidence() {
        var client=mock(DhbClient.class);
        var service=new DhbOrderSyncService(mock(DhbSyncStore.class),client,mock(OrderSalesOrderProjectionClient.class),proxy(HrDhbStaffSyncClient.class));
        var connector=new DhbClient.Connector(UUID.randomUUID(),UUID.randomUUID(),"https://example.test","secret");
        var p=new DhbClient.Payment("P","P","R","D",null,null,null,null,new BigDecimal("810"),"pend_receipted",null,null,null,null,null,null,null,null,Map.of());
        var req=DhbClient.PageRequest.first(100);
        when(client.getPayments(eq(connector),any())).thenReturn(new DhbClient.Page<>(req,1,List.of(p)));
        when(client.getOrderContent(connector,"D")).thenReturn(new DhbClient.OrderDetail("D","finished",new BigDecimal("2090"),
                Map.of("DiscountTotal","810.00","AccountPaid","810.0000")));
        assertThat(service.confirmedAllocation(connector,"D","R",new BigDecimal("2090"))).isEqualTo(p);
        assertThat(service.confirmedAllocation(connector,"D","other",new BigDecimal("2090"))).isNull();
        when(client.getPayments(eq(connector),any())).thenReturn(new DhbClient.Page<>(req,2,List.of(p,p)));
        assertThat(service.confirmedAllocation(connector,"D","R",new BigDecimal("2090"))).isNull();
    }


    @Test
    void deletionRequiresCompleteStableSourceListAndExplicitMissingDetail() throws Exception {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),taskId=UUID.randomUUID();
        var store=mock(DhbSyncStore.class); var client=mock(DhbClient.class); var projection=mock(OrderSalesOrderProjectionClient.class);
        var service=new DhbOrderSyncService(store,client,projection,proxy(HrDhbStaffSyncClient.class));
        var callerMethod=DhbOrderSyncService.class.getDeclaredMethod("orderServiceCaller",UUID.class);callerMethod.setAccessible(true);
        var caller=(com.rigour.shared.context.CallerIdentity)callerMethod.invoke(null,tenant);
        when(store.loadTask(tenant,taskId)).thenReturn(new DhbSyncStore.SyncTaskContext(tenant,taskId,connector,
                "orders","ORDER","ACTIVE","https://example.test","secret","ACTIVE",100,1,0,true));
        when(projection.knownSourceOrders(any(), eq(connector), org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of("EXISTS","MISSING","TEMPORARY"));
        var row=new DhbClient.OrderSummary("EXISTS","EXISTS","finished",BigDecimal.ONE,null,null,null,null,Map.of());
        var request=DhbClient.PageRequest.first(1000);
        when(client.getOrders(any(),any())).thenReturn(new DhbClient.Page<>(request,1001,List.of(row)));
        assertThatThrownBy(()->service.reconcileDeletedOrders(caller,taskId,1,Instant.MAX,x->{})).hasMessageContaining("分页不完整");
        verify(projection,org.mockito.Mockito.never()).cancelSourceOrder(any(),any());
        when(client.getOrders(any(),any())).thenReturn(new DhbClient.Page<>(request,1,List.of(row)));
        when(client.orderMissing(any(),eq("MISSING"))).thenReturn(true);
        when(client.orderMissing(any(),eq("TEMPORARY"))).thenReturn(false);
        when(projection.cancelSourceOrder(any(),any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("DELETED",null,null));
        service.reconcileDeletedOrders(caller,taskId,1,Instant.MAX,x->{});
        verify(projection).cancelSourceOrder(any(),argThat(c->"MISSING".equals(c.sourceNo()) && "DELETED".equals(c.orderStatusCode())
                && c.sourceUpdatedAt()==null && c.evidence().operatorName()==null));
        verify(projection,org.mockito.Mockito.times(2)).knownSourceOrders(any(),eq(connector),org.mockito.ArgumentMatchers.isNull());
        org.mockito.Mockito.verifyNoMoreInteractions(projection);
        org.mockito.Mockito.verify(client,org.mockito.Mockito.never()).orderMissing(any(),eq("EXISTS"));
        var cancelled=new DhbClient.OrderSummary("EXISTS","EXISTS","cancelled",BigDecimal.ONE,null,null,null,null,Map.of());
        when(client.getOrders(any(),any())).thenReturn(new DhbClient.Page<>(request,1,List.of(cancelled)));
        when(projection.inactiveSources(any(),eq(connector))).thenReturn(Map.of(),Map.of("EXISTS","CANCELLED"));
        service.reconcileDeletedOrders(caller,taskId,1,Instant.MAX,x->{});
        service.reconcileDeletedOrders(caller,taskId,1,Instant.MAX,x->{});
        verify(projection,org.mockito.Mockito.times(1)).cancelSourceOrder(any(),argThat(c->"EXISTS".equals(c.sourceNo()) && "CANCELLED".equals(c.orderStatusCode())));
    }

    @Test
    void completeInventoryQueuesAnActiveModernOrderMissingFromBothOrderSources() throws Exception {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), taskId = UUID.randomUUID();
        var store = mock(DhbSyncStore.class);
        var client = mock(DhbClient.class);
        var orders = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(store, client, orders, proxy(HrDhbStaffSyncClient.class));
        var work = mock(com.rigour.integration.application.port.out.DhbIncrementalWorkStore.class);
        var field = DhbOrderSyncService.class.getDeclaredField("incrementalWork");
        field.setAccessible(true);
        field.set(service, work);
        var callerMethod = DhbOrderSyncService.class.getDeclaredMethod("orderServiceCaller", UUID.class);
        callerMethod.setAccessible(true);
        var caller = (com.rigour.shared.context.CallerIdentity) callerMethod.invoke(null, tenant);
        when(store.loadTask(tenant, taskId)).thenReturn(new DhbSyncStore.SyncTaskContext(tenant, taskId,
                connector, "orders", "ORDER", "ACTIVE", "https://example.test", "secret", "ACTIVE", 100, 1, 0, true));
        var date = Instant.parse("2026-12-01T12:00:00Z");
        var missing = new DhbClient.OrderSummary("D1", "D1", "pending", BigDecimal.ONE, date, date, null, null, Map.of());
        var request = DhbClient.PageRequest.first(1000);
        when(client.getOrders(any(), any())).thenReturn(new DhbClient.Page<>(request, 1001, List.of(missing)));
        assertThatThrownBy(() -> service.reconcileDeletedOrders(caller, taskId, 1, Instant.MAX, x -> {})).hasMessageContaining("分页不完整");
        org.mockito.Mockito.verifyNoInteractions(work);
        when(client.getOrders(any(), any())).thenReturn(new DhbClient.Page<>(request, 1, List.of(missing)));
        var future = service.reconcileDeletedOrders(caller, taskId, 1, date.minusSeconds(1), x -> {});
        assertThat(future.message()).contains("进入补拉队列 0 笔", "截止后更新留待下轮 1 笔");
        org.mockito.Mockito.verifyNoInteractions(work);
        var result = service.reconcileDeletedOrders(caller, taskId, 1, date, x -> {});
        assertThat(result.message()).contains("进入补拉队列 1 笔");
        verify(work).requeueStalePendingOrders(eq(tenant), eq(connector), eq(java.util.Set.of("D1")), any());
        verify(work).requeueMissingOrder(eq(tenant), eq(connector), argThat(i -> i.id().equals("D1")), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"listCancelled", "detailCancelled", "zeroSettlement", "zeroSettlementGift", "listDeleted", "detailDeleted"})
    void retainsInactiveSourceWithoutRequiringCustomerOrProductMapping(String scenario) throws Exception {
        boolean zero = scenario.startsWith("zeroSettlement");
        boolean gift = "zeroSettlementGift".equals(scenario);
        boolean cancelledInList = "listCancelled".equals(scenario) || "listDeleted".equals(scenario);
        String terminal = scenario.endsWith("Deleted") ? "DELETED" : "CANCELLED";
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID();
        var store = mock(DhbSyncStore.class);
        var client = mock(DhbClient.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(store, client, projection, proxy(HrDhbStaffSyncClient.class));
        var callerMethod = DhbOrderSyncService.class.getDeclaredMethod("orderServiceCaller", UUID.class);
        callerMethod.setAccessible(true);
        var caller = (com.rigour.shared.context.CallerIdentity) callerMethod.invoke(null, tenant);
        var task = new DhbSyncStore.SyncTaskContext(tenant, UUID.randomUUID(), connector,
                "orders", "ORDER", "ACTIVE", "https://example.test", "secret", "ACTIVE", 100, 1, 0, true);
        var summary = new DhbClient.OrderSummary("D1", "D1", cancelledInList ? terminal : "stockup",
                BigDecimal.ONE, Instant.now(), Instant.now(), null, null, Map.of());
        var raw = new DhbSyncStore.RawObjectPersistResult(UUID.randomUUID(), "hash", true);
        when(store.persistRawObject(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(raw);
        Map<String, Object> content = new HashMap<>(Map.of("DiscountTotal", zero ? "0.0000" : "1.00",
                "OrderTotal", "216", "ClientName", "取消门店", "StaffName", "业务员", "AdminUser", "制单人"));
        if (gift) {
            var sale = new HashMap<>(orderProductRow("SALE", "P1", "SKU1", "2", "108"));
            sale.put("conType", "c"); sale.put("DiscountAmount", "216");
            var present = new HashMap<>(orderProductRow("GIFT", "P1", "SKU1", "1", "108"));
            present.put("conType", "g");
            content.put("body", List.of(sale, present));
            when(store.findActiveMapping(tenant, connector, "PRODUCT_SPU", "P1"))
                    .thenReturn(mapping("PRODUCT_SPU", "P1", "P1", "ERP", "PRODUCT", 10L, "P1"));
            when(store.findActiveMapping(tenant, connector, "PRODUCT_SKU", "P1::SKU1"))
                    .thenReturn(mapping("PRODUCT_SKU", "P1::SKU1", "SKU1", "ERP", "PRODUCT_VARIANT", 11L, "SKU1"));
        }
        when(client.getOrderContent(any(), eq("D1"))).thenReturn(new DhbClient.OrderDetail("D1", zero ? "finished" : terminal,
                BigDecimal.ONE, content));
        when(projection.cancelSourceOrder(any(), any())).thenReturn(
                new com.rigour.order.api.v1.model.HistorySyncModels.Intake(terminal, null, null));
        var method = DhbOrderSyncService.class.getDeclaredMethod("projectOrder",
                com.rigour.shared.context.CallerIdentity.class, DhbSyncStore.SyncTaskContext.class,
                UUID.class, DhbClient.OrderSummary.class, Map.class, Map.class);
        method.setAccessible(true);
        assertThat(method.invoke(service, caller, task, UUID.randomUUID(), summary, new HashMap<>(), new HashMap<>()))
                .isEqualTo(DhbOrderSyncService.ProjectionOutcome.CHANGED);
        verify(projection).cancelSourceOrder(any(), argThat(c -> c.connectorId().equals(connector) && c.sourceNo().equals("D1") && c.orderStatusCode().equals(terminal)
                && c.customerName().equals("取消门店") && c.attribution().ownerEmployeeName().equals("业务员")
                && c.attribution().sourceCreatorName().equals("制单人")
                && (!zero || c.amount().compareTo(new BigDecimal("216")) == 0)
                && (!gift || c.originalLines().size() == 2
                    && c.originalLines().stream().map(l -> l.quantity().multiply(l.unitPrice())).reduce(BigDecimal.ZERO, BigDecimal::add).compareTo(new BigDecimal("216")) == 0
                    && c.originalLines().stream().filter(l -> "GIFT".equals(l.sourceLineId())).allMatch(l -> l.unitPrice().signum() == 0))));
        org.mockito.Mockito.verifyNoMoreInteractions(projection);
        if (cancelledInList) verify(client).getOrderContent(any(), eq("D1"));
        verify(store).markRawProcessed(tenant, raw.rawLandingId());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"deleted", "delete", "removed", "已删除"})
    void explicitDeletionIsDistinctFromCancellation(String status) {
        assertThat(DhbOrderSyncService.inactiveOrderStatus(status, Map.of())).isEqualTo("DELETED");
        assertThat(DhbOrderSyncService.inactiveOrderStatus("finished", Map.of("is_deleted", true))).isEqualTo("DELETED");
        assertThat(DhbOrderSyncService.inactiveOrderStatus("finished", Map.of("deleted", "0"))).isNull();
        assertThat(DhbOrderSyncService.inactiveOrderStatus(null, Map.of())).isNull();
    }

    @Test
    void zeroSettlementRequiresExplicitZeroNotMissingOrNonzeroAmount() {
        var summary = new DhbClient.OrderSummary("D1", "D1", "finished", null, null, null, null, null, Map.of());
        assertThat(DhbOrderSyncService.sourceSettlementAmount(
                new DhbClient.OrderDetail("D1", "finished", BigDecimal.ONE, Map.of("DiscountTotal", "0.0000")), summary)).isZero();
        assertThat(DhbOrderSyncService.sourceSettlementAmount(
                new DhbClient.OrderDetail("D1", "finished", BigDecimal.ZERO, Map.of("DiscountTotal", "222.30")), summary)).isEqualByComparingTo("222.30");
        assertThat(DhbOrderSyncService.sourceSettlementAmount(
                new DhbClient.OrderDetail("D1", "finished", BigDecimal.ZERO, Map.of()), summary)).isZero();
        assertThat(DhbOrderSyncService.sourceSettlementAmount(
                new DhbClient.OrderDetail("D1", "finished", null, Map.of()), summary)).isNull();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false", "false,true", "false,false"})
    void protectedHistoryStillReadsChangesForMappedOrders(boolean mapped, boolean historical) throws Exception {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID();
        var store = mock(DhbSyncStore.class);
        var client = mock(DhbClient.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(store, client, projection, proxy(HrDhbStaffSyncClient.class));
        var caller = new com.rigour.shared.context.CallerIdentity("SERVICE", UUID.randomUUID(), tenant,
                null, null, UUID.randomUUID(), 0, 0, 0, java.util.Set.of("DHB_PROTECT_HISTORY"), java.util.Set.of());
        var task = new DhbSyncStore.SyncTaskContext(tenant, UUID.randomUUID(), connector,
                "orders", "ORDER", "ACTIVE", "https://example.test", "secret", "ACTIVE", 100, 1, 0, true);
        var summary = new DhbClient.OrderSummary("D1", "D1", "finished", BigDecimal.ONE,
                Instant.now(), Instant.now(), null, null, Map.of("OrderDate", "2026-08-20 12:00:00"));
        if (historical) when(projection.knownSourceOrders(any(), eq(connector), eq("D1"))).thenReturn(List.of("D1"));
        if (mapped) when(store.findActiveMapping(tenant, connector, "SALES_ORDER", "D1"))
                .thenReturn(mapping("SALES_ORDER", "D1", "D1", "ORDER", "SALES_ORDER", 1L, "O1"));
        when(client.getOrderContent(any(), eq("D1"))).thenReturn(new DhbClient.OrderDetail("D1", "cancelled", BigDecimal.ONE, Map.of()));
        when(store.persistRawObject(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new DhbSyncStore.RawObjectPersistResult(UUID.randomUUID(), "hash", true));
        when(projection.cancelSourceOrder(any(), any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("CANCELLED", null, null));
        var method = DhbOrderSyncService.class.getDeclaredMethod("projectOrder",
                com.rigour.shared.context.CallerIdentity.class, DhbSyncStore.SyncTaskContext.class,
                UUID.class, DhbClient.OrderSummary.class, Map.class, Map.class);
        method.setAccessible(true);
        assertThat(method.invoke(service, caller, task, UUID.randomUUID(), summary, new HashMap<>(), new HashMap<>()))
                .isEqualTo(mapped || historical ? DhbOrderSyncService.ProjectionOutcome.CHANGED : DhbOrderSyncService.ProjectionOutcome.DUPLICATE);
        verify(client, org.mockito.Mockito.times(mapped || historical ? 1 : 0)).getOrderContent(any(), eq("D1"));
    }

    @Test
    void historyReviewRemainsVisibleWithoutBlockingCheckpointStatus() {
        DhbOrderSyncService.Counts counts = new DhbOrderSyncService.Counts();

        counts.add(DhbOrderSyncService.ProjectionOutcome.REVIEW);

        assertThat(counts.review).isEqualTo(1);
        assertThat(counts.rejected).isZero();
        assertThat(counts.status()).isEqualTo("SUCCEEDED");

        counts.add(DhbOrderSyncService.ProjectionOutcome.REJECTED);
        assertThat(counts.status()).isEqualTo("PARTIAL");
    }

    @Test
    void preservesDifferentSourceLinesForSameSkuBeforeProjectingToSalesOrder() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(
                        orderProductRow("LINE-1", "PROD-1", "SKU-1", "2", "10.00"),
                        orderProductRow("LINE-2", "PROD-1", "SKU-1", "3", "12.00"))));

        assertThat(lines).hasSize(2);
        assertThat(lines).extracting(SalesOrderLineCommand::sourceLineId).containsExactly("LINE-1", "LINE-2");
        assertThat(lines.getFirst().quantity()).isEqualByComparingTo("2");
        assertThat(lines.getFirst().unitPrice()).isEqualByComparingTo("10.00");
        assertThat(lines.getFirst().productCodeSnapshot()).isEqualTo("SP202608220001");
        assertThat(lines.getFirst().skuCodeSnapshot()).isEqualTo("SK202608220001");
        assertThat(lines.get(1).quantity()).isEqualByComparingTo("3");
        assertThat(lines.get(1).unitPrice()).isEqualByComparingTo("12.00");
    }

    @Test
    void resolvesSkuWithProductMappingSourceIdWhenOrderLineOnlyContainsProductCode() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "P-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(Map.<String, Object>of(
                        "Coding", "P-1",
                        "OptionsGoodsNo", "SKU-1",
                        "Name", "酸麻粉面菜蛋",
                        "multiName", "箱装",
                        "ContentNumber", "2",
                        "ContentPrice", "10.00",
                        "Units", "箱"))));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().productCodeSnapshot()).isEqualTo("SP202608220001");
        assertThat(lines.getFirst().skuCodeSnapshot()).isEqualTo("SK202608220001");
    }

    @Test
    void mapsDhbPaymentToFundDocumentBusinessTypeWithoutDefaultingToRefund() {
        assertThat(paymentFundBusinessType(null, Map.of())).isEqualTo("BALANCE_DEDUCTION");
        assertThat(paymentFundBusinessType(null, Map.of("IncexpId", "5")))
                .isEqualTo("BALANCE_DEDUCTION");
        assertThat(paymentFundBusinessType("普通付款", Map.of())).isEqualTo("BALANCE_DEDUCTION");
        assertThat(paymentFundBusinessType(null, Map.of("IncexpName", "余额抵扣")))
                .isEqualTo("BALANCE_DEDUCTION");
        assertThat(paymentFundBusinessType("2", Map.of())).isEqualTo("CUSTOMER_REFUND");
        assertThat(paymentFundBusinessType("退款", Map.of())).isEqualTo("CUSTOMER_REFUND");
    }

    @Test
    void mapsDhbReceiptToRechargeOrOrderReceiptBySourceOrderPresence() {
        assertThat(receiptFundBusinessType(null, Map.of(), null)).isEqualTo("CUSTOMER_RECHARGE");
        assertThat(receiptFundBusinessType(null, Map.of(), "DHB-DD-1")).isEqualTo("ORDER_RECEIPT");
        assertThat(receiptFundBusinessType(null, Map.of("IncexpName", "客户余额充值"), "DHB-DD-1"))
                .isEqualTo("CUSTOMER_RECHARGE");
    }

    @Test
    void salesPaymentUsesOperationTimeAfterCutoverWithoutInventingAuditTime() throws Exception {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenant, connector, "SALES_ORDER", "DH-1"),
                mapping("SALES_ORDER", "DH-1", "DH-1", "ORDER", "SALES_ORDER", 100L, "SO-1"));
        var service = service(storeWithMappings(mappings));
        Method prepare = DhbOrderSyncService.class.getDeclaredMethod("prepareSalesPayment",
                UUID.class, UUID.class, String.class, DhbClient.Receipt.class, Map.class);
        prepare.setAccessible(true);
        for (String state : List.of("pend_receipted", "pend_receipt")) {
            var receipt = new DhbClient.Receipt("FR-1", "FR-1", "DH-1", "C-1", null, "13", "Offline",
                    new BigDecimal("80"), state, Instant.parse("2026-09-03T16:00:00Z"),
                    Instant.parse("2026-09-05T01:00:00Z"), Instant.parse("2026-09-06T01:00:00Z"),
                    null, null, null, null, null, Map.of());
            Object result = prepare.invoke(service, tenant, connector, "FR-1", receipt, Map.of());
            Method accessor = result.getClass().getDeclaredMethod("command");
            accessor.setAccessible(true);
            var command = (com.rigour.order.api.v1.model.SalesPaymentRecordCommand) accessor.invoke(result);
            assertThat(command.paymentTime()).isEqualTo(Instant.parse("2026-09-05T01:00:00Z"));
            assertThat(command.sourcePaymentStatusCode()).isEqualTo(state.equals("pend_receipted") ? "CHECKED" : "RECEIVED");
            assertThat(command.sourceCheckedAt()).isNull();
            assertThat(command.sourceCheckedBy()).isNull();
            var withEvidence = prepare.invoke(service, tenant, connector, "FR-1", receipt,
                    Map.of("ConfirmName", "财务甲", "ConfirmDate", "2026-09-06 10:00:00"));
            var confirmed = (com.rigour.order.api.v1.model.SalesPaymentRecordCommand) accessor.invoke(withEvidence);
            assertThat(confirmed.sourceCheckedBy()).isEqualTo(state.equals("pend_receipted") ? "财务甲" : null);
            assertThat(confirmed.sourceCheckedAt()).isEqualTo(state.equals("pend_receipted") ? Instant.parse("2026-09-06T02:00:00Z") : null);
        }
        var missing = new DhbClient.Receipt("FR-2", "FR-2", "DH-1", "C-1", null, "13", "Offline",
                new BigDecimal("80"), "pend_receipted", null, Instant.now(), Instant.now(),
                null, null, null, null, null, Map.of());
        assertThatThrownBy(() -> prepare.invoke(service, tenant, connector, "FR-2", missing, Map.of()))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(RuntimeException.class);
    }

    @Test
    void projectsDhbReceiptSourcePaymentFieldsToFundDocument() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "SALES_ORDER", "DH-1"),
                mapping("SALES_ORDER", "DH-1", "DH-1", "ORDER", "SALES_ORDER",
                        100L, "SO202608260001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));
        Map<String, Object> attributes = Map.of();

        FundDocumentCommand command = prepareReceiptFundDocument(service, tenantId, connectorId,
                "FR.20260826.0247",
                new DhbClient.Receipt("FR.20260826.0247", "FR.20260826.0247", "DH-1",
                        "C-1", "CLIENT-GUID-1", "充值", "Offline", new BigDecimal("507.00"),
                        "pend_receipted", Instant.parse("2026-08-25T16:00:00Z"),
                        Instant.parse("2026-08-26T06:39:00Z"),
                        Instant.parse("2026-08-26T06:40:00Z"),
                        "252112_FR.20260826.0247", "北京瑞盖文化传媒有限公司",
                        "中国建设银行股份有限公司北京经济技术开发区分行",
                        "11050171360000002801", "备注", attributes),
                attributes);

        assertThat(command.directionCode()).isEqualTo("RECEIPT");
        assertThat(command.relatedOrderId()).isEqualTo(100L);
        assertThat(command.sourceDocumentNo()).isEqualTo("FR.20260826.0247");
        assertThat(command.sourceOrderNo()).isEqualTo("DH-1");
        assertThat(command.paymentSerialNo()).isEqualTo("252112_FR.20260826.0247");
        assertThat(command.bankAccountName()).isEqualTo("北京瑞盖文化传媒有限公司");
        assertThat(command.bankName()).isEqualTo("中国建设银行股份有限公司北京经济技术开发区分行");
        assertThat(command.bankAccountNo()).isEqualTo("11050171360000002801");
        assertThat(command.submittedAt()).isEqualTo(Instant.parse("2026-08-26T06:39:00Z"));
        assertThat(command.confirmedAt()).isNull();
        assertThat(command.documentStatusCode()).isEqualTo("CONFIRMED");
        assertThat(command.sourceAttachmentKeys()).isEmpty();
    }

    @Test
    void uploadsDhbReceiptAttachmentToCosBeforeProjectingFundDocument() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "SALES_ORDER", "DH-1"),
                mapping("SALES_ORDER", "DH-1", "DH-1", "ORDER", "SALES_ORDER",
                        100L, "SO202608260001"));
        DhbClient client = mock(DhbClient.class);
        ProductMediaStorage storage = mock(ProductMediaStorage.class);
        byte[] content = new byte[]{1, 2, 3};
        when(client.downloadAttachment(any(DhbClient.Connector.class), eq("/receipts/proof.png")))
                .thenReturn(new DhbClient.DownloadedFile(content, "image/png"));
        DhbOrderSyncService service = new DhbOrderSyncService(storeWithMappings(mappings),
                client, proxy(OrderSalesOrderProjectionClient.class), null,
                proxy(HrDhbStaffSyncClient.class), null, 3,
                storage, new DhbAttachmentObjectKeyFactory("fund-attachments"));
        Map<String, Object> attributes = Map.of(
                "Attachments", List.of(Map.of(
                        "fileUrl", "/receipts/proof.png",
                        "fileName", "202608260239531787726393103.png")));

        FundDocumentCommand command = prepareReceiptFundDocument(service, tenantId, connectorId,
                "FR.20260826.0247",
                new DhbClient.Receipt("FR.20260826.0247", "FR.20260826.0247", "DH-1",
                        "C-1", "CLIENT-GUID-1", "充值", "Offline", new BigDecimal("507.00"),
                        "confirmed", Instant.parse("2026-08-25T16:00:00Z"),
                        Instant.parse("2026-08-26T06:39:00Z"),
                        Instant.parse("2026-08-26T06:40:00Z"),
                        null, null, null, null, null, attributes),
                attributes);

        assertThat(command.sourceAttachmentKeys()).hasSize(1);
        String objectKey = command.sourceAttachmentKeys().getFirst();
        assertThat(objectKey)
                .startsWith(tenantId + "/fund-attachments/FR_20260826_0247/")
                .endsWith(".png");
        verify(storage).put(eq(tenantId.toString()), eq(objectKey),
                eq("202608260239531787726393103.png"), eq("image/png"),
                argThat(value -> Arrays.equals(value, content)));
    }

    @Test
    void projectsDhbPaymentSourcePaymentFieldsToFundDocument() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "SALES_ORDER", "DH-1"),
                mapping("SALES_ORDER", "DH-1", "DH-1", "ORDER", "SALES_ORDER",
                        100L, "SO202608260001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));
        Map<String, Object> attributes = Map.of();

        FundDocumentCommand command = preparePaymentFundDocument(service, tenantId, connectorId,
                "FP.20260826.0001",
                new DhbClient.Payment("FP.20260826.0001", "FP.20260826.0001", "FR.20260826.0247",
                        "DH-1", "C-1", "CLIENT-GUID-1", "5", "Deposit",
                        new BigDecimal("10.00"), "confirmed", Instant.parse("2026-08-25T16:00:00Z"),
                        Instant.parse("2026-08-26T07:00:00Z"),
                        Instant.parse("2026-08-26T07:01:00Z"),
                        "252112_FP.20260826.0001", "北京瑞盖文化传媒有限公司",
                        "中国建设银行股份有限公司北京经济技术开发区分行",
                        "11050171360000002801", "付款备注", attributes),
                attributes);

        assertThat(command.directionCode()).isEqualTo("PAYMENT");
        assertThat(command.businessTypeCode()).isEqualTo("BALANCE_DEDUCTION");
        assertThat(command.sourceDocumentNo()).isEqualTo("FP.20260826.0001");
        assertThat(command.sourceOrderNo()).isEqualTo("DH-1");
        assertThat(command.paymentSerialNo()).isEqualTo("252112_FP.20260826.0001");
        assertThat(command.bankAccountNo()).isEqualTo("11050171360000002801");
        assertThat(command.submittedAt()).isEqualTo(Instant.parse("2026-08-26T07:00:00Z"));
        assertThat(command.confirmedAt()).isNull();
        assertThat(command.sourceAttachmentKeys()).isEmpty();
    }

    @Test
    void mapsDhbBedUnitToInternalProductUnit() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(orderProductRow(
                        "LINE-1", "PROD-1", "SKU-1", "1", "298.00", "床"))));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().unitCode()).isEqualTo("BED");
    }

    @Test
    void mapsDhbPairUnitToInternalProductUnit() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(orderProductRow(
                        "LINE-1", "PROD-1", "SKU-1", "2", "38.00", "副"))));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().unitCode()).isEqualTo("PAIR");
    }

    @Test
    void usesOrderUnitQuantityAndPriceWhenDhbLineIsOrderedByContainerUnit() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 14L, "PRD202609085929"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 28L, "SKU202609088166"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        Map<String, Object> row = new HashMap<>(orderProductRow(
                "LINE-1", "PROD-1", "SKU-1", "12.0000", "6.5000", "桶"));
        row.put("orders_units", "container_units");
        row.put("order_units_name", "箱");
        row.put("orders_units_number", "1.0000");
        row.put("order_units_price", "78.0000");
        row.put("base_units_name", "桶");
        row.put("ConversionNumber", "12.0000");

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(row)));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().unitCode()).isEqualTo("BOX");
        assertThat(lines.getFirst().quantity()).isEqualByComparingTo("1");
        assertThat(lines.getFirst().unitPrice()).isEqualByComparingTo("78.00");
    }

    @Test
    void keepsBaseUnitQuantityWhenDhbLineIsOrderedByBaseUnit() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 14L, "PRD202609085929"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 28L, "SKU202609088166"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        Map<String, Object> row = new HashMap<>(orderProductRow(
                "LINE-1", "PROD-1", "SKU-1", "12.0000", "6.5000", "桶"));
        row.put("orders_units", "base_units");
        row.put("order_units_name", "桶");
        row.put("orders_units_number", "12.0000");
        row.put("order_units_price", "6.5000");
        row.put("base_units_name", "桶");
        row.put("ConversionNumber", "12.0000");

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(row)));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().unitCode()).isEqualTo("BUCKET");
        assertThat(lines.getFirst().quantity()).isEqualByComparingTo("12");
        assertThat(lines.getFirst().unitPrice()).isEqualByComparingTo("6.50");
    }

    @Test
    void mapsObservedBottleAndStripUnitsToInternalProductUnits() {
        assertThat(unitCode("瓶")).isEqualTo("BOTTLE");
        assertThat(unitCode("条")).isEqualTo("STRIP");
        assertThat(unitCode("颗")).isEqualTo("GRAIN");
    }

    @Test
    void doesNotTreatUnknownDhbUnitCodeAsInternalProductUnit() {
        assertThatThrownBy(() -> unitCode("EA"))
                .hasMessageContaining("订货宝订单明细单位未映射到我方PRODUCT_UNIT编码");
    }

    @Test
    void recordsRawDhbUnitSeparatelyFromInternalProductUnitMapping() {
        List<Observation> observations = sourceUnitObservations("orderLine.sourceUnit",
                Map.of("detail", Map.of("OrderProduct", List.of(
                                orderProductRow("LINE-1", "PROD-1", "SKU-1", "1", "10.00", "EA"),
                                orderProductRow("LINE-2", "PROD-1", "SKU-1", "1", "10.00", "箱"))),
                        "list", Map.of()));

        assertThat(observations).anySatisfy(item -> {
            assertThat(item.dictionaryCode()).isEqualTo("DHB_UNIT");
            assertThat(item.sourceValue()).isEqualTo("EA");
            assertThat(item.sourceName()).isEqualTo("EA");
        });
        assertThat(observations).anySatisfy(item -> {
            assertThat(item.dictionaryCode()).isEqualTo("DHB_UNIT");
            assertThat(item.sourceValue()).isEqualTo("箱");
            assertThat(item.sourceName()).isEqualTo("箱");
        });
        assertThat(observations).anySatisfy(item -> {
            assertThat(item.dictionaryCode()).isEqualTo("PRODUCT_UNIT");
            assertThat(item.sourceValue()).isEqualTo("BOX");
            assertThat(item.sourceName()).isEqualTo("箱");
        });
        assertThat(observations).noneSatisfy(item -> {
            assertThat(item.dictionaryCode()).isEqualTo("PRODUCT_UNIT");
            assertThat(item.sourceValue()).isEqualTo("EA");
        });
    }

    @Test
    void classifiesDhbShipmentTypesForProjectionBoundaries() {
        assertThat(stockOutType("10", "销售出库")).isEqualTo("SALES");
        assertThat(stockOutType("18", "调拨出库")).isEqualTo("TRANSFER");
        assertThat(stockOutType("17", "其他出库")).isEqualTo("OTHER");
        assertThat(stockOutType("-2", "采购退货")).isEqualTo("PURCHASE_RETURN");
    }

    @Test
    void resolvesWarehouseMappingBySourceNumberWhenProjectingStockOut() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "WAREHOUSE", "WH-001"),
                mapping("WAREHOUSE", "WH-SOURCE-ID", "WH-001",
                        "ERP", "INVENTORY_WAREHOUSE", 301L, "WH202608250001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));

        Long warehouseId = warehouseId(service, tenantId, connectorId,
                Map.of("StockNum", "WH-001"));

        assertThat(warehouseId).isEqualTo(301L);
    }

    @Test
    void resolvesWarehouseMappingFromDhbSnakeCaseStockFields() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "WAREHOUSE", "WH-001"),
                mapping("WAREHOUSE", "WH-SOURCE-ID", "WH-001",
                        "ERP", "INVENTORY_WAREHOUSE", 301L, "WH202608250001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));

        Long warehouseId = warehouseId(service, tenantId, connectorId,
                Map.of("stock_num", "WH-001"));

        assertThat(warehouseId).isEqualTo(301L);
    }

    @Test
    void resolvesTransferTargetWarehouseFromDelayedInboundReceipt() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = transferMappings(tenantId, connectorId);
        DhbSyncStore store = storeWithMappings(mappings, List.of(transferInboundReceipt(
                "RK-1", "DST-WH", "2026-08-22T10:00:00Z")));
        DhbOrderSyncService service = service(store);

        Object prepared = prepareTransferStockOut(service, tenantId, connectorId,
                Map.of("StockID", "SRC-WH",
                        "ShipsDate", "2026-08-21 10:00:00",
                        "OperatorName", "出库经办",
                        "list", List.of(transferOutLine("PROD-1", "SKU-1", "5"))));

        assertThat(transferTargetWarehouseId(prepared)).isEqualTo(902L);
        assertThat(transferAffectStockBalance(prepared)).isFalse();
        assertThat(transferOutboundOperatorStaffName(prepared)).isEqualTo("出库经办");
        assertThat(transferInboundOperatorStaffName(prepared)).isEqualTo("入库经办");
        assertThat(transferRemark(prepared)).contains("匹配订货宝调拨入库 RK-1");
    }

    @Test
    void collapsesDuplicateTransferInboundReceiptCandidatesByReceiptNo() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = transferMappings(tenantId, connectorId);
        DhbSyncStore store = storeWithMappings(mappings, List.of(
                transferInboundReceipt("RK-1", "DST-WH", "2026-08-23T10:00:00Z"),
                transferInboundReceipt("RK-1", "DST-WH", "2026-08-22T10:00:00Z")));
        DhbOrderSyncService service = service(store);

        Object prepared = prepareTransferStockOut(service, tenantId, connectorId,
                Map.of("StockID", "SRC-WH",
                        "ShipsDate", "2026-08-21 10:00:00",
                        "list", List.of(transferOutLine("PROD-1", "SKU-1", "5"))));

        assertThat(transferTargetWarehouseId(prepared)).isEqualTo(902L);
        assertThat(transferRemark(prepared)).contains("匹配订货宝调拨入库 RK-1");
    }

    @Test
    void rejectsAmbiguousTransferInboundReceiptsInsteadOfGuessingByTime() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = transferMappings(tenantId, connectorId);
        DhbSyncStore store = storeWithMappings(mappings, List.of(
                transferInboundReceipt("RK-1", "DST-WH", "2026-08-22T10:00:00Z"),
                transferInboundReceipt("RK-2", "ALT-WH", "2026-08-23T10:00:00Z")));
        DhbOrderSyncService service = service(store);

        assertThatThrownBy(() -> prepareTransferStockOut(service, tenantId, connectorId,
                Map.of("StockID", "SRC-WH",
                        "ShipsDate", "2026-08-21 10:00:00",
                        "list", List.of(transferOutLine("PROD-1", "SKU-1", "5")))))
                .hasMessageContaining("匹配到多个调拨入库候选");
    }

    @Test
    void appliesManualResolutionForAmbiguousTransferInboundReceipt() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = transferMappings(tenantId, connectorId);
        DhbSyncStore store = storeWithMappings(mappings, List.of(
                transferInboundReceipt("RK-1", "DST-WH", "2026-08-22T10:00:00Z"),
                transferInboundReceipt("RK-2", "ALT-WH", "2026-08-23T10:00:00Z")),
                Map.of("FH-TEST", manualTransferInboundResolution("FH-TEST", "RK-2")));
        DhbOrderSyncService service = service(store);

        Object prepared = prepareTransferStockOut(service, tenantId, connectorId,
                Map.of("StockID", "SRC-WH",
                        "ShipsDate", "2026-08-21 10:00:00",
                        "list", List.of(transferOutLine("PROD-1", "SKU-1", "5"))));

        assertThat(transferTargetWarehouseId(prepared)).isEqualTo(903L);
        assertThat(transferRemark(prepared)).contains("人工确认匹配订货宝调拨入库 RK-2");
    }

    @Test
    void rejectsStaleManualResolutionWhenSelectedReceiptIsNotACandidate() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = transferMappings(tenantId, connectorId);
        DhbSyncStore store = storeWithMappings(mappings, List.of(
                transferInboundReceipt("RK-1", "DST-WH", "2026-08-22T10:00:00Z"),
                transferInboundReceipt("RK-2", "ALT-WH", "2026-08-23T10:00:00Z")),
                Map.of("FH-TEST", manualTransferInboundResolution("FH-TEST", "RK-9")));
        DhbOrderSyncService service = service(store);

        assertThatThrownBy(() -> prepareTransferStockOut(service, tenantId, connectorId,
                Map.of("StockID", "SRC-WH",
                        "ShipsDate", "2026-08-21 10:00:00",
                        "list", List.of(transferOutLine("PROD-1", "SKU-1", "5")))))
                .hasMessageContaining("人工裁决选择的入库单已不在当前候选集中");
    }

    @Test
    void resolvesCustomerMappingBySourceNumberWhenPreparingSalesOrder() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "CUSTOMER", "CUSTOMER-SOURCE-ID"),
                mapping("CUSTOMER", "CUSTOMER-SOURCE-ID", "C-001",
                        "CRM", "CUSTOMER", 401L, "CRM202608250001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        mappings.put(key(tenantId, connectorId, "CUSTOMER_AREA", "44089"),
                mapping("CUSTOMER_AREA", "44089", "上海市", "CRM", "CUSTOMER_AREA", null, "AREA-SH"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));

        SalesOrderCommand command = prepareSalesOrderCommand(service, tenantId, connectorId,
                Map.of("ClientNO", "C-001", "ClientAreaID", "44089",
                        "ClientName", "上海客户",
                        "OrderDate", "2026-08-25 10:00:00",
                        "OrderProduct", List.of(orderProductRow(
                                "LINE-1", "PROD-1", "SKU-1", "2", "10.00"))));

        assertThat(command.regionCode()).isEqualTo("AREA-SH");
        assertThat(command.customerId()).isEqualTo(401L);
        assertThat(command.customerCodeSnapshot()).isEqualTo("CRM202608250001");
        assertThat(command.customerNameSnapshot()).isEqualTo("上海客户");
        // 详情中的下单时间可能是秒级数字；操作/修改时间不能替换下单时间。
        for (Object orderTime : List.of(1790141612L, "1790141612")) {
            var timed = prepareSalesOrderCommand(service, tenantId, connectorId,
                    Map.of("ClientNO", "C-001", "OrderDate", orderTime,
                            "CreateDate", "2026-09-24 14:15:16",
                            "UpdateDate", "2026-12-01 00:00:00",
                            "OrderProduct", List.of(orderProductRow("LINE-1", "PROD-1", "SKU-1", "2", "10.00"))));
            assertThat(timed.sourceUpdatedAt()).isEqualTo(Instant.parse("2026-11-30T16:00:00Z"));
            assertThat(timed.orderDate()).isEqualTo(Instant.parse("2026-09-23T05:33:32Z"));
            assertThat(timed.sourceCreatedAt()).isEqualTo(Instant.parse("2026-09-24T06:15:16Z"));
        }
    }

    @Test
    void usesSettlementAmountWithoutDoubleCountingLineDiscount() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "CUSTOMER", "CUSTOMER-SOURCE-ID"),
                mapping("CUSTOMER", "CUSTOMER-SOURCE-ID", "C-001",
                        "CRM", "CUSTOMER", 401L, "CRM202608250001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));

        var row = new HashMap<String, Object>(orderProductRow("LINE-1", "PROD-1", "SKU-1", "36", "6.50"));
        row.put("orders_units_number", "3");
        row.put("order_units_price", "78");
        row.put("orders_units", "container_units");
        row.put("DiscountAmount", "11.70");
        var content = new HashMap<String, Object>(Map.of("ClientNO", "C-001",
                "OrderDate", "2026-09-20 15:37:00", "OrderTotal", "234.00",
                "DiscountTotal", "222.30", "OrderProduct", List.of(row)));
        var command = prepareSalesOrderCommand(service, tenantId, connectorId, content);
        var line = command.lines().getFirst();
        assertThat(line.quantity()).isEqualByComparingTo("3");
        assertThat(line.unitPrice()).isEqualByComparingTo("78");
        assertThat(line.discountAmount()).isEqualByComparingTo("11.70");
        assertThat(command.discountAmount()).isZero();
        assertThat(DhbOrderSyncService.sourceSalesAmount(content, command.lines())).isEqualByComparingTo("222.30");

        // 只有整单优惠时，差额进入整单优惠；不能忽略，也不能重复扣已有明细优惠。
        row.put("DiscountAmount", "0");
        command = prepareSalesOrderCommand(service, tenantId, connectorId, content);
        assertThat(command.discountAmount()).isEqualByComparingTo("11.70");
        content.put("DiscountTotal", "0");
        command = prepareSalesOrderCommand(service, tenantId, connectorId, content);
        assertThat(command.discountAmount()).isEqualByComparingTo("234");
        assertThat(DhbOrderSyncService.sourceSalesAmount(content, command.lines())).isZero();
    }

    @Test
    void multipleSourceCustomerCodesPrepareOrdersForOneInternalCustomer() {
        UUID tenantId = UUID.randomUUID(), connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        for (String code : List.of("31668", "32048", "32052")) {
            mappings.put(key(tenantId, connectorId, "CUSTOMER", "GUID-" + code),
                    mapping("CUSTOMER", "GUID-" + code, code, "CRM", "CUSTOMER", 3313L, "CRM-ONE-STORE"));
        }
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1", "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        var service = service(storeWithMappings(mappings));
        for (String code : List.of("31668", "32048", "32052")) {
            var command = prepareSalesOrderCommand(service, tenantId, connectorId, Map.of(
                    "ClientGUID", "GUID-" + code, "ClientNO", code, "ClientName", "同一门店",
                    "OrderDate", "2026-08-25 10:00:00", "OrderProduct",
                    List.of(orderProductRow("LINE-" + code, "PROD-1", "SKU-1", "2", "10.00"))));
            assertThat(command.customerId()).isEqualTo(3313L);
            assertThat(command.customerCodeSnapshot()).isEqualTo("CRM-ONE-STORE");
        }
    }

    @Test
    void rejectsConflictingCustomerNumberAndGuidInsteadOfChoosingFirstMapping(){
        UUID tenantId=UUID.randomUUID(),connectorId=UUID.randomUUID();
        Map<MappingKey,ExternalObjectMapping> mappings=new HashMap<>();
        mappings.put(key(tenantId,connectorId,"CUSTOMER","GUID-A"),mapping("CUSTOMER","GUID-A","C-A","CRM","CUSTOMER",401L,"A"));
        mappings.put(key(tenantId,connectorId,"CUSTOMER","GUID-B"),mapping("CUSTOMER","GUID-B","C-B","CRM","CUSTOMER",402L,"B"));
        var target=service(storeWithMappings(mappings));
        assertThatThrownBy(()->prepareSalesOrderCommand(target,tenantId,connectorId,Map.of("ClientGUID","GUID-A","ClientNO","C-B"))).hasMessageContaining("不同门店");
    }

    @Test
    void storeNameAloneCannotReplaceAStableCustomerIdentity(){
        UUID tenantId=UUID.randomUUID(),connectorId=UUID.randomUUID();
        Map<MappingKey,ExternalObjectMapping> mappings=new HashMap<>();
        mappings.put(key(tenantId,connectorId,"CUSTOMER","门店A"),mapping("CUSTOMER","门店A","门店A","CRM","CUSTOMER",401L,"A"));
        var target=service(storeWithMappings(mappings));
        assertThatThrownBy(()->prepareSalesOrderCommand(target,tenantId,connectorId,Map.of("ClientName","门店A"))).hasMessageContaining("客户");
    }

    @Test
    void rejectsSalesOrderWhenSourceBusinessTimeIsMissing() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "CUSTOMER", "CUSTOMER-SOURCE-ID"),
                mapping("CUSTOMER", "CUSTOMER-SOURCE-ID", "C-001",
                        "CRM", "CUSTOMER", 401L, "CRM202608250001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));

        assertThatThrownBy(() -> prepareSalesOrderCommand(service, tenantId, connectorId,
                Map.of("ClientNO", "C-001",
                        "ClientName", "上海客户",
                        "OrderProduct", List.of(orderProductRow(
                                "LINE-1", "PROD-1", "SKU-1", "2", "10.00")))))
                .hasMessageContaining("缺少下单/创建时间");
    }

    @Test
    void resolvesProductAndSkuMappingsBySourceNumberWhenPreparingSalesOrderLines() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PRODUCT-SOURCE-ID"),
                mapping("PRODUCT_SPU", "PRODUCT-SOURCE-ID", "P-001",
                        "ERP", "PRODUCT", 501L, "SP202608250001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "SKU-SOURCE-ID"),
                mapping("PRODUCT_SKU", "SKU-SOURCE-ID", "SKU-001",
                        "ERP", "PRODUCT_VARIANT", 601L, "SK202608250001"));
        DhbOrderSyncService service = service(storeWithMappings(mappings));

        List<SalesOrderLineCommand> lines = salesOrderLines(service, tenantId, connectorId,
                Map.of("OrderProduct", List.of(Map.<String, Object>of(
                        "Coding", "P-001",
                        "OptionsGoodsNo", "SKU-001",
                        "Name", "酸麻粉面菜蛋",
                        "multiName", "箱装",
                        "ContentNumber", "2",
                        "ContentPrice", "10.00",
                        "Units", "箱"))));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().productId()).isEqualTo(501L);
        assertThat(lines.getFirst().productVariantId()).isEqualTo(601L);
        assertThat(lines.getFirst().productCodeSnapshot()).isEqualTo("SP202608250001");
        assertThat(lines.getFirst().skuCodeSnapshot()).isEqualTo("SK202608250001");
    }

    @Test
    void fillsShipmentLineUnitFromSalesOrderLineWhenDhbShipmentOmitsUnit() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP", "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "PROD-1::SKU-1"),
                mapping("PRODUCT_SKU", "PROD-1::SKU-1", "SKU-1",
                        "ERP", "PRODUCT_VARIANT", 11L, "SK202608220001"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        List<SalesShipmentLineCommand> lines = shipmentLines(service, tenantId, connectorId,
                Map.of("list", List.of(Map.<String, Object>of(
                        "goods_id", "PROD-1",
                        "options_id", "SKU-1",
                        "goods_name", "酸麻粉面菜蛋",
                        "ships_number", "2"))),
                salesOrderDetail("SUBMITTED"));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().salesOrderLineId()).isEqualTo(1L);
        assertThat(lines.getFirst().unitCode()).isEqualTo("BOX");
    }

    @Test
    void usesUniqueSalesOrderLineNameWhenShipmentMappingPointsToDuplicateLegacyProduct() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "OLD-PROD"),
                mapping("PRODUCT_SPU", "OLD-PROD", "100004", "ERP", "PRODUCT", 28L, "PRD-OLD"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "OLD-PROD::0"),
                mapping("PRODUCT_SKU", "OLD-PROD::0", "100004",
                        "ERP", "PRODUCT_VARIANT", 54L, "SKU-OLD"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        SalesOrderLineView currentLine = new SalesOrderLineView(9L, 1, 52L, 113L,
                "PRD-NEW", "SKU-NEW", "油泼辣子拌面", "箱装", "BOX",
                new BigDecimal("12"), new BigDecimal("10.00"), null, BigDecimal.ZERO,
                new BigDecimal("120.00"), null);
        List<SalesShipmentLineCommand> lines = shipmentLines(service, tenantId, connectorId,
                Map.of("list", List.of(Map.<String, Object>of(
                        "goods_id", "OLD-PROD",
                        "options_id", "0",
                        "goods_name", "油泼辣子拌面",
                        "ships_number", "12"))),
                salesOrderDetail("SUBMITTED", currentLine));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().salesOrderLineId()).isEqualTo(9L);
        assertThat(lines.getFirst().productId()).isEqualTo(52L);
        assertThat(lines.getFirst().productVariantId()).isEqualTo(113L);
        assertThat(lines.getFirst().productCodeSnapshot()).isEqualTo("PRD-NEW");
        assertThat(lines.getFirst().skuCodeSnapshot()).isEqualTo("SKU-NEW");
        assertThat(lines.getFirst().unitCode()).isEqualTo("BOX");
    }

    @Test
    void usesProductNameAndOptionNameWhenShipmentSkuResolvesToDifferentVariant() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "1167035"),
                mapping("PRODUCT_SPU", "1167035", "100005", "ERP", "PRODUCT", 29L, "PRD-CUE-TIP"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "721960"),
                mapping("PRODUCT_SKU", "721960", "100005-26",
                        "ERP", "PRODUCT_VARIANT", 96L, "SKU-OTHER-H"));
        DhbSyncStore store = storeWithMappings(mappings);
        DhbOrderSyncService service = service(store);

        SalesOrderLineView hLine = new SalesOrderLineView(175L, 1, 29L, 55L,
                "PRD-CUE-TIP", "SKU-H", "专业款皮头", "H", "PIECE",
                new BigDecimal("3"), new BigDecimal("10.00"), null, BigDecimal.ZERO,
                new BigDecimal("30.00"), null);
        SalesOrderLineView mLine = new SalesOrderLineView(176L, 2, 29L, 56L,
                "PRD-CUE-TIP", "SKU-M", "专业款皮头", "M", "PIECE",
                new BigDecimal("2"), new BigDecimal("10.00"), null, BigDecimal.ZERO,
                new BigDecimal("20.00"), null);
        List<SalesShipmentLineCommand> lines = shipmentLines(service, tenantId, connectorId,
                Map.of("list", List.of(Map.<String, Object>of(
                        "goods_id", "1167035",
                        "goods_num", "100005",
                        "goods_name", "专业款皮头",
                        "options_id", "721960",
                        "options_info", List.of(Map.of("options_name", "H")),
                        "ships_number", "3"))),
                salesOrderDetail("SUBMITTED", hLine, mLine));

        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().salesOrderLineId()).isEqualTo(175L);
        assertThat(lines.getFirst().productVariantId()).isEqualTo(55L);
        assertThat(lines.getFirst().skuCodeSnapshot()).isEqualTo("SKU-H");
        assertThat(lines.getFirst().unitCode()).isEqualTo("PIECE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "pricing,PENDING_PRICING,false", "待核价,PENDING_PRICING,false",
        "pending,PENDING_REVIEW,false", "待审核,PENDING_REVIEW,false",
        "stock_up,PENDING_OUTBOUND,true", "stockup,PENDING_OUTBOUND,true", "待出库,PENDING_OUTBOUND,true",
        "shipped,PENDING_SHIPPED,true", "待发货,PENDING_SHIPPED,true",
        "received,RECEIVED,true", "待收货,RECEIVED,true",
        "finished,COMPLETED,true", "已完成,COMPLETED,true",
        "forcedone,FORCE_COMPLETED,true", "强制完成,FORCE_COMPLETED,true",
        "return,RETURNED,true", "returned,RETURNED,true", "已退货,RETURNED,true",
        "cancel,CANCELLED,false", "canceled,CANCELLED,false", "cancelled,CANCELLED,false",
        "closed,CANCELLED,false", "已取消,CANCELLED,false"
    })
    void mapsSourceStagesWithoutLosingReviewReturnOrForcedCompletion(String raw, String normalized, boolean submit) throws Exception {
        var mapping = DhbOrderSyncService.class.getDeclaredMethod("dhbOrderStatusCode", String.class);
        mapping.setAccessible(true);
        assertThat(mapping.invoke(null, raw)).isEqualTo(normalized);
        var submission = DhbOrderSyncService.class.getDeclaredMethod("shouldSubmit", String.class);
        submission.setAccessible(true);
        assertThat(submission.invoke(null, normalized)).isEqualTo(submit);
    }

    @Test
    void unknownStatusRequiresReviewInsteadOfDefaultingToOngoing() throws Exception {
        var mapping = DhbOrderSyncService.class.getDeclaredMethod("requireDhbOrderStatusCode", String.class, String.class);
        mapping.setAccessible(true);
        assertThatThrownBy(() -> mapping.invoke(null, "unrecognized", "DHB-UNKNOWN"))
                .isInstanceOf(InvocationTargetException.class)
                .cause().hasMessageContaining("无法映射");
    }

    @Test
    void unchangedPayloadMustRepairIncompleteMainStatusBeforeSkipping() throws Exception {
        var method = DhbOrderSyncService.class.getDeclaredMethod("projectionComplete",
                SalesOrderDetailView.class, SalesOrderCommand.class, boolean.class);
        method.setAccessible(true);
        assertThat(method.invoke(null, completedSourceDetail("SUBMITTED"), completedSourceCommand(), false)).isEqualTo(false);
        assertThat(method.invoke(null, completedSourceDetail("DRAFT"), completedSourceCommand(), false)).isEqualTo(false);
        assertThat(method.invoke(null, completedSourceDetail("COMPLETED"), completedSourceCommand(), false)).isEqualTo(true);
    }

    @Test
    void updatesSubmittedSalesOrderCommercialDataWhenSourcePayloadChanges() {
        AtomicBoolean updateCalled = new AtomicBoolean(false);
        SalesOrderDetailView current = salesOrderDetail("SUBMITTED");
        OrderSalesOrderProjectionClient projection = proxy(OrderSalesOrderProjectionClient.class,
                (ignoredProxy, method, ignoredArgs) -> {
                    if ("updateSalesOrder".equals(method.getName())) {
                        updateCalled.set(true);
                        return current;
                    }
                    throw new UnsupportedOperationException("Unexpected projection call: " + method.getName());
                });
        DhbOrderSyncService service = new DhbOrderSyncService(proxy(DhbSyncStore.class),
                proxy(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));
        SalesOrderDetailView result = upsertSalesOrder(service, UUID.randomUUID(), current,
                salesOrderCommand(false), false);

        assertThat(result).isSameAs(current);
        assertThat(updateCalled).isTrue();
    }

    @Test
    void advancesSubmittedBusinessStatusWhenSourceIsAlreadyCompleted() {
        AtomicReference<String> advancedSourceStatus = new AtomicReference<>();
        OrderSalesOrderProjectionClient projection = proxy(OrderSalesOrderProjectionClient.class,
                (ignoredProxy, method, args) -> {
                    if ("updateSalesOrder".equals(method.getName())) {
                        return completedSourceDetail("SUBMITTED");
                    }
                    if ("updateSalesOrderSourceStatus".equals(method.getName())) {
                        advancedSourceStatus.set(
                                ((SalesOrderSourceStatusCommand) args[2]).sourceStatusCode());
                        return completedSourceDetail("COMPLETED");
                    }
                    throw new UnsupportedOperationException(
                            "Unexpected projection call: " + method.getName());
                });
        DhbOrderSyncService service = new DhbOrderSyncService(proxy(DhbSyncStore.class),
                proxy(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));
        SalesOrderDetailView current = completedSourceDetail("SUBMITTED");

        SalesOrderDetailView result = upsertSalesOrder(service, UUID.randomUUID(), current,
                completedSourceCommand(), false);

        assertThat(advancedSourceStatus.get()).isEqualTo("COMPLETED");
        assertThat(result.orderStatusCode()).isEqualTo("COMPLETED");
    }

    @Test
    void completesDraftSalesOrderWhenSourceIsAlreadyCompleted() {
        AtomicBoolean businessStatusTouched = new AtomicBoolean(false);
        OrderSalesOrderProjectionClient projection = proxy(OrderSalesOrderProjectionClient.class,
                (ignoredProxy, method, ignoredArgs) -> {
                    if ("updateSalesOrder".equals(method.getName())) {
                        return completedSourceDetail("DRAFT");
                    }
                    if ("updateSalesOrderSourceStatus".equals(method.getName())) {
                        businessStatusTouched.set(true);
                        return completedSourceDetail("COMPLETED");
                    }
                    throw new UnsupportedOperationException(
                            "Unexpected projection call: " + method.getName());
                });
        DhbOrderSyncService service = new DhbOrderSyncService(proxy(DhbSyncStore.class),
                proxy(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));
        SalesOrderDetailView current = completedSourceDetail("DRAFT");

        SalesOrderDetailView result = upsertSalesOrder(service, UUID.randomUUID(), current,
                completedSourceCommand(), false);

        assertThat(result.orderStatusCode()).isEqualTo("COMPLETED");
        assertThat(businessStatusTouched).isTrue();
    }

    @Test
    void cancelsSubmittedSalesOrderThroughSourceCancellationWhenSourceIsCancelled() {
        AtomicBoolean sourceCancelCalled = new AtomicBoolean(false);
        SalesOrderDetailView current = salesOrderDetail("SUBMITTED");
        SalesOrderDetailView cancelled = salesOrderDetail("CANCELLED");
        OrderSalesOrderProjectionClient projection = proxy(OrderSalesOrderProjectionClient.class,
                (ignoredProxy, method, ignoredArgs) -> {
                    if ("cancelSalesOrderBySource".equals(method.getName())) {
                        sourceCancelCalled.set(true);
                        return cancelled;
                    }
                    if ("cancelSalesOrder".equals(method.getName())
                            || "updateSalesOrder".equals(method.getName())) {
                        throw new AssertionError("source cancellation must not use manual mutation API");
                    }
                    throw new UnsupportedOperationException("Unexpected projection call: " + method.getName());
                });
        DhbOrderSyncService service = new DhbOrderSyncService(proxy(DhbSyncStore.class),
                proxy(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));

        SalesOrderDetailView result = upsertSalesOrder(service, UUID.randomUUID(), current,
                salesOrderCommand(false), true);

        assertThat(result.orderStatusCode()).isEqualTo("CANCELLED");
        assertThat(sourceCancelCalled).isTrue();
    }

    private static DhbOrderSyncService service(DhbSyncStore store) {
        return new DhbOrderSyncService(store, proxy(DhbClient.class),
                proxy(OrderSalesOrderProjectionClient.class), proxy(HrDhbStaffSyncClient.class));
    }

    @SuppressWarnings("unchecked")
    private static List<SalesOrderLineCommand> salesOrderLines(
            DhbOrderSyncService service, UUID tenantId, UUID connectorId, Map<String, Object> content) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod("salesOrderLines",
                    UUID.class, UUID.class, String.class, Map.class);
            method.setAccessible(true);
            return (List<SalesOrderLineCommand>) method.invoke(service, tenantId, connectorId,
                    "DHB-TEST", content);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String paymentFundBusinessType(String sourceBusinessType, Map<String, Object> attributes) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod(
                    "paymentFundBusinessTypeCode", String.class, Map.class);
            method.setAccessible(true);
            return (String) method.invoke(null, sourceBusinessType, attributes);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String receiptFundBusinessType(
            String sourceBusinessType, Map<String, Object> attributes, String sourceOrderNo) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod(
                    "receiptFundBusinessTypeCode", String.class, Map.class, String.class);
            method.setAccessible(true);
            return (String) method.invoke(null, sourceBusinessType, attributes, sourceOrderNo);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static FundDocumentCommand prepareReceiptFundDocument(
            DhbOrderSyncService service, UUID tenantId, UUID connectorId,
            String sourceReceiptNo, DhbClient.Receipt receipt, Map<String, Object> attributes) {
        return prepareFundDocument(service, "prepareReceiptFundDocument",
                tenantId, connectorId, sourceReceiptNo, receipt, attributes, DhbClient.Receipt.class);
    }

    private static FundDocumentCommand preparePaymentFundDocument(
            DhbOrderSyncService service, UUID tenantId, UUID connectorId,
            String sourcePaymentNo, DhbClient.Payment payment, Map<String, Object> attributes) {
        return prepareFundDocument(service, "preparePaymentFundDocument",
                tenantId, connectorId, sourcePaymentNo, payment, attributes, DhbClient.Payment.class);
    }

    private static FundDocumentCommand prepareFundDocument(
            DhbOrderSyncService service, String methodName, UUID tenantId, UUID connectorId,
            String sourceDocumentNo, Object document, Map<String, Object> attributes,
            Class<?> documentType) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod(methodName,
                    UUID.class, UUID.class, String.class, documentType, Map.class);
            method.setAccessible(true);
            Object prepared = method.invoke(service, tenantId, connectorId, sourceDocumentNo, document, attributes);
            Method command = prepared.getClass().getDeclaredMethod("command");
            command.setAccessible(true);
            return (FundDocumentCommand) command.invoke(prepared);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String unitCode(String sourceUnit) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod("unitCode", String.class);
            method.setAccessible(true);
            return (String) method.invoke(null, sourceUnit);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Observation> sourceUnitObservations(
            String fieldCode, Map<String, Object> payload) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod(
                    "sourceUnitDictionaryObservations", String.class, Map.class);
            method.setAccessible(true);
            return (List<Observation>) method.invoke(null, fieldCode, payload);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String stockOutType(String sourceTypeId, String sourceTypeName) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod(
                    "stockOutTypeCode", DhbClient.Shipment.class, Map.class);
            method.setAccessible(true);
            return (String) method.invoke(null, null, Map.of(
                    "detail", Map.of("type_id", sourceTypeId, "type_name", sourceTypeName),
                    "list", Map.of()));
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static Long warehouseId(DhbOrderSyncService service, UUID tenantId, UUID connectorId,
                                    Map<String, Object> content) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod("warehouseId",
                    UUID.class, UUID.class, String.class, DhbClient.Shipment.class, Map.class, Map.class);
            method.setAccessible(true);
            return (Long) method.invoke(service, tenantId, connectorId, "DHB-SHIPMENT-TEST",
                    null, content, Map.of());
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<SalesShipmentLineCommand> shipmentLines(
            DhbOrderSyncService service, UUID tenantId, UUID connectorId,
            Map<String, Object> content, SalesOrderDetailView salesOrder) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod("shipmentLines",
                    UUID.class, UUID.class, String.class, Map.class, SalesOrderDetailView.class, boolean.class);
            method.setAccessible(true);
            return (List<SalesShipmentLineCommand>) method.invoke(service, tenantId, connectorId,
                    "DHB-SHIPMENT-TEST", content, salesOrder, false);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static SalesOrderDetailView upsertSalesOrder(
            DhbOrderSyncService service, UUID tenantId, SalesOrderDetailView current,
            SalesOrderCommand command, boolean cancelled) {
        try {
            Class<?> preparedType = preparedSalesOrderType();
            var constructor = preparedType
                    .getDeclaredConstructor(String.class, String.class, SalesOrderCommand.class,
                            boolean.class, boolean.class);
            constructor.setAccessible(true);
            Object prepared = constructor.newInstance("DHB-ORDER-1", "stockup", command, cancelled,
                    false);
            Method method = DhbOrderSyncService.class.getDeclaredMethod("upsertSalesOrder",
                    UUID.class, ExternalObjectMapping.class, SalesOrderDetailView.class, preparedType);
            method.setAccessible(true);
            return (SalesOrderDetailView) method.invoke(service, tenantId, null, current, prepared);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (exception.getCause() instanceof AssertionError assertionError) {
                throw assertionError;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static SalesOrderCommand prepareSalesOrderCommand(
            DhbOrderSyncService service, UUID tenantId, UUID connectorId, Map<String, Object> content) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod("prepareSalesOrder",
                    UUID.class, UUID.class, String.class, DhbClient.OrderSummary.class,
                    DhbClient.OrderDetail.class, Map.class, boolean.class, boolean.class, Map.class);
            method.setAccessible(true);
            Object prepared = method.invoke(service, tenantId, connectorId, "DHB-ORDER-TEST",
                    null, new DhbClient.OrderDetail("DHB-ORDER-TEST", "stockup",
                            new BigDecimal("20.00"), content),
                    Map.of(), true, false, new java.util.concurrent.ConcurrentHashMap<>());
            Method command = prepared.getClass().getDeclaredMethod("command");
            command.setAccessible(true);
            return (SalesOrderCommand) command.invoke(prepared);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (exception.getCause() instanceof AssertionError assertionError) {
                throw assertionError;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static Object prepareTransferStockOut(
            DhbOrderSyncService service, UUID tenantId, UUID connectorId, Map<String, Object> content) {
        try {
            Method method = DhbOrderSyncService.class.getDeclaredMethod("prepareTransferStockOut",
                    UUID.class, UUID.class, String.class, DhbClient.Shipment.class,
                    DhbClient.ShipmentDetail.class, Map.class, Map.class);
            method.setAccessible(true);
            return method.invoke(service, tenantId, connectorId, "FH-TEST",
                    null, new DhbClient.ShipmentDetail("FH-TEST", content),
                    Map.of("detail", content, "list", Map.of()), new HashMap<String, Object>());
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static Long transferTargetWarehouseId(Object prepared) {
        return (Long) transferCommandValue(prepared, "targetWarehouseId");
    }

    private static Boolean transferAffectStockBalance(Object prepared) {
        return (Boolean) transferCommandValue(prepared, "affectStockBalance");
    }

    private static String transferOutboundOperatorStaffName(Object prepared) {
        return (String) transferCommandValue(prepared, "outboundOperatorStaffName");
    }

    private static String transferInboundOperatorStaffName(Object prepared) {
        return (String) transferCommandValue(prepared, "inboundOperatorStaffName");
    }

    private static Object transferCommandValue(Object prepared, String methodName) {
        try {
            Method commandMethod = prepared.getClass().getDeclaredMethod("command");
            commandMethod.setAccessible(true);
            Object command = commandMethod.invoke(prepared);
            Method target = command.getClass().getDeclaredMethod(methodName);
            target.setAccessible(true);
            return target.invoke(command);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String transferRemark(Object prepared) {
        return (String) transferCommandValue(prepared, "remark");
    }

    private static Class<?> preparedSalesOrderType() {
        for (Class<?> type : DhbOrderSyncService.class.getDeclaredClasses()) {
            if ("PreparedSalesOrder".equals(type.getSimpleName())) {
                return type;
            }
        }
        throw new AssertionError("PreparedSalesOrder type not found");
    }

    private static SalesOrderDetailView completedSourceDetail(String orderStatus) {
        return new SalesOrderDetailView(100L, "SO202608220001", "DINGHUOBAO", "DH.20260904.0136",
                "COMPLETED", 1L, "C001", "客户", null, null, null, null, null, null, null,
                Instant.parse("2026-08-22T00:00:00Z"), null, null, orderStatus, null,
                null, "UNPAID", "PENDING", new BigDecimal("2"), new BigDecimal("20.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("20.00"), BigDecimal.ZERO,
                new BigDecimal("20.00"), null, 3, "DHB_SYNC",
                Instant.parse("2026-08-22T00:00:00Z"), "DHB_SYNC",
                Instant.parse("2026-08-22T00:00:00Z"), List.of(salesOrderLineView()));
    }

    private static SalesOrderCommand completedSourceCommand() {
        return new SalesOrderCommand(1L, "DINGHUOBAO", "DH.20260904.0136", "COMPLETED", null, null,
                null, "C001", "客户", null, null, null, null, null, null, null,
                Instant.parse("2026-08-22T00:00:00Z"), null, null, List.of(), null, null, null,
                "remark", List.of(salesOrderLineCommand()), false, null, null, null, null, null,
                null, null, null);
    }

    private static SalesOrderCommand salesOrderCommand(boolean submit) {
        return new SalesOrderCommand(1L, "C001", "客户", null, null, null,
                null, null, null, null, Instant.parse("2026-08-22T00:00:00Z"),
                null, null, null, null, "remark", List.of(salesOrderLineCommand()), submit, null);
    }

    private static SalesOrderDetailView salesOrderDetail(String status) {
        return salesOrderDetail(status, salesOrderLineView());
    }

    private static SalesOrderDetailView salesOrderDetail(String status, SalesOrderLineView... lines) {
        return new SalesOrderDetailView(100L, "SO202608220001", 1L, "C001", "客户",
                null, null, null, null, null, null, null,
                Instant.parse("2026-08-22T00:00:00Z"), status, null, null,
                "UNPAID", "PENDING", new BigDecimal("2"), new BigDecimal("20.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("20.00"), BigDecimal.ZERO,
                new BigDecimal("20.00"), null, 3, "DHB_SYNC",
                Instant.parse("2026-08-22T00:00:00Z"), "DHB_SYNC",
                Instant.parse("2026-08-22T00:00:00Z"), List.of(lines));
    }

    private static SalesOrderLineCommand salesOrderLineCommand() {
        return new SalesOrderLineCommand(10L, 11L, "P001", "SKU001", "商品",
                "规格", "BOX", new BigDecimal("2"), new BigDecimal("10.00"),
                null, BigDecimal.ZERO, null);
    }

    private static SalesOrderLineView salesOrderLineView() {
        return new SalesOrderLineView(1L, 1, 10L, 11L, "P001", "SKU001",
                "商品", "规格", "BOX", new BigDecimal("2"), new BigDecimal("10.00"),
                null, BigDecimal.ZERO, new BigDecimal("20.00"), null);
    }

    private static Map<String, Object> orderProductRow(String sourceLineId,
            String productSourceId, String skuSourceId, String quantity, String unitPrice) {
        return orderProductRow(sourceLineId, productSourceId, skuSourceId, quantity, unitPrice, "箱");
    }

    private static Map<String, Object> orderProductRow(String sourceLineId,
            String productSourceId, String skuSourceId, String quantity, String unitPrice, String unit) {
        return Map.of(
                "orders_list_id", sourceLineId,
                "Guid", productSourceId,
                "OptionsGoodsNo", skuSourceId,
                "Name", "酸麻粉面菜蛋",
                "Coding", "P-1",
                "multiName", "箱装",
                "ContentNumber", quantity,
                "ContentPrice", unitPrice,
                "Units", unit);
    }

    private static Map<String, Object> transferOutLine(String productSourceId,
                                                       String skuSourceId,
                                                       String quantity) {
        return Map.of(
                "goods_id", productSourceId,
                "options_id", skuSourceId,
                "goods_name", "调拨商品",
                "ships_number", quantity,
                "Units", "条");
    }

    private static Map<String, Object> transferInboundLine(String productSourceId,
                                                           String skuSourceId,
                                                           String quantity) {
        return Map.of(
                "goods_id", productSourceId,
                "options_id", skuSourceId,
                "goods_name", "调拨商品",
                "warehousing_number", quantity,
                "Units", "条");
    }

    private static Map<MappingKey, ExternalObjectMapping> transferMappings(UUID tenantId, UUID connectorId) {
        Map<MappingKey, ExternalObjectMapping> mappings = new HashMap<>();
        mappings.put(key(tenantId, connectorId, "WAREHOUSE", "SRC-WH"),
                mapping("WAREHOUSE", "SRC-WH", "SRC-WH", "ERP",
                        "INVENTORY_WAREHOUSE", 901L, "WH-SRC"));
        mappings.put(key(tenantId, connectorId, "WAREHOUSE", "DST-WH"),
                mapping("WAREHOUSE", "DST-WH", "DST-WH", "ERP",
                        "INVENTORY_WAREHOUSE", 902L, "WH-DST"));
        mappings.put(key(tenantId, connectorId, "WAREHOUSE", "ALT-WH"),
                mapping("WAREHOUSE", "ALT-WH", "ALT-WH", "ERP",
                        "INVENTORY_WAREHOUSE", 903L, "WH-ALT"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SPU", "PROD-1"),
                mapping("PRODUCT_SPU", "PROD-1", "P-1", "ERP",
                        "PRODUCT", 10L, "SP202608220001"));
        mappings.put(key(tenantId, connectorId, "PRODUCT_SKU", "SKU-1"),
                mapping("PRODUCT_SKU", "SKU-1", "SKU-1", "ERP",
                        "PRODUCT_VARIANT", 11L, "SK202608220001"));
        return mappings;
    }

    private static DhbSyncStore.TransferInboundReceiptCandidate transferInboundReceipt(
            String receiptNo, String warehouseSourceId, String receivedAt) {
        return new DhbSyncStore.TransferInboundReceiptCandidate(UUID.randomUUID(),
                receiptNo, receiptNo, Instant.parse(receivedAt), Instant.parse(receivedAt),
                Map.of("type_id", "8",
                        "type_name", "调拨入库",
                        "warehousing_num", receiptNo,
                        "stock_id", warehouseSourceId,
                        "OperatorName", "入库经办",
                        "storage_date", receivedAt,
                        "list_detail", List.of(transferInboundLine("PROD-1", "SKU-1", "5"))));
    }

    private static ManualResolution manualTransferInboundResolution(String sourceShipmentNo,
                                                                    String selectedReceiptNo) {
        return new ManualResolution(UUID.randomUUID(), "TRANSFER_INBOUND_RECEIPT",
                "ERP_STOCK_OUT", sourceShipmentNo, "WAREHOUSING_RECEIPT", selectedReceiptNo,
                null, null, Map.of("confirmedBy", "unit-test"), "人工核对调拨入库单");
    }

    private static ExternalObjectMapping mapping(String sourceObjectType, String sourceObjectId,
                                                 String sourceObjectNo, String internalDomain,
                                                 String internalObjectType, Long internalObjectId,
                                                 String internalObjectNo) {
        return new ExternalObjectMapping(UUID.randomUUID(), sourceObjectType, sourceObjectId,
                sourceObjectNo, internalDomain, internalObjectType, internalObjectId,
                internalObjectNo, "ACTIVE", "hash");
    }

    private static DhbSyncStore storeWithMappings(Map<MappingKey, ExternalObjectMapping> mappings) {
        return storeWithMappings(mappings, List.of());
    }

    private static DhbSyncStore storeWithMappings(
            Map<MappingKey, ExternalObjectMapping> mappings,
            List<DhbSyncStore.TransferInboundReceiptCandidate> inboundReceipts) {
        return storeWithMappings(mappings, inboundReceipts, Map.of());
    }

    private static DhbSyncStore storeWithMappings(
            Map<MappingKey, ExternalObjectMapping> mappings,
            List<DhbSyncStore.TransferInboundReceiptCandidate> inboundReceipts,
            Map<String, ManualResolution> manualResolutions) {
        return proxy(DhbSyncStore.class, (proxy, method, args) -> {
            if ("findActiveMapping".equals(method.getName()) && args != null && args.length == 4) {
                UUID tenantId = (UUID) args[0];
                UUID connectorId = (UUID) args[1];
                String sourceObjectType = (String) args[2];
                String sourceObjectId = (String) args[3];
                ExternalObjectMapping exact = mappings.get(key(tenantId, connectorId,
                        sourceObjectType, sourceObjectId));
                if (exact != null) return exact;
                for (Map.Entry<MappingKey, ExternalObjectMapping> entry : mappings.entrySet()) {
                    if (entry.getKey().tenantId().equals(tenantId)
                            && entry.getKey().connectorId().equals(connectorId)
                            && entry.getKey().sourceObjectType().equals(sourceObjectType)
                            && sourceObjectId.equals(entry.getValue().sourceObjectNo())) {
                        return entry.getValue();
                    }
                }
                return null;
            }
            if ("findTransferInboundReceiptCandidates".equals(method.getName())) {
                return inboundReceipts;
            }
            if ("findActiveManualResolution".equals(method.getName())) {
                return manualResolutions.get((String) args[4]);
            }
            if ("resolveProjectionIssues".equals(method.getName())) {
                return null;
            }
            if ("resolveRecoveredProjectionIssues".equals(method.getName())) {
                return null;
            }
            throw new UnsupportedOperationException("Unexpected store call: " + method.getName());
        });
    }

    private static MappingKey key(UUID tenantId, UUID connectorId,
                                  String sourceObjectType, String sourceObjectId) {
        return new MappingKey(tenantId, connectorId, sourceObjectType, sourceObjectId);
    }

    private static <T> T proxy(Class<T> type) {
        return proxy(type, (ignoredProxy, method, ignoredArgs) -> {
            throw new UnsupportedOperationException("Unexpected call: " + method.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler);
    }

    private record MappingKey(UUID tenantId, UUID connectorId,
                              String sourceObjectType, String sourceObjectId) {
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SYNCED", "MANUAL_PROTECTED", "ORDER_CANCELLED"})
    void officialPaymentResourcesAreOwnedDistinctAndFailClosed(String targetState) throws Exception {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID();
        var client=mock(DhbClient.class); var storage=mock(ProductMediaStorage.class);
        var projection=mock(OrderSalesOrderProjectionClient.class);
        var service=new DhbOrderSyncService(mock(DhbSyncStore.class),client,projection,null,
                proxy(HrDhbStaffSyncClient.class),null,3,storage,new DhbAttachmentObjectKeyFactory("fund-attachments"));
        var task=new DhbSyncStore.SyncTaskContext(tenant,UUID.randomUUID(),connector,"orders","ORDER","ACTIVE","https://example.test","secret","ACTIVE",100,1,0,true);
        var callerMethod=DhbOrderSyncService.class.getDeclaredMethod("orderServiceCaller",UUID.class);callerMethod.setAccessible(true);
        var caller=(com.rigour.shared.context.CallerIdentity)callerMethod.invoke(null,tenant);
        var method=DhbOrderSyncService.class.getDeclaredMethod("syncPaymentVouchers",com.rigour.shared.context.CallerIdentity.class,DhbSyncStore.SyncTaskContext.class,DhbClient.Payment.class,String.class,Map.class);
        method.setAccessible(true);
        var attributes=Map.<String,Object>of("resource",List.of(Map.of("old_name","a.png","file_url","https://example.test/a?sign=1"),Map.of("old_name","b.png","file_url","https://example.test/b?sign=2")));
        when(client.downloadAttachment(any(),eq("https://example.test/a?sign=1"))).thenReturn(new DhbClient.DownloadedFile(new byte[]{1},"image/png"));
        when(client.downloadAttachment(any(),eq("https://example.test/b?sign=2"))).thenReturn(new DhbClient.DownloadedFile(new byte[]{2},"image/png"));
        when(projection.syncReceiptVouchers(any(),any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake(targetState,null,null));
        var payment=new DhbClient.Payment("FP1","FP1","FR1","DH1","C1",null,null,null,java.math.BigDecimal.TEN,"pend_receipted",null,null,null,null,null,null,null,null,attributes);
        method.invoke(service,caller,task,payment,"FP1",attributes);
        var captor=org.mockito.ArgumentCaptor.forClass(com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers.class);
        verify(projection).syncReceiptVouchers(any(),captor.capture());
        assertThat(captor.getValue().objectKeys()).hasSize(2).doesNotHaveDuplicates().allSatisfy(key->assertThat(key).startsWith(tenant+"/fund-attachments/FP1/").doesNotContain("?","https:"));
        org.mockito.Mockito.clearInvocations(projection);
        when(client.downloadAttachment(any(),eq("https://example.test/b?sign=2"))).thenThrow(new IllegalStateException("expired"));
        assertThatThrownBy(()->method.invoke(service,caller,task,payment,"FP1",attributes)).hasCauseInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verifyNoInteractions(projection);
        var cancelled=new DhbClient.Payment("FP1","FP1","FR1","DH1","C1",null,null,null,java.math.BigDecimal.TEN,"canceled",null,null,null,null,null,null,null,null,attributes);
        org.mockito.Mockito.clearInvocations(client);
        method.invoke(service,caller,task,cancelled,"FP1",attributes);
        verify(projection).syncReceiptVouchers(any(),captor.capture());
        assertThat(captor.getValue().objectKeys()).isEmpty();
        assertThat(captor.getValue().sourceStatus()).isEqualTo("CANCELLED");
        org.mockito.Mockito.verifyNoInteractions(client);
    }
    @Test void retryRefreshesSourceUrlAndStatusByExactPaymentNumber() throws Exception {
        var client = mock(DhbClient.class);
        var service = new DhbOrderSyncService(mock(DhbSyncStore.class), client, mock(OrderSalesOrderProjectionClient.class), proxy(HrDhbStaffSyncClient.class));
        var connector = new DhbClient.Connector(UUID.randomUUID(), UUID.randomUUID(), "https://example.test", "secret");
        var stale = new DhbClient.Payment("FP1","FP1","FR1","DH1","C1",null,null,null,BigDecimal.TEN,"pend_receipted",null,null,null,null,null,null,null,null,Map.of("resource",List.of(Map.of("file_url","https://a/old"))));
        var fresh = new DhbClient.Payment("FP1","FP1","FR1","DH1","C1",null,null,null,BigDecimal.TEN,"canceled",null,null,null,null,null,null,null,null,Map.of("resource",List.of(Map.of("file_url","https://a/new"))));
        when(client.getPayments(eq(connector), any())).thenAnswer(call -> {
            DhbClient.PaymentQuery query = call.getArgument(1);
            assertThat(query.orderNumber()).isEqualTo("DH1");
            return new DhbClient.Page<>(query.page(), "canceled".equals(query.status()) ? 1 : 0,
                    "canceled".equals(query.status()) ? List.of(fresh) : List.of());
        });
        var method = DhbOrderSyncService.class.getDeclaredMethod("refreshPayment", DhbClient.Connector.class, String.class, String.class);
        method.setAccessible(true);
        assertThat(method.invoke(service, connector, stale.paymentNumber(), stale.orderNumber())).isEqualTo(fresh);
        when(client.getPayments(eq(connector), any())).thenAnswer(call -> new DhbClient.Page<>(((DhbClient.PaymentQuery)call.getArgument(1)).page(),0,List.of()));
        assertThatThrownBy(() -> method.invoke(service,connector,stale.paymentNumber(),stale.orderNumber())).hasCauseInstanceOf(IllegalStateException.class).hasStackTraceContaining("不能使用过期附件链接");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void paymentReplayOnlyProjectsExactSourceAndDoesNotAdvanceWindow(boolean found) {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID(), run = UUID.randomUUID();
        var store = mock(DhbSyncStore.class);
        var client = mock(DhbClient.class);
        var storage = mock(ProductMediaStorage.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var task = new DhbSyncStore.SyncTaskContext(tenant, UUID.randomUUID(), connector,
                "orders", "ORDER", "ACTIVE", "https://example.test", "secret", "ACTIVE", 100, 1, 0, true);
        when(store.loadTask(tenant, task.taskId())).thenReturn(task);
        when(store.beginRun(tenant, null, task.taskId(), null, null)).thenReturn(new DhbSyncStore.SyncRunStarted(run, "unchanged"));
        var attrs = Map.<String,Object>of("resource", List.of(Map.of("file_url", "https://example.test/fresh", "old_name", "proof.png")));
        var target = new DhbClient.Payment("FP1", "FP1", "FR1", "DH1", "C1", null, null, null,
                BigDecimal.TEN, "pend_receipted", Instant.parse("2026-08-01T00:00:00Z"), null,
                null, null, null, null, null, null, attrs);
        var other = new DhbClient.Payment("OTHER", "OTHER", "FR2", "DH2", "C2", null, null, null,
                BigDecimal.TEN, "pend_receipted", target.transactionAt(), null, null, null, null, null, null, null, attrs);
        when(client.getPayments(any(), any())).thenAnswer(call -> {
            DhbClient.PaymentQuery query = call.getArgument(1);
            var rows = found && "pend_receipted".equals(query.status()) ? List.of(other, target) : List.of(other);
            return new DhbClient.Page<>(query.page(), rows.size(), rows);
        });
        when(client.downloadAttachment(any(), any())).thenReturn(new DhbClient.DownloadedFile(new byte[]{1,2}, "image/png"));
        when(projection.syncHistoricalPaymentStatus(any(), any()))
                .thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED", null, null));
        when(projection.syncReceiptVouchers(any(), any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED", null, null));
        var caller = new com.rigour.shared.context.CallerIdentity("SERVICE", actor, tenant, null, null, UUID.randomUUID(),
                0, 0, 0, java.util.Set.of("DHB_PROTECT_HISTORY"), java.util.Set.of("integration:dhb:write"));
        var service = new DhbOrderSyncService(store, client, projection, null, proxy(HrDhbStaffSyncClient.class),
                null, 3, storage, new DhbAttachmentObjectKeyFactory("dev/fund-attachments"));
        var command = new com.rigour.integration.api.v1.model.DhbApiModels.SyncRunCommand(null, null, null, "FUND_PAYMENT", "FP1");
        if (found) {
            var result = service.runOrderPull(caller, task.taskId(), command);
            assertThat(result.status()).isEqualTo("SUCCEEDED");
            assertThat(result.windowFrom()).isNull();
            assertThat(result.windowTo()).isNull();
            verify(projection).syncReceiptVouchers(any(), argThat(c -> c.sourcePaymentNo().equals("FP1")
                    && c.receiptNo().equals("FR1") && c.objectKeys().getFirst().startsWith(tenant + "/dev/fund-attachments/FP1/")));
        } else {
            assertThatThrownBy(() -> service.runOrderPull(caller, task.taskId(), command))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("DHB_PAYMENT_REFRESH_MISSING");
            org.mockito.Mockito.verifyNoInteractions(projection, storage);
        }
        verify(store, org.mockito.Mockito.never()).resolveRecoveredProjectionIssues(any(), any());
        verify(client, org.mockito.Mockito.never()).getOrders(any(), any());
    }

    @Test void cancelledFundDocumentsDoNotDownloadExpiredResources() {
        var client = mock(DhbClient.class);
        var storage = mock(ProductMediaStorage.class);
        var service = new DhbOrderSyncService(mock(DhbSyncStore.class),client,mock(OrderSalesOrderProjectionClient.class),null,
                proxy(HrDhbStaffSyncClient.class),null,3,storage,new DhbAttachmentObjectKeyFactory("fund-attachments"));
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID();
        var attributes = Map.<String,Object>of("resource",List.of(Map.of("file_url","https://a/expired", "old_name", "proof.png")));
        Instant time = Instant.parse("2026-10-01T00:00:00Z");
        var payment = new DhbClient.Payment("FP1","FP1","FR1","DH1","C1",null,null,null,BigDecimal.TEN,"canceled",time,time,time,null,null,null,null,null,attributes);
        var receipt = new DhbClient.Receipt("FR1","FR1","DH1","C1",null,null,null,BigDecimal.TEN,"canceled",time,time,time,null,null,null,null,null,attributes);
        assertThat(preparePaymentFundDocument(service,tenant,connector,"FP1",payment,attributes).sourceAttachmentKeys()).isEmpty();
        assertThat(prepareReceiptFundDocument(service,tenant,connector,"FR1",receipt,attributes).sourceAttachmentKeys()).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(client,storage);
    }

    @Test void missingReceiptMappingParksOnlyThePaymentUntilTheReceiptIsAvailable() throws Exception {
        var store = mock(DhbSyncStore.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(store, mock(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));
        var work = mock(com.rigour.integration.application.port.out.DhbIncrementalWorkStore.class);
        var field = DhbOrderSyncService.class.getDeclaredField("incrementalWork");
        field.setAccessible(true);
        field.set(service, work);
        var tenant = UUID.randomUUID();
        var connector = UUID.randomUUID();
        var task = new DhbSyncStore.SyncTaskContext(tenant, UUID.randomUUID(), connector, "orders",
                "ORDER", "ACTIVE", "https://example.test", "test", "ACTIVE", 100, 1, 0, true);
        var caller = new com.rigour.shared.context.CallerIdentity("SERVICE", UUID.randomUUID(), tenant,
                null, null, UUID.randomUUID(), 0, 0, 0, java.util.Set.of("DHB_PROTECT_HISTORY"), java.util.Set.of());
        var time = Instant.parse("2026-12-29T07:13:12Z");
        var payment = new DhbClient.Payment("P1", "P1", "R1", "D1", "C1", null, null, null,
                BigDecimal.TEN, "pend_receipted", time, time, null, null, null, null, null, null,
                Map.of("resource", List.of()));
        var raw = new DhbSyncStore.RawObjectPersistResult(UUID.randomUUID(), "hash", true);
        when(store.persistRawObject(any(),any(),any(),any(),any(),any(),any(),any(),any())).thenReturn(raw);
        var mapping = mock(ExternalObjectMapping.class);
        when(mapping.internalObjectId()).thenReturn(1L);
        when(mapping.payloadChecksum()).thenReturn("hash");
        when(store.findActiveMapping(any(),any(),any(),eq("P1"))).thenReturn(mapping);
        var fund = mock(com.rigour.order.api.v1.model.FundDocumentDetailView.class);
        when(fund.documentNo()).thenReturn("P1");
        when(fund.sourceDocumentNo()).thenReturn("P1");
        when(fund.directionCode()).thenReturn("PAYMENT");
        when(fund.documentStatusCode()).thenReturn("CONFIRMED");
        when(fund.amount()).thenReturn(BigDecimal.TEN);
        when(fund.occurredTime()).thenReturn(time);
        when(projection.fundDocument(any(),eq(1L))).thenReturn(fund);
        when(projection.syncReceiptVouchers(any(), any())).thenReturn(
                new com.rigour.order.api.v1.model.HistorySyncModels.Intake("PENDING_MAPPING",null,null),
                new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED",null,null));
        var method = DhbOrderSyncService.class.getDeclaredMethod("projectPayment", caller.getClass(),
                task.getClass(), UUID.class, DhbClient.Payment.class);
        method.setAccessible(true);
        var outcome = method.invoke(service,caller,task,UUID.randomUUID(),payment);
        assertThat(outcome).isEqualTo(DhbOrderSyncService.ProjectionOutcome.WAIT_RECEIPT);
        verify(store,org.mockito.Mockito.never()).markRawProcessed(any(),any());
        var item = new com.rigour.integration.application.port.out.DhbIncrementalWorkStore.Item("P1","hash","{}",null);
        var apply = DhbOrderSyncService.class.getDeclaredMethod("applyWork", caller.getClass(), task.getClass(),
                String.class, item.getClass(), java.util.function.Supplier.class);
        apply.setAccessible(true);
        apply.invoke(service, caller, task, "PAYMENT", item,
                (java.util.function.Supplier<Object>) () -> outcome);
        verify(work).waitForReceipt(eq(tenant),eq(connector),eq(item),any());
        assertThat(method.invoke(service,caller,task,UUID.randomUUID(),payment))
                .isEqualTo(DhbOrderSyncService.ProjectionOutcome.DUPLICATE);
        verify(store).markRawProcessed(tenant, raw.rawLandingId());
    }

    @Test void alreadyArchivedPaymentKeysAreReusedWithoutAnotherDownload() throws Exception {
        var client = mock(DhbClient.class);
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(mock(DhbSyncStore.class),client,projection,proxy(HrDhbStaffSyncClient.class));
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID();
        var task = new DhbSyncStore.SyncTaskContext(tenant,UUID.randomUUID(),connector,"orders","ORDER","ACTIVE","https://example.test","secret","ACTIVE",100,1,0,true);
        var attributes = Map.<String,Object>of("resource",List.of(Map.of("file_url","https://a/expired")));
        var payment = new DhbClient.Payment("FP1","FP1","FR1","DH1","C1",null,null,null,BigDecimal.TEN,"pend_receipted",null,null,null,null,null,null,null,null,attributes);
        var caller = new com.rigour.shared.context.CallerIdentity("SERVICE",UUID.randomUUID(),tenant,null,null,UUID.randomUUID(),0,0,0,java.util.Set.of(),java.util.Set.of("order:write"));
        var method = DhbOrderSyncService.class.getDeclaredMethod("syncPaymentVouchers",com.rigour.shared.context.CallerIdentity.class,DhbSyncStore.SyncTaskContext.class,DhbClient.Payment.class,String.class,Map.class,List.class);
        method.setAccessible(true);
        when(projection.syncReceiptVouchers(any(),any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED",null,null));
        var keys = List.of(tenant + "/fund-attachments/FP1/owned.png");
        method.invoke(service,caller,task,payment,"FP1",attributes,keys);
        verify(projection).syncReceiptVouchers(any(),argThat(c -> c.objectKeys().equals(keys) && c.receiptNo().equals("FR1")));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void receiptReplayRetainsExistingVoucherKeys(boolean fund) throws Exception {
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(mock(DhbSyncStore.class), mock(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));
        UUID tenant = UUID.randomUUID();
        Class<?> commandType = fund ? FundDocumentCommand.class : com.rigour.order.api.v1.model.SalesPaymentRecordCommand.class;
        Class<?> detailType = fund ? com.rigour.order.api.v1.model.FundDocumentDetailView.class : com.rigour.order.api.v1.model.SalesPaymentRecordDetailView.class;
        Object command = mock(commandType), current = mock(detailType);
        if (fund) {
            var c = (FundDocumentCommand) command;
            var d = (com.rigour.order.api.v1.model.FundDocumentDetailView) current;
            when(c.voucherKeys()).thenReturn(List.of("incoming", "shared"));
            when(d.voucherKeys()).thenReturn(List.of("manual", "shared")); when(d.id()).thenReturn(1L); when(d.revision()).thenReturn(7);
        } else {
            var c = (com.rigour.order.api.v1.model.SalesPaymentRecordCommand) command;
            var d = (com.rigour.order.api.v1.model.SalesPaymentRecordDetailView) current;
            when(c.voucherKeys()).thenReturn(List.of());
            when(d.voucherKeys()).thenReturn(List.of("manual", "source")); when(d.id()).thenReturn(1L); when(d.revision()).thenReturn(7);
        }
        Class<?> preparedType = Class.forName(DhbOrderSyncService.class.getName() + (fund ? "$PreparedFundDocument" : "$PreparedSalesPayment"));
        var constructor = preparedType.getDeclaredConstructor(String.class, String.class, commandType); constructor.setAccessible(true);
        var method = DhbOrderSyncService.class.getDeclaredMethod(fund ? "upsertFundDocument" : "upsertSalesPayment", UUID.class, ExternalObjectMapping.class, detailType, preparedType); method.setAccessible(true);
        method.invoke(service, tenant, null, current, constructor.newInstance("FR1", "D1", command));
        if (fund) verify(projection).updateFundDocument(any(), eq(1L), argThat(c -> c.revision() == 7 && c.voucherKeys().equals(List.of("manual", "shared", "incoming"))));
        else verify(projection).updateSalesPayment(any(), eq(1L), argThat(c -> c.revision() == 7 && c.voucherKeys().equals(List.of("manual", "source"))));
    }

    @Test
    void alreadyCancelledFundDoesNotRebindRetiredParentOrder() throws Exception {
        var projection = mock(OrderSalesOrderProjectionClient.class);
        var service = new DhbOrderSyncService(mock(DhbSyncStore.class), mock(DhbClient.class), projection, proxy(HrDhbStaffSyncClient.class));
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID();
        var c = mock(FundDocumentCommand.class); var d = mock(com.rigour.order.api.v1.model.FundDocumentDetailView.class);
        when(c.connectorId()).thenReturn(connector); when(d.connectorId()).thenReturn(connector);
        when(c.sourceSystemCode()).thenReturn("DINGHUOBAO"); when(d.sourceSystemCode()).thenReturn("DINGHUOBAO");
        when(c.directionCode()).thenReturn("RECEIPT"); when(d.directionCode()).thenReturn("RECEIPT");
        when(c.documentStatusCode()).thenReturn("CANCELLED"); when(d.documentStatusCode()).thenReturn("CANCELLED");
        when(c.sourceDocumentNo()).thenReturn("FR1"); when(d.sourceDocumentNo()).thenReturn("FR1");
        when(c.sourceOrderNo()).thenReturn("D1"); when(d.sourceOrderNo()).thenReturn("D1");
        when(c.relatedOrderId()).thenReturn(1L); when(d.relatedOrderId()).thenReturn(1L);
        when(c.amount()).thenReturn(BigDecimal.TEN); when(d.amount()).thenReturn(BigDecimal.TEN);
        Class<?> prepared = Class.forName(DhbOrderSyncService.class.getName() + "$PreparedFundDocument");
        var constructor = prepared.getDeclaredConstructor(String.class, String.class, FundDocumentCommand.class); constructor.setAccessible(true);
        var method = DhbOrderSyncService.class.getDeclaredMethod("upsertFundDocument", UUID.class, ExternalObjectMapping.class, com.rigour.order.api.v1.model.FundDocumentDetailView.class, prepared); method.setAccessible(true);
        assertThat(method.invoke(service, tenant, null, d, constructor.newInstance("FR1", "D1", c))).isSameAs(d);
        org.mockito.Mockito.verifyNoInteractions(projection);
        when(c.amount()).thenReturn(BigDecimal.ONE);
        method.invoke(service, tenant, null, d, constructor.newInstance("FR1", "D1", c));
        verify(projection).updateFundDocument(any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2026-08-20T00:00:00Z", "2026-11-20T00:00:00Z"})
    void dailyPaymentStatusDoesNotDownloadHistoricalOrRecentImages(String date) throws Exception {
        var client = mock(DhbClient.class); var projection = mock(OrderSalesOrderProjectionClient.class);
        var store = mock(DhbSyncStore.class);
        var service = new DhbOrderSyncService(store, client, projection, proxy(HrDhbStaffSyncClient.class));
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID();
        var task=new DhbSyncStore.SyncTaskContext(tenant,UUID.randomUUID(),connector,"orders","ORDER","ACTIVE","https://example.test","secret","ACTIVE",100,1,0,true);
        var caller=new com.rigour.shared.context.CallerIdentity("SERVICE",UUID.randomUUID(),tenant,null,null,UUID.randomUUID(),0,0,0,java.util.Set.of("DHB_PROTECT_HISTORY","DHB_PAYMENT_STATUS_ONLY"),java.util.Set.of("order:write"));
        Instant time=Instant.parse(date);
        var payment=new DhbClient.Payment("FP1","FP1","FR1","D1","C1",null,null,null,BigDecimal.TEN,"pend_receipted",time,time,time,null,null,null,null,null,
                Map.of("resource",List.of(Map.of("file_url","https://expired.test/slow-image.png"))));
        when(projection.syncHistoricalPaymentStatus(any(),any())).thenReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake("SYNCED",null,null));
        var method=DhbOrderSyncService.class.getDeclaredMethod("projectPayment",com.rigour.shared.context.CallerIdentity.class,DhbSyncStore.SyncTaskContext.class,UUID.class,DhbClient.Payment.class);method.setAccessible(true);
        assertThat(method.invoke(service,caller,task,UUID.randomUUID(),payment)).isEqualTo(DhbOrderSyncService.ProjectionOutcome.DUPLICATE);
        verify(projection).syncHistoricalPaymentStatus(any(),argThat(c -> c.sourcePaymentNo().equals("FP1") && c.sourceOrderNo().equals("D1") && c.sourceStatus().equals("CONFIRMED")));
        org.mockito.Mockito.verifyNoMoreInteractions(projection); org.mockito.Mockito.verifyNoInteractions(client,store);
        var work = mock(com.rigour.integration.application.port.out.DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "incrementalWork", work);
        org.mockito.Mockito.clearInvocations(projection);
        when(client.getPayments(any(),any())).thenAnswer(call -> {
            DhbClient.PaymentQuery q=call.getArgument(1);
            return new DhbClient.Page<>(q.page(), "pend_receipted".equals(q.status()) ? 1 : 0,
                    "pend_receipted".equals(q.status()) ? List.of(payment) : List.of());
        });
        var scan=DhbOrderSyncService.class.getDeclaredMethod("syncPayments",com.rigour.shared.context.CallerIdentity.class,
                DhbSyncStore.SyncTaskContext.class,UUID.class,Class.forName(DhbOrderSyncService.class.getName()+"$Window"),
                int.class,int.class,DhbOrderSyncService.Counts.class,java.util.function.Consumer.class);scan.setAccessible(true);
        var counts=new DhbOrderSyncService.Counts();
        scan.invoke(service,caller,task,UUID.randomUUID(),null,100,100,counts,(java.util.function.Consumer<String>) ignored -> {});
        assertThat(counts.fetched).isEqualTo(1);assertThat(counts.duplicate).isEqualTo(1);
        org.mockito.Mockito.verifyNoInteractions(work);
        verify(projection).syncHistoricalPaymentStatus(any(),any());
        org.mockito.Mockito.verifyNoMoreInteractions(projection);
    }

}
