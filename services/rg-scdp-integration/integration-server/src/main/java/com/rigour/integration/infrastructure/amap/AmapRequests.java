package com.rigour.integration.infrastructure.amap;

import com.rigour.shared.context.TenantContext;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;

/** 每个高德接口独立使用。只在登记请求和更新缓存时加锁，网络调用和等待均在锁外。 */
final class AmapRequests<K, V> {
    private record Key<K>(String tenant, K query) {}
    private record Entry<V>(V value, long expiresAt) {}

    private final Map<Key<K>, CompletableFuture<V>> pending = new HashMap<>();
    private final LinkedHashMap<Key<K>, Entry<V>> cache = new LinkedHashMap<>();

    V get(K query, int limit, Function<V, Duration> ttl, Supplier<V> load) {
        String tenant = TenantContext.getTenantId();
        if (tenant == null || tenant.isBlank()) return load.get();
        var key = new Key<>(tenant, query);
        CompletableFuture<V> flight;
        boolean owner;
        synchronized (this) {
            var cached = cache.get(key);
            if (cached != null) {
                if (System.nanoTime() - cached.expiresAt() < 0) return cached.value();
                cache.remove(key);
            }
            flight = pending.get(key);
            owner = flight == null;
            if (owner) {
                flight = new CompletableFuture<>();
                pending.put(key, flight);
            }
        }
        if (!owner) {
            try {
                return flight.join();
            } catch (CompletionException error) {
                if (error.getCause() instanceof RuntimeException cause) throw cause;
                if (error.getCause() instanceof Error cause) throw cause;
                throw error;
            }
        }
        try {
            V value = load.get();
            Duration duration = ttl.apply(value);
            synchronized (this) {
                if (limit > 0 && duration != null && duration.isPositive()) {
                    long now = System.nanoTime();
                    if (cache.size() >= limit) cache.values().removeIf(entry -> now - entry.expiresAt() >= 0);
                    while (cache.size() >= limit) cache.pollFirstEntry();
                    cache.put(key, new Entry<>(value, now + duration.toNanos()));
                }
                pending.remove(key);
            }
            flight.complete(value);
            return value;
        } catch (RuntimeException | Error error) {
            synchronized (this) {
                pending.remove(key);
            }
            flight.completeExceptionally(error);
            throw error;
        }
    }
}
