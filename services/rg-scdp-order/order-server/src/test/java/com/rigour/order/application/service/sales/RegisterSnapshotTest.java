package com.rigour.order.application.service.sales;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.order.application.port.out.OrderRegisterStore.*;
import com.rigour.order.infrastructure.persistence.repository.*;
import com.rigour.shared.core.exception.RequestValidationException;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;
import java.util.stream.LongStream;

class RegisterSnapshotTest {
    @Test
    void scopedKeysAreReadOnceAndAggregatesOnlySeeTheBatch() {
        for (var page : RegisterPage.values()) {
            List<String> queries = new ArrayList<>();
            List<String> settlementReads = new ArrayList<>();
            var jdbc =
                    mock(
                            JdbcTemplate.class,
                            call -> {
                                if (!call.getMethod().getName().equals("query"))
                                    throw new AssertionError(call.getMethod().getName());
                                String sql = call.getArgument(0);
                                if (sql.startsWith("SELECT p.order_id,p.settled_at,")) {
                                    assertTrue(sql.contains("WHERE p.tenant_id=? AND p.seq=1"));
                                    assertEquals("tenant", call.getArgument(2, String.class));
                                    settlementReads.add(sql);
                                    return null;
                                }
                                queries.add(sql);
                                assertTrue(sql.contains("scoped=1"), sql);
                                if (sql.endsWith("LIMIT 50001"))
                                    return LongStream.rangeClosed(1, 201)
                                            .mapToObj(id -> new RegisterPage.ExportKey(id, id))
                                            .toList();
                                assertTrue(sql.endsWith("LIMIT ? OFFSET ?"), sql);
                                assertEquals(
                                        0, call.getArguments()[call.getArguments().length - 1]);
                                return List.of();
                            });
            var scopes = mock(OrderDataScope.class);
            when(scopes.registerPredicate(page))
                    .thenReturn(new OrderDataScope.Predicate("scoped=1", List.of()));
            var store = new JdbcOrderRegisterStore(jdbc, scopes);
            RegisterPage.readSnapshot(
                    () -> {
                        for (int start : new int[] {0, 200}) {
                            long count =
                                    switch (page) {
                                        case ORDERS ->
                                                store.orders(
                                                                "tenant",
                                                                start,
                                                                200,
                                                                mock(OrderCriteria.class))
                                                        .total();
                                        case LINES ->
                                                store.lines(
                                                                "tenant",
                                                                start,
                                                                200,
                                                                mock(LineCriteria.class))
                                                        .total();
                                        case PAYMENTS ->
                                                store.payments(
                                                                "tenant",
                                                                start,
                                                                200,
                                                                mock(PaymentCriteria.class))
                                                        .total();
                                    };
                            assertEquals(201, count);
                        }
                    });
            assertNull(RegisterPage.snapshot());
            assertEquals(page == RegisterPage.LINES ? 0 : 1, settlementReads.size());
            assertEquals(3, queries.size());
            assertTrue(queries.getFirst().contains("ORDER BY"));
            if (page != RegisterPage.PAYMENTS) {
                assertTrue(queries.get(1).contains("order_id IN (1,2,3,"));
                assertTrue(queries.get(2).contains("order_id IN (201)"));
            }
        }
    }

    @Test
    void refusesOversizedIndexAndUnbindsAfterException() {
        assertThrows(
                RequestValidationException.class,
                () ->
                        RegisterPage.readSnapshot(
                                () ->
                                        RegisterPage.snapshot()
                                                .keys(
                                                        () ->
                                                                Collections.nCopies(
                                                                        50001,
                                                                        new RegisterPage.ExportKey(
                                                                                1, 1)))));
        assertNull(RegisterPage.snapshot());
    }
}
