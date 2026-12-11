package com.rigour.integration.application.service.dhb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.integration.api.v1.model.DhbApiModels.SyncRunCommand;
import com.rigour.integration.application.port.out.*;
import com.rigour.order.api.v1.model.SalesOrderDetailView;
import com.rigour.order.api.v1.model.ShipmentTransportModels;
import com.rigour.settings.client.BusinessDictionaryBatchClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

/** 发货事实先独立留存，不能以留存成功替代库存履约成功。 */
class DhbShipmentLogisticsBoundaryTest {
    final UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), task = UUID.randomUUID();
    final UUID raw = UUID.randomUUID();
    final Instant from = Instant.parse("2026-11-01T00:00:00Z");
    final Instant to = Instant.parse("2026-11-13T00:00:00Z");
    final DhbSyncStore store = mock(DhbSyncStore.class);
    final DhbClient client = mock(DhbClient.class);
    final OrderSalesOrderProjectionClient order = mock(OrderSalesOrderProjectionClient.class);
    final ErpStockOutProjectionClient erp = mock(ErpStockOutProjectionClient.class);
    final BusinessDictionaryBatchClient dictionaries = mock(BusinessDictionaryBatchClient.class);
    final JsonMapper json = JsonMapper.builder().build();
    DhbOrderSyncService service;

    @BeforeEach
    void setup() {
        when(order.historicalShipmentOrder(any(), any(), anyString(), anyString())).thenReturn(null);
        when(store.loadTask(tenant, task))
                .thenReturn(
                        new DhbSyncStore.SyncTaskContext(
                                tenant,
                                task,
                                connector,
                                "shipments",
                                "ORDER",
                                "ACTIVE",
                                "https://example.test",
                                "test",
                                "ACTIVE",
                                100,
                                1,
                                0,
                                true));
        when(store.beginRun(eq(tenant), any(), eq(task), eq(from), eq(to)))
                .thenAnswer(ignored -> new DhbSyncStore.SyncRunStarted(UUID.randomUUID(), null));
        when(store.persistRawObject(
                        eq(tenant),
                        eq(connector),
                        any(),
                        eq("SHIPMENT_CONTENT"),
                        eq("FH001"),
                        any(),
                        any(),
                        anyMap(),
                        any()))
                .thenReturn(new DhbSyncStore.RawObjectPersistResult(raw, "checksum-1", true));
        when(dictionaries.sync(any(), anyString(), anyCollection()))
                .thenReturn(
                        new BusinessDictionaryBatchClient.Audit(
                                0,
                                Map.of(),
                                List.of(),
                                List.of(
                                        new BusinessDictionaryBatchClient.ResolvedValue(
                                                "COST_CARRIER", "顺丰", "COST_CARRIER", "SF"))));
        when(client.getShipments(any(), any()))
                .thenAnswer(
                        call -> {
                            DhbClient.ShipmentQuery query = call.getArgument(1);
                            return new DhbClient.Page<>(
                                    query.page(),
                                    "F".equals(query.isApi()) ? 1 : 0,
                                    "F".equals(query.isApi())
                                            ? List.of(shipment("DH001"))
                                            : List.of());
                        });
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(
                        new DhbClient.ShipmentDetail(
                                "FH001",
                                Map.of(
                                        "ships_id",
                                        "D1",
                                        "type_id",
                                        "10",
                                        "status",
                                        "receivedin",
                                        "orders_num",
                                        "DH001",
                                        "stock_name",
                                        "来源仓库",
                                        "logistics_name",
                                        "顺丰",
                                        "express_num",
                                        "SF001",
                                        "list",
                                        List.of(Map.of("goods_num", "G1", "ships_number", 3)))));
        when(order.syncShipmentTransport(any(), any()))
                .thenAnswer(
                        call ->
                                new ShipmentTransportModels.Source(
                                        "source-1", "cost-1", call.getArgument(1), null, false));
        service =
                new DhbOrderSyncService(
                        store,
                        client,
                        order,
                        erp,
                        mock(HrDhbStaffSyncClient.class),
                        dictionaries,
                        1);
    }

    void mappedSalesOrder() {
        when(store.findActiveMapping(tenant, connector, "SALES_ORDER", "DH001"))
                .thenReturn(
                        new DhbSyncStore.ExternalObjectMapping(
                                UUID.randomUUID(),
                                "SALES_ORDER",
                                "DH001",
                                "DH001",
                                "ORDER",
                                "SALES_ORDER",
                                11L,
                                "SO001",
                                "ACTIVE",
                                "order-checksum"));
        when(order.salesOrder(any(), eq(11L)))
                .thenReturn(
                        json.readValue(
                                "{\"id\":11,\"customerCodeSnapshot\":\"CUS1\",\"regionCode\":\"WH\"}",
                                SalesOrderDetailView.class));
    }

    DhbClient.Shipment shipment(String orderNo) {
        return shipment(orderNo, "顺丰", "SF001");
    }

    DhbClient.Shipment shipment(String orderNo, String carrier, String trackingNumber) {
        return new DhbClient.Shipment(
                "D1",
                "FH001",
                orderNo,
                "receivedin",
                "已发货",
                "10",
                "销售出库",
                "CUS1",
                "星河门店",
                null,
                "W1",
                "来源仓库",
                null,
                from.plusSeconds(60),
                carrier,
                trackingNumber,
                null,
                from,
                from.plusSeconds(60),
                Map.of());
    }

    com.rigour.integration.api.v1.model.DhbApiModels.SyncRunView run() {
        return service.runOrderPull(
                DhbSyncOrchestrationService.serviceCaller(tenant),
                task,
                new SyncRunCommand(from, to, null, null, null, "SHIPMENT"),
                500,
                ignored -> {});
    }

    @Test
    void logisticsCanUseConfirmedHistoricalOrderWithoutReplayingStock() {
        when(client.getShipmentContent(any(), eq("FH001"))).thenReturn(logisticsDetail("极兔速递", "JT001"));
        when(order.historicalShipmentOrder(any(),eq(connector),eq("FH001"),eq("DH001"))).thenReturn(11L);
        when(order.salesOrder(any(),eq(11L))).thenReturn(json.readValue("{\"id\":11}",SalesOrderDetailView.class));
        runLogistics();
        verify(order).syncShipmentTransport(any(),argThat(c -> Long.valueOf(11).equals(c.salesOrderId())));
        verifyNoInteractions(erp);
    }

    @Test
    void scheduledLogisticsRetriesAFormerlyUnnumberedShipmentOutsideTheNextScan() {
        mappedSalesOrder();
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "incrementalWork", work);
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(logisticsDetail("极兔速递", ""), logisticsDetail("极兔速递", "JT001"));

        runLogistics();
        verify(order, never()).syncShipmentTransport(any(), any());
        var pending = ArgumentCaptor.forClass(DhbIncrementalWorkStore.Item.class);
        verify(work).complete(eq(tenant), eq(connector), eq("SHIPMENT_LOGISTICS"),
                pending.capture(), eq(false), any());

        when(work.pending(eq(tenant), eq(connector), eq("SHIPMENT_LOGISTICS"), anyInt(), any()))
                .thenReturn(List.of(pending.getValue()));
        doAnswer(call -> new DhbClient.Page<>(
                        call.<DhbClient.ShipmentQuery>getArgument(1).page(), 0, List.of()))
                .when(client).getShipments(any(), any());
        runLogistics();
        var command = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order).syncShipmentTransport(any(), command.capture());
        assertThat(command.getValue().shipmentNo()).isEqualTo("FH001");
        assertThat(command.getValue().salesOrderId()).isEqualTo(11L);
        assertThat(command.getValue().trackingNumbers()).containsExactly("JT001");
        verify(work).complete(eq(tenant), eq(connector), eq("SHIPMENT_LOGISTICS"),
                eq(pending.getValue()), eq(true), any());
        verifyNoInteractions(erp);
        verify(order, never()).createSalesShipment(any(), any());
    }

    @Test
    void scheduledLogisticsIncludesPreviouslyUnseenImmediateDeliveryWithoutInventoryProjection() {
        mappedSalesOrder();
        doAnswer(call -> {
            DhbClient.ShipmentQuery query = call.getArgument(1);
            var shipments = "F".equals(query.isApi())
                    ? List.of(shipment("DH001", "立即送", null)) : List.<DhbClient.Shipment>of();
            return new DhbClient.Page<>(query.page(), shipments.size(), shipments);
        }).when(client).getShipments(any(), any());
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(logisticsDetail("立即送", ""));
        runLogistics();
        var command = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order).syncShipmentTransport(any(), command.capture());
        assertThat(command.getValue().employeeImmediateDelivery()).isTrue();
        assertThat(command.getValue().deliveryModeCode()).isEqualTo("SELF");
        assertThat(command.getValue().carrierCode()).isNull();
        assertThat(command.getValue().trackingNumbers()).isEmpty();
        assertThat(command.getValue().salesOrderId()).isEqualTo(11L);
        verifyNoInteractions(erp);
    }

    private DhbClient.ShipmentDetail logisticsDetail(String carrier, String tracking) {
        return new DhbClient.ShipmentDetail("FH001", Map.of(
                "ships_id", "D1", "type_id", "10", "status", "receivedin",
                "orders_num", "DH001", "ships_date", "2026-11-02 10:30:00",
                "logistics_name", carrier, "express_num", tracking));
    }

    private void runLogistics() {
        service.runOrderPull(DhbSyncOrchestrationService.serviceCaller(tenant), task,
                new SyncRunCommand(from, to, null, null, null, "SHIPMENT_LOGISTICS"),
                500, ignored -> {});
    }

    @Test
    void detailExplicitlyWithoutTrackingNeverCreatesTransportButRetainsNativeShipmentWork() {
        mappedSalesOrder();
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(
                        new DhbClient.ShipmentDetail(
                                "FH001",
                                Map.of(
                                        "ships_id",
                                        "D1",
                                        "orders_num",
                                        "DH001",
                                        "type_id",
                                        "10",
                                        "status",
                                        "receivedin",
                                        "express_num",
                                        "")));
        var result = run();
        verify(order, never()).syncShipmentTransport(any(), any());
        verify(dictionaries, never()).sync(any(), eq("DHB_SHIPMENT_LOGISTICS"), anyCollection());
        assertThat(result.errorMessage()).doesNotContain("物流已保存");
        verify(store)
                .markRawFailed(
                        eq(tenant),
                        eq(raw),
                        eq("DHB_SHIPMENT_WAREHOUSE_MAPPING_MISSING"),
                        anyString());
    }

    @Test
    void trackingExtractionSplitsPackagesAndDoesNotUseStaleSummaryAfterExplicitClear() {
        assertThat(
                        DhbShipmentTransportMapper.trackingNumbers(
                                Map.of("detail", Map.of("express_num", "SF001,SF002；SF001"))))
                .containsExactly("SF001", "SF002");
        assertThat(
                        DhbShipmentTransportMapper.trackingNumbers(
                                Map.of("detail", Map.of("express_num", "")), shipment("DH001")))
                .isEmpty();
        assertThat(
                        DhbShipmentTransportMapper.trackingNumbers(
                                Map.of("detail", Map.of("express_num", 12345)), shipment("DH001")))
                .isEmpty();
        assertThat(DhbShipmentTransportMapper.trackingNumbers(Map.of(), shipment("DH001")))
                .containsExactly("SF001");
        assertThat(DhbShipmentTransportMapper.trackingNotProvided(
                        Map.of("detail", Map.of("express_num", "未添加"),
                                "list", Map.of("express_num", "SF001")), null))
                .isFalse();
        assertThat(DhbShipmentTransportMapper.trackingNotProvided(
                        Map.of("detail", Map.of("express_num", "未添加")), shipment("DH001")))
                .isFalse();
    }

    @Test
    void missingWarehouseDoesNotBlockLogisticsOrPretendInventoryWasProcessed() {
        mappedSalesOrder();
        var result = run();
        var command = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order).syncShipmentTransport(any(), command.capture());
        assertThat(command.getValue().salesOrderId()).isEqualTo(11L);
        assertThat(command.getValue().warehouseId()).isNull();
        assertThat(command.getValue().carrierCode()).isEqualTo("SF");
        assertThat(command.getValue().trackingNumbers()).containsExactly("SF001");
        assertThat(command.getValue().goods()).hasSize(1);
        assertThat(command.getValue().sourceFields()).containsEntry("stock_name", "来源仓库");
        assertThat(json.writeValueAsString(command.getValue()))
                .doesNotContain("billAmount", "freightAmount");
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.acceptedCount()).isZero();
        assertThat(result.rejectedCount()).isEqualTo(1);
        assertThat(result.errorMessage())
                .contains("1张销售发货的物流已保存", "已出库发货", "库存台账待补齐")
                .doesNotContain("checkpoint");
        verify(store)
                .markRawFailed(
                        eq(tenant),
                        eq(raw),
                        eq("DHB_SHIPMENT_WAREHOUSE_MAPPING_MISSING"),
                        anyString());
        verify(store, never()).markRawProcessed(any(), any());
        verifyNoInteractions(erp);
        verify(order, never()).createSalesShipment(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"送货上门, ''", "送货上门, 未添加"})
    void immediateDeliveryInCarrierFieldProjectsSelfDeliveryWithoutTracking(
            String mode, String trackingNumber) {
        mappedSalesOrder();
        org.mockito.Mockito.doAnswer(call -> {
            DhbClient.ShipmentQuery query = call.getArgument(1);
            var shipments = "F".equals(query.isApi())
                    ? List.of(shipment("DH001", "立即送", null)) : List.<DhbClient.Shipment>of();
            return new DhbClient.Page<>(query.page(), shipments.size(), shipments);
        }).when(client).getShipments(any(), any());
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(new DhbClient.ShipmentDetail(
                        "FH001",
                        Map.of(
                                "ships_id", "D1",
                                "type_id", "10",
                                "status", "receivedin",
                                "orders_num", "DH001",
                                "logistics_name", "立即送",
                                "distribution_mode_name", mode,
                                "express_num", trackingNumber)));
        run();
        var command = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order).syncShipmentTransport(any(), command.capture());
        assertThat(command.getValue().employeeImmediateDelivery()).isTrue();
        assertThat(command.getValue().carrierCode()).isNull();
        assertThat(command.getValue().trackingNumbers()).isEmpty();
        assertThat(command.getValue().salesOrderId()).isEqualTo(11L);
        verify(dictionaries, never()).sync(any(), eq("DHB_SHIPMENT_LOGISTICS"), anyCollection());
    }

    @ParameterizedTest
    @CsvSource({"极兔速递, 立即送, 未添加", ", 立即送, 未添加", "极兔速递, 快递, ''"})
    void shipmentWithoutTrackingNeedsExactImmediateDeliveryCarrier(
            String carrier, String mode, String trackingNumber) {
        mappedSalesOrder();
        var detail = new HashMap<String, Object>(Map.of(
                "ships_id", "D1", "type_id", "10", "status", "receivedin",
                "orders_num", "DH001", "distribution_mode_name", mode, "express_num", trackingNumber));
        if (carrier != null) detail.put("logistics_name", carrier);
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(new DhbClient.ShipmentDetail("FH001", detail));
        run();
        verify(order, never()).syncShipmentTransport(any(), any());
    }

    @Test
    void numericTrackingIsNotMissingEvenWhenItCannotBeUsedForDeduplication() {
        mappedSalesOrder();
        when(client.getShipmentContent(any(), eq("FH001"))).thenReturn(new DhbClient.ShipmentDetail(
                "FH001", Map.of("ships_id", "D1", "type_id", "10", "status", "receivedin",
                        "orders_num", "DH001", "logistics_name", "立即送", "express_num", 12345L)));
        run();
        verify(order, never()).syncShipmentTransport(any(), any());
    }

    @ParameterizedTest
    @CsvSource({
        "顺丰, SF, THIRD_PARTY",
        "极兔速递, JT, THIRD_PARTY",
        "自营配送, , SELF",
        "自配送, , SELF",
        "未知承运方, ,",
        "自营配送, SF,",
        ", ,"
    })
    void doorDeliveryUsesOnlyTheCurrentShipmentsCarrierEvidence(
            String carrierName, String verifiedCarrierCode, String expectedMode) {
        mappedSalesOrder();
        var detail = new HashMap<String, Object>(Map.of(
                "ships_id", "D1", "type_id", "10", "status", "receivedin", "orders_num", "DH001",
                "distribution_mode_id", "85985", "distribution_mode_name", "送货上门",
                "express_num", "SF001"));
        if (carrierName != null) detail.put("logistics_name", carrierName);
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(new DhbClient.ShipmentDetail("FH001", detail));
        var resolutions = new ArrayList<BusinessDictionaryBatchClient.ResolvedValue>();
        if (verifiedCarrierCode != null)
            resolutions.add(new BusinessDictionaryBatchClient.ResolvedValue(
                    "COST_CARRIER", carrierName, "COST_CARRIER", verifiedCarrierCode));
        when(dictionaries.sync(any(), eq("DHB_SHIPMENT_LOGISTICS"), anyCollection()))
                .thenReturn(new BusinessDictionaryBatchClient.Audit(0, Map.of(), List.of(), resolutions));

        run();

        var command = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order).syncShipmentTransport(any(), command.capture());
        assertThat(command.getValue().deliveryModeCode()).isEqualTo(expectedMode);
        assertThat(command.getValue().deliveryModeName()).isEqualTo("送货上门");
        assertThat(DhbShipmentTransportMapper.map(command.getValue().sourceFields().get("detail")))
                .containsEntry("distribution_mode_id", "85985");
        verify(dictionaries, never()).sync(any(), eq("DHB_SHIPMENT_LOGISTICS"),
                argThat(observations -> observations.stream()
                        .anyMatch(observation -> "COST_DELIVERY_MODE".equals(observation.dictionaryCode()))));
    }

    @Test
    void recognizedExpressProjectsTheResolvedModeAndPreservesTheSourceName() {
        mappedSalesOrder();
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(new DhbClient.ShipmentDetail("FH001", Map.of(
                        "ships_id", "D1", "type_id", "10", "status", "receivedin", "orders_num", "DH001",
                        "distribution_mode_id", "85984", "distribution_mode_name", "快递",
                        "express_num", "SF001")));
        when(dictionaries.sync(any(), eq("DHB_SHIPMENT_LOGISTICS"), anyCollection()))
                .thenReturn(new BusinessDictionaryBatchClient.Audit(0, Map.of(), List.of(), List.of(
                        new BusinessDictionaryBatchClient.ResolvedValue(
                                "COST_DELIVERY_MODE", "85984", "COST_DELIVERY_MODE", "THIRD_PARTY"))));

        run();

        var command = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order).syncShipmentTransport(any(), command.capture());
        assertThat(command.getValue().deliveryModeCode()).isEqualTo("THIRD_PARTY");
        assertThat(command.getValue().deliveryModeName()).isEqualTo("快递");
    }

    @Test
    void unavailableSourceOrderNeverInventsAnOrderOrAssociatesLogistics() {
        var result = run();
        assertThat(result.status()).isEqualTo("PARTIAL");
        verify(order, never()).syncShipmentTransport(any(), any());
        verify(order, never()).createSalesOrder(any(), any());
        verify(store)
                .markRawFailed(
                        eq(tenant), eq(raw), eq("DHB_SHIPMENT_SOURCE_ORDER_MISMATCH"), anyString());
        verifyNoInteractions(erp);
    }

    @Test
    void missingGoodsMappingAlsoLeavesLogisticsSavedAndInventoryUntouched() {
        mappedSalesOrder();
        when(store.findActiveMapping(tenant, connector, "WAREHOUSE", "W1"))
                .thenReturn(
                        new DhbSyncStore.ExternalObjectMapping(
                                UUID.randomUUID(),
                                "WAREHOUSE",
                                "W1",
                                "W1",
                                "ERP",
                                "WAREHOUSE",
                                3L,
                                "W001",
                                "ACTIVE",
                                "warehouse-checksum"));
        var result = run();
        verify(order).syncShipmentTransport(any(), argThat(c -> c.warehouseId().equals(3L)));
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.errorMessage()).contains("1张销售发货的物流已保存");
        verify(store, never()).markRawProcessed(any(), any());
        verifyNoInteractions(erp);
        verify(order, never()).createSalesShipment(any(), any());
    }

    @Test
    void missingSalesTargetIsRejectedWithoutWritingLogistics() {
        mappedSalesOrder();
        when(order.salesOrder(any(), eq(11L))).thenReturn(null);
        assertThat(run().status()).isEqualTo("PARTIAL");
        verify(order, never()).syncShipmentTransport(any(), any());
        verify(store)
                .markRawFailed(
                        eq(tenant), eq(raw), eq("DHB_SHIPMENT_ORDER_TARGET_MISSING"), anyString());
        verifyNoInteractions(erp);
    }

    @Test
    void deletedSalesTarget404IsAnExplicitMappingIssueWithoutRecreatingTheOrder() {
        mappedSalesOrder();
        when(order.salesOrder(any(), eq(11L)))
                .thenThrow(new RestClientResponseException("not found", 404, "Not Found", null, null, null));
        assertThat(run().status()).isEqualTo("PARTIAL");
        verify(store)
                .markRawFailed(
                        eq(tenant), eq(raw), eq("DHB_SHIPMENT_ORDER_TARGET_MISSING"), anyString());
        verify(order, never()).createSalesOrder(any(), any());
        verify(order, never()).syncShipmentTransport(any(), any());
        verifyNoInteractions(erp);
    }

    @Test
    void unavailableSalesTargetRemainsRetryableRatherThanAMissingMapping() {
        mappedSalesOrder();
        when(order.salesOrder(any(), eq(11L)))
                .thenThrow(new RestClientResponseException("unavailable", 503, "Unavailable", null, null, null));
        assertThat(run().status()).isEqualTo("PARTIAL");
        verify(store)
                .markRawFailed(
                        eq(tenant), eq(raw), eq("DHB_SHIPMENT_PROJECTION_FAILED"), anyString());
        verify(order, never()).createSalesOrder(any(), any());
        verifyNoInteractions(erp);
    }

    @Test
    void failedLogisticsWriteIsNotReportedAsPreservedAndCanBeRetriedWithSameIdentity() {
        mappedSalesOrder();
        when(order.syncShipmentTransport(any(), any()))
                .thenThrow(new IllegalStateException("unavailable"))
                .thenAnswer(
                        call ->
                                new ShipmentTransportModels.Source(
                                        "source-1", "cost-1", call.getArgument(1), null, false));
        var failed = run();
        assertThat(failed.errorMessage()).doesNotContain("物流已留存");
        var retried = run();
        assertThat(retried.errorMessage()).contains("1张销售发货的物流已保存");
        var commands = ArgumentCaptor.forClass(ShipmentTransportModels.Command.class);
        verify(order, times(2)).syncShipmentTransport(any(), commands.capture());
        assertThat(commands.getAllValues().getFirst()).isEqualTo(commands.getAllValues().getLast());
        verifyNoInteractions(erp);
    }

    @Test
    void emptyLogisticsResponseCannotBeCountedAsSaved() {
        mappedSalesOrder();
        when(order.syncShipmentTransport(any(), any())).thenReturn(null);
        assertThat(run().errorMessage()).doesNotContain("物流已留存");
        verify(store)
                .markRawFailed(
                        eq(tenant), eq(raw), eq("DHB_SHIPMENT_PROJECTION_FAILED"), anyString());
        verifyNoInteractions(erp);
    }

    @Test
    void missingOrderIsFetchedByExactNumberAndSpecificCustomerFailureIsRetained() {
        when(client.getOrderContent(any(), eq("DH001")))
                .thenReturn(
                        new DhbClient.OrderDetail(
                                "DH001",
                                "stockup",
                                java.math.BigDecimal.TEN,
                                Map.of(
                                        "ClientNO",
                                        "CUS-MISSING",
                                        "OrderDate",
                                        "2026-11-12 10:00:00")));
        when(store.persistRawObject(
                        any(),
                        any(),
                        any(),
                        eq("ORDER_DETAIL"),
                        eq("DH001"),
                        any(),
                        any(),
                        anyMap(),
                        any()))
                .thenReturn(
                        new DhbSyncStore.RawObjectPersistResult(
                                UUID.randomUUID(), "source-order", true));
        assertThat(run().status()).isEqualTo("PARTIAL");
        verify(client).getOrderContent(any(), eq("DH001"));
        verify(client, never()).getOrders(any(), any());
        verify(store)
                .markRawFailed(
                        eq(tenant),
                        eq(raw),
                        eq("DHB_ORDER_MAPPING_MISSING"),
                        argThat(
                                m ->
                                        m.contains("DH001")
                                                && m.contains("客户")
                                                && m.contains("CUS-MISSING")));
        verify(order, never()).createSalesOrder(any(), any());
        verify(order, never()).syncShipmentTransport(any(), any());
    }

    @Test
    void shipmentFailureRemainsPendingEvenWhenItsLogisticsWasSaved() {
        mappedSalesOrder();
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "incrementalWork", work);
        when(work.pendingCount(tenant, connector, "SHIPMENT")).thenReturn(1L);
        assertThat(run().errorMessage()).contains("物流已保存", "1 条单据待处理");
        verify(work).waitForManual(eq(tenant), eq(connector), eq("SHIPMENT"), any(), any());
    }

    @Test
    void shipmentWindowReadsCurrentFactsBeforeReviewingHistoricalDependencies() {
        mappedSalesOrder();
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "incrementalWork", work);
        when(work.pending(eq(tenant), eq(connector), eq("SHIPMENT"), eq(100), any()))
                .thenReturn(List.of());
        run();
        var sequence = inOrder(client, work);
        sequence.verify(client).getShipmentContent(any(), eq("FH001"));
        sequence.verify(work).pending(eq(tenant), eq(connector), eq("SHIPMENT"), eq(100), any());
        verify(client, never()).getShipmentContent(any(), eq("FH-OUTSIDE"));
        verify(client).getShipmentContent(any(), eq("FH001"));
        verify(order).syncShipmentTransport(any(), any());
        verify(work).waitForManual(eq(tenant), eq(connector), eq("SHIPMENT"), any(), any());
    }

    @Test
    void unchangedAppliedShipmentSkipsDetailAndNeverRecreatesCost() {
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "incrementalWork", work);
        when(work.stage(eq(tenant), eq(connector), eq("SHIPMENT"), anyList(), any()))
                .thenReturn(Set.of("FH001"));
        assertThat(run().duplicateCount()).isEqualTo(1L);
        verify(client, never()).getShipmentContent(any(), any());
        verifyNoInteractions(order, erp);
    }

    @Test
    void singleShipmentReplayUsesActualLowercaseDetailShippingTimeWithoutListSummary() {
        mappedSalesOrder();
        when(store.beginRun(eq(tenant), any(), eq(task), isNull(), isNull()))
                .thenReturn(new DhbSyncStore.SyncRunStarted(UUID.randomUUID(), null));
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(
                        new DhbClient.ShipmentDetail(
                                "FH001",
                                Map.of(
                                        "ships_id",
                                        "D1",
                                        "orders_num",
                                        "DH001",
                                        "type_id",
                                        "10",
                                        "status",
                                        "receivedin",
                                        "ships_date",
                                        "2026-11-13 11:16:28",
                                        "create_date",
                                        "2026-11-13 11:16:18",
                                        "update_date",
                                        "2026-11-13 11:16:54",
                                        "express_num",
                                        "SF001")));
        service.runOrderPull(
                DhbSyncOrchestrationService.serviceCaller(tenant),
                task,
                new SyncRunCommand(null, null, null, "SALES_SHIPMENT", "FH001"),
                100,
                x -> {});
        verify(order)
                .syncShipmentTransport(
                        any(),
                        argThat(c -> c.shipTime().equals(Instant.parse("2026-11-13T03:16:28Z"))));
        verify(store)
                .markRawFailed(
                        eq(tenant),
                        eq(raw),
                        eq("DHB_SHIPMENT_WAREHOUSE_MAPPING_MISSING"),
                        anyString());
        verify(client, never()).getShipments(any(), any());
        verifyNoInteractions(erp);
    }

    @Test
    void sourceShippingUnitWinsOverSalesPackagingUnitWithoutChangingShippingQuantity() {
        for (var m : List.of(
                new DhbSyncStore.ExternalObjectMapping(UUID.randomUUID(),"PRODUCT_SPU","G1","G1","ERP","PRODUCT",7L,"G1","ACTIVE",null),
                new DhbSyncStore.ExternalObjectMapping(UUID.randomUUID(),"PRODUCT_SKU","G1::0","G1::0","ERP","PRODUCT_VARIANT",8L,"SKU8","ACTIVE",null)))
            when(store.findActiveMapping(tenant,connector,m.sourceObjectType(),m.sourceObjectId())).thenReturn(m);
        var original = json.readValue("""
                {"id":11,"lines":[{"id":31,"productId":7,"productVariantId":8,"productNameSnapshot":"面","unitCode":"CASE"}]}
                """, SalesOrderDetailView.class);
        List<com.rigour.order.api.v1.model.SalesShipmentLineCommand> lines =
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "shipmentLines", tenant,connector,"FH001",
                        Map.of("list",List.of(Map.of("goods_num","G1","options_id","0","ships_number",36,
                                "ships_units_name","桶","order_units_name","箱","base_units_name","桶",
                                "orders_units","container_units","conversion_number",12))),original,false);
        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line.unitCode()).isEqualTo("BUCKET");
            assertThat(line.shippedQuantity()).isEqualByComparingTo("36");
            assertThat(line.salesOrderLineId()).isEqualTo(31L);
        });
    }

    @Test
    void historicalShipmentRequiresOriginalLineIdentityAndVerifiedPackagingConversion() {
        for (var m : List.of(
                new DhbSyncStore.ExternalObjectMapping(UUID.randomUUID(),"PRODUCT_SPU","G1","G1","ERP","PRODUCT",7L,"G1","ACTIVE",null),
                new DhbSyncStore.ExternalObjectMapping(UUID.randomUUID(),"PRODUCT_SKU","G1::0","G1::0","ERP","PRODUCT_VARIANT",8L,"SKU8","ACTIVE",null)))
            when(store.findActiveMapping(tenant,connector,m.sourceObjectType(),m.sourceObjectId())).thenReturn(m);
        var order = json.readValue("""
                {"id":11,"lines":[{"id":31,"sourceLineId":"42","productId":7,"productVariantId":8,"quantity":3,"unitCode":"BOX"}]}
                """, SalesOrderDetailView.class);
        var row = new HashMap<String,Object>(Map.of("goods_num","G1","options_id","0","ships_number",36,
                "ships_units_name","桶","orders_list_id",42,"orders_list_info",Map.of("orders_list_id",42,
                        "order_units_name","箱","base_units_name","桶","shiped_number",36,"conversion_number",12)));
        Runnable check = () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "shipmentLines",tenant,connector,"FH001",Map.of("list",List.of(row)),order,true);
        check.run();
        row.put("ships_number",37);
        assertThatThrownBy(check::run).hasMessageContaining("历史发货明细");
        row.put("ships_number",36);
        row.put("orders_list_id",43);
        assertThatThrownBy(check::run).hasMessageContaining("历史发货明细");
    }

    @Test
    void freshDetailShippingTimeTakesPrecedenceOverOlderListSummary() {
        mappedSalesOrder();
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(
                        new DhbClient.ShipmentDetail(
                                "FH001",
                                Map.of(
                                        "ships_id",
                                        "D1",
                                        "orders_num",
                                        "DH001",
                                        "type_id",
                                        "10",
                                        "status",
                                        "receivedin",
                                        "ships_date",
                                        "2026-11-13 11:16:28")));
        run();
        verify(order)
                .syncShipmentTransport(
                        any(),
                        argThat(c -> c.shipTime().equals(Instant.parse("2026-11-13T03:16:28Z"))));
        verifyNoInteractions(erp);
    }

    @Test
    void singleReplayWithOnlyLowercaseDetailCompletesNativeShipmentAndPreservesShippingFields() {
        mappedSalesOrder();
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "incrementalWork", work);
        var pendingItem = new DhbIncrementalWorkStore.Item("FH001", "original-version", "{}", from);
        when(work.find(tenant, connector, "SHIPMENT", "FH001")).thenReturn(pendingItem);
        when(work.awaitingManual(eq(tenant), eq(connector), eq("SHIPMENT"), anySet())).thenReturn(Set.of("FH001"));
        when(order.salesOrder(any(), eq(11L)))
                .thenReturn(
                        json.readValue(
                                """
                                {"id":11,"orderNo":"SO001","customerCodeSnapshot":"CUS1","regionCode":"WH","lines":[
                                  {"id":31,"productId":7,"productVariantId":8,"productNameSnapshot":"原单商品","unitCode":"CASE"}]}
                                """,
                                SalesOrderDetailView.class));
        for (var m :
                List.of(
                        new DhbSyncStore.ExternalObjectMapping(
                                UUID.randomUUID(),
                                "WAREHOUSE",
                                "W1",
                                "W1",
                                "ERP",
                                "WAREHOUSE",
                                3L,
                                "W001",
                                "ACTIVE",
                                null),
                        new DhbSyncStore.ExternalObjectMapping(
                                UUID.randomUUID(),
                                "PRODUCT_SPU",
                                "G1",
                                "G1",
                                "ERP",
                                "PRODUCT",
                                7L,
                                "G1",
                                "ACTIVE",
                                null),
                        new DhbSyncStore.ExternalObjectMapping(
                                UUID.randomUUID(),
                                "PRODUCT_SKU",
                                "G1::0",
                                "G1::0",
                                "ERP",
                                "PRODUCT_VARIANT",
                                8L,
                                "SKU8",
                                "ACTIVE",
                                null),
                        new DhbSyncStore.ExternalObjectMapping(
                                UUID.randomUUID(),
                                "ERP_STOCK_OUT",
                                "FH001",
                                "FH001",
                                "ERP",
                                "STOCK_OUT_ORDER",
                                400L,
                                "CK400",
                                "ACTIVE",
                                null)))
            when(store.findActiveMapping(
                            tenant, connector, m.sourceObjectType(), m.sourceObjectId()))
                    .thenReturn(m);
        when(store.beginRun(eq(tenant), any(), eq(task), isNull(), isNull()))
                .thenReturn(new DhbSyncStore.SyncRunStarted(UUID.randomUUID(), null));
        when(client.getShipmentContent(any(), eq("FH001")))
                .thenReturn(
                        new DhbClient.ShipmentDetail(
                                "FH001",
                                Map.of(
                                        "ships_id",
                                        "D1",
                                        "orders_num",
                                        "DH001",
                                        "type_id",
                                        "10",
                                        "status",
                                        "receivedin",
                                        "stock_num",
                                        "W1",
                                        "ships_date",
                                        "2026-11-13 11:16:28",
                                        "logistics_name",
                                        "顺丰",
                                        "express_num",
                                        List.of("SF001", "SF002"),
                                        "list",
                                        List.of(
                                                Map.of(
                                                        "goods_num",
                                                        "G1",
                                                        "options_id",
                                                        "0",
                                                        "ships_number",
                                                        3)))));
        when(order.createSalesShipment(any(), any()))
                .thenReturn(
                        json.readValue(
                                "{\"id\":500,\"shipmentNo\":\"FH500\"}",
                                com.rigour.order.api.v1.model.SalesShipmentDetailView.class));
        var result =
                service.runOrderPull(
                        DhbSyncOrchestrationService.serviceCaller(tenant),
                        task,
                        new SyncRunCommand(null, null, null, "SALES_SHIPMENT", "FH001"),
                        100,
                        x -> {});
        assertThat(result.status()).isEqualTo("SUCCEEDED");
        verify(work).complete(eq(tenant), eq(connector), eq("SHIPMENT"), eq(pendingItem), eq(true), any());
        verify(work, never()).waitForManual(any(), any(), any(), any(), any());
        verify(order)
                .createSalesShipment(
                        any(),
                        argThat(
                                c ->
                                        c.shipTime().equals(Instant.parse("2026-11-13T03:16:28Z"))
                                                && "顺丰".equals(c.logisticsCompany())
                                                && "SF001,SF002".equals(c.trackingNo())
                                                && c.stockOutOrderId().equals(400L)));
        verify(client, never()).getShipments(any(), any());
        verifyNoInteractions(erp);
    }

    @Test
    void singleObjectReplayAcknowledgesOnlyItsOriginalQueuedFingerprint() {
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "incrementalWork", work);
        var item = new DhbIncrementalWorkStore.Item("FH001", "queued", "{}", from);
        when(work.find(tenant, connector, "SHIPMENT", "FH001")).thenReturn(item);
        when(store.beginRun(eq(tenant), any(), eq(task), isNull(), isNull()))
                .thenReturn(new DhbSyncStore.SyncRunStarted(UUID.randomUUID(), null));
        service.runOrderPull(
                DhbSyncOrchestrationService.serviceCaller(tenant),
                task,
                new SyncRunCommand(null, null, null, "SALES_SHIPMENT", "FH001"),
                100,
                x -> {});
        verify(work).waitForManual(eq(tenant), eq(connector), eq("SHIPMENT"), eq(item), any());
        verify(client, never()).getShipments(any(), any());
    }

    @Test
    void dependencyRefreshInvalidatesMissingMappingCacheAndPreservesActualShippingFact() {
        mappedSalesOrder();
        var repair = mock(DhbShipmentDependencyRepair.class);
        var session = mock(DhbShipmentDependencyRepair.Session.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "shipmentDependencyRepair", repair);
        when(repair.session(tenant, connector, 500)).thenReturn(session);
        when(session.refresh(anyList()))
                .thenAnswer(
                        call -> {
                            if (call.getArgument(0).equals(List.of("WAREHOUSE"))) {
                                when(store.findActiveMapping(tenant, connector, "WAREHOUSE", "W1"))
                                        .thenReturn(
                                                new DhbSyncStore.ExternalObjectMapping(
                                                        UUID.randomUUID(),
                                                        "WAREHOUSE",
                                                        "W1",
                                                        "W1",
                                                        "ERP",
                                                        "WAREHOUSE",
                                                        3L,
                                                        "W001",
                                                        "ACTIVE",
                                                        "warehouse-checksum"));
                            }
                            return new DhbShipmentDependencyRepair.Result(true, "资料已补同步");
                        });
        run();
        verify(order)
                .syncShipmentTransport(
                        any(),
                        argThat(
                                c ->
                                        c.warehouseId().equals(3L)
                                                && "receivedin".equals(c.sourceStatus())));
        verify(session).refresh(List.of("WAREHOUSE"));
        // 商品仍缺失时物流事实已保留，但不凭空产生一笔库存扣减。
        verifyNoInteractions(erp);
    }

    @Test
    void existingExactSourceOrderIsReusedAndNeverCreatedAgain() {
        var target =
                json.readValue(
                        "{\"id\":11,\"orderNo\":\"SO001\",\"sourceSystemCode\":\"DINGHUOBAO\",\"sourceOrderNo\":\"DH001\",\"orderStatusCode\":\"COMPLETED\"}",
                        SalesOrderDetailView.class);
        when(order.findSalesOrderBySource(any(), eq("DINGHUOBAO"), eq("DH001")))
                .thenReturn(Optional.of(target));
        doAnswer(
                        call -> {
                            DhbSyncStore.ExternalObjectMappingWrite c = call.getArgument(2);
                            when(store.findActiveMapping(tenant, connector, "SALES_ORDER", "DH001"))
                                    .thenReturn(
                                            new DhbSyncStore.ExternalObjectMapping(
                                                    UUID.randomUUID(),
                                                    "SALES_ORDER",
                                                    "DH001",
                                                    "DH001",
                                                    "ORDER",
                                                    "SALES_ORDER",
                                                    c.internalObjectId(),
                                                    c.internalObjectNo(),
                                                    "ACTIVE",
                                                    null));
                            return null;
                        })
                .when(store)
                .upsertExternalObjectMapping(eq(tenant), any(), any());
        when(order.salesOrder(any(), eq(11L))).thenReturn(target);
        run();
        verify(client, never()).getOrderContent(any(), any());
        verify(order, never()).createSalesOrder(any(), any());
        verify(order).syncShipmentTransport(any(), argThat(c -> c.salesOrderId().equals(11L)));
    }

    @Test
    void ordinarySyncDoesNotRepeatDependencyRetrievalAfterManualFallback() {
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "incrementalWork", work);
        when(work.awaitingManual(eq(tenant), eq(connector), eq("SHIPMENT"), anySet()))
                .thenReturn(Set.of("FH001"));
        when(work.pendingCount(tenant, connector, "SHIPMENT")).thenReturn(1L);
        var recovery = mock(DhbShipmentRecoveryReview.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "shipmentRecoveryReview", recovery);
        var result = run();
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.duplicateCount()).isZero();
        verify(client).getShipmentContent(any(), any());
        verify(order).saveShipmentSnapshot(any(), any());
        verify(client, never()).getOrderContent(any(), any());
        verify(order, never()).syncShipmentTransport(any(), any());
        verifyNoInteractions(erp);
        verify(recovery).reconsider(eq(tenant), eq(connector), any());
    }

    @Test
    void orderPackageLeavesShipmentWorkForExplicitShipmentSync() {
        var work = mock(DhbIncrementalWorkStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(
                service, "incrementalWork", work);
        var page = DhbClient.PageRequest.first(100);
        when(client.getOrders(any(), any())).thenReturn(new DhbClient.Page<>(page, 0, List.of()));
        when(client.getReceipts(any(), any())).thenReturn(new DhbClient.Page<>(page, 0, List.of()));
        when(client.getPayments(any(), any())).thenReturn(new DhbClient.Page<>(page, 0, List.of()));
        when(client.getTransferOrders(any(), any()))
                .thenReturn(new DhbClient.Page<>(page, 0, List.of()));
        var result =
                service.runOrderPull(
                        DhbSyncOrchestrationService.serviceCaller(tenant),
                        task,
                        new SyncRunCommand(from, to, null, null, null, null),
                        500,
                        ignored -> {});
        assertThat(result.status()).isEqualTo("SUCCEEDED");
        verify(work, never()).pendingCount(tenant, connector, "SHIPMENT");
        verify(client, never()).getShipmentContent(any(), any());
        verify(order, never()).saveShipmentSnapshot(any(), any());
        verify(order, never()).syncShipmentTransport(any(), any());
        verify(order, never()).createSalesOrder(any(), any());
        verifyNoInteractions(erp);
    }
}
