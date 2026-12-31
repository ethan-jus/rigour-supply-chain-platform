package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import static com.rigour.merchant.application.port.out.LinkedOrderDates.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.application.port.out.LinkedOrderDates;
import com.rigour.merchant.application.port.out.SourceLinkStore;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class LinkedOrderRefreshTest {
    private final LinkedOrderDates stores = mock(LinkedOrderDates.class);
    private final SourceLinkStore.Orders orders = mock(SourceLinkStore.Orders.class);
    private static final Instant A = Instant.parse("2026-12-01T00:00:00Z"), B = A.plusSeconds(300);
    private static final Range EMPTY = new Range(null,null);
    private final LinkedOrderRefresh task = new LinkedOrderRefresh(orders,stores,Clock.fixed(B,ZoneOffset.UTC));

    @Test void groupAccountsByStoreAndClearRevokedWithoutRewritingStableStores() {
        var links = List.of(new Link("a","11",true,EMPTY),new Link("b","11",true,EMPTY),
                new Link("c","11",true,EMPTY), new Link("d","22",false,new Range(A,A)),
                new Link("e","33",true,new Range(B,B)));
        when(stores.links("t")).thenReturn(links);
        when(orders.orderDates("t")).thenReturn(new OrderSnapshot("t",List.of(
                new OrderDates("b","11",B,B),new OrderDates("a","11",A,A),
                new OrderDates("e","33",B,B),new OrderDates("c","11",null,null))));
        assertThat(task.refresh("t")).isEqualTo(2);
        verify(stores).apply("t",List.of(new Change("11",links.subList(0,3),new Range(A,B)),
                new Change("22",links.subList(3,4),EMPTY)),B);
    }

    @Test void rejectWrongTenantIncompleteDuplicateOrReassignedRelationsBeforeWriting() {
        var a = new OrderDates("a","11",null,null);
        var b = new OrderDates("b","22",B,B);
        when(stores.links("t")).thenReturn(List.of(new Link("a","11",true,new Range(A,A)),
                new Link("b","22",true,EMPTY)));
        for (var snapshot : List.of(new OrderSnapshot("other",List.of(a,b)),new OrderSnapshot("t",List.of(a)),
                new OrderSnapshot("t",List.of(a,a)),new OrderSnapshot("t",List.of(a,new OrderDates("b","11",A,B))))) {
            when(orders.orderDates("t")).thenReturn(snapshot);
            assertThatThrownBy(() -> task.refresh("t")).isInstanceOf(IllegalStateException.class);
        }
        verify(stores,never()).apply(any(),any(),any());
    }
}
