package com.rigour.integration.application.service.dhb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.integration.application.port.out.DhbClient;
import com.rigour.integration.application.port.out.DhbClient.*;
import com.rigour.integration.application.port.out.DhbIntegrationStore;
import com.rigour.integration.application.port.out.OrderSalesOrderProjectionClient;
import com.rigour.order.api.v1.model.HistorySyncModels.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class DhbSalesReturnSyncTest {
    private final Connector connector = new Connector(UUID.randomUUID(), UUID.randomUUID(), "", "");
    private final DhbClient client = mock(DhbClient.class);
    private final OrderSalesOrderProjectionClient orders = mock(OrderSalesOrderProjectionClient.class);
    private final DhbIntegrationStore raw = mock(DhbIntegrationStore.class);
    private final DhbSalesReturnSync sync = new DhbSalesReturnSync(client, orders, raw);
    private final Instant at = Instant.parse("2026-12-01T01:00:00Z");

    private ReturnSummary summary(String no) {
        var row = mock(ReturnSummary.class);
        when(row.returnNumber()).thenReturn(no);
        when(row.status()).thenReturn("refunded");
        when(row.updatedAt()).thenReturn(at);
        when(row.returnedAt()).thenReturn(at);
        when(row.settlementAmount()).thenReturn(BigDecimal.TEN);
        when(row.attributes()).thenReturn(Map.of("ReturnsDetailsCount", "1"));
        return row;
    }

    @Test void bothApiFlagsAndBothWindowsCollapseIntoOneDocumentPerNumber() {
        var t = summary("T1");
        var f = summary("F1");
        Set<String> calls = new HashSet<>();
        when(client.getReturns(any(),any())).thenAnswer(call -> {
            ReturnQuery query = call.getArgument(1);
            calls.add(query.isApi() + (query.updatedWindow() == null ? "create" : "update"));
            return new Page<>(query.page(), 1, List.of(query.isApi().equals("T") ? t : f));
        });
        var line = mock(ReturnLine.class);
        when(line.attributes()).thenReturn(Map.of("OrdersNum", "DH1", "orders_list_id", 123));
        for (var row : List.of(t,f)) {
            String no = row.returnNumber();
            when(client.getReturnContent(connector,no)).thenReturn(new ReturnDetail(no,row,List.of(line),Map.of()));
        }
        when(orders.saveSalesReturn(any(),any())).thenReturn(new Intake("APPLIED",null,null));
        var result = sync.run(connector, at.minusSeconds(1), at.plusSeconds(1), 1, null);
        assertThat(calls).containsExactlyInAnyOrder("Tcreate","Fcreate","Tupdate","Fupdate");
        assertThat(result.fetched()).isEqualTo(2);
        verify(orders,times(2)).saveSalesReturn(any(),argThat(d -> d.items().getFirst().orderNo().equals("DH1")
                && d.items().getFirst().sourceLineId().equals("123")));
        verify(raw,times(2)).persistRawLanding(any(), any(), eq("RETURN_CONTENT"),any(),eq(at),any());
    }

    @Test void truncatedPageOrDriftNeverEmitsSuccess() {
        var row = summary("TH1");
        when(client.getReturns(any(),any())).thenReturn(new Page<>(PageRequest.first(100),2,List.of(row)));
        assertThatThrownBy(() -> sync.run(connector,at.minusSeconds(1),at,1,null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("缺页");
        assertThatThrownBy(() -> DhbSalesReturnSync.document(connector.connectorId(), row,
                new ReturnDetail("TH1",row,List.of(),Map.of()))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(orders);
    }
}
