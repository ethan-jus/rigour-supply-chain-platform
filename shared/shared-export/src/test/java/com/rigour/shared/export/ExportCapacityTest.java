package com.rigour.shared.export;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.*;

import java.time.Duration;
import java.util.*;

class ExportCapacityTest {
    @Test
    @SuppressWarnings("unchecked")
    void ownerImagesAndGlobalLeasesAreSharedAcrossWorkers() {
        Map<String, String> leases = new HashMap<>();
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(
                        call ->
                                leases.putIfAbsent(call.getArgument(0), call.getArgument(1))
                                        == null);
        var redis =
                mock(
                        StringRedisTemplate.class,
                        call ->
                                switch (call.getMethod().getName()) {
                                    case "opsForValue" -> values;
                                    case "execute" ->
                                            leases.remove(
                                                            ((List<?>) call.getArgument(1))
                                                                    .getFirst(),
                                                            call.getArgument(2))
                                                    ? 1L
                                                    : 0L;
                                    default -> throw new AssertionError(call.getMethod().getName());
                                });
        var sales = new ExportCapacity(redis, "test");
        var orders = new ExportCapacity(redis, "test");
        try (var photo = sales.tryAcquire("a", true)) {
            assertNotNull(photo);
            assertNull(orders.tryAcquire("a", false));
            assertNull(orders.tryAcquire("b", true));
            try (var regular = orders.tryAcquire("b", false)) {
                assertNotNull(regular);
                assertNull(orders.tryAcquire("c", false));
            }
            try (var other = orders.tryAcquire("c", false)) {
                assertNotNull(other);
            }
        }
        assertTrue(leases.isEmpty());
    }
}
