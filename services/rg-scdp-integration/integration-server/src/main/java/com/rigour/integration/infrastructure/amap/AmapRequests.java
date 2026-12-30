package com.rigour.integration.infrastructure.amap;

import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.integration.infrastructure.config.AmapProperties;
import com.rigour.shared.context.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/** 同租户同接口合并在途请求。业务权限由调用者逐次核验。网络调用和等待均在缓存锁外。 */
final class AmapRequests<K, V> {
    private record Key<K>(Object generation, String tenant, K query) {}
    private record Entry<V>(V value, String failure, String message, long expiresAt) {}

    private final Map<Key<K>, CompletableFuture<V>> pending = new HashMap<>();
    private final LinkedHashMap<Key<K>, Entry<V>> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final String endpoint;
    private final AmapProperties properties;
    private final MeterRegistry meters;
    private final Clock clock;
    private AmapQuota quota;
    private boolean cacheEnabled;

    AmapRequests(String endpoint, AmapProperties properties, MeterRegistry meters, Clock clock) {
        this.endpoint = endpoint;
        this.properties = properties;
        this.meters = meters;
        this.clock = clock;
    }

    V get(K query, int limit, Function<V, Duration> ttl, Function<String,V> load) {
        String tenant = TenantContext.getTenantId();
        AmapQuota account;
        boolean enabled;
        synchronized (this) {
            String credential = properties.getWebKey();
            if (credential == null || credential.isBlank()) throw new AmapPoiException("高德 Web 服务 key 未配置");
            if (quota == null || !quota.matches(credential)) {
                quota = new AmapQuota(credential, endpoint, properties, meters, clock);
                cache.clear();
            }
            account = quota;
            enabled = properties.isProviderResultCacheEnabled();
            if (!enabled && cacheEnabled) cache.clear();
            cacheEnabled = enabled;
        }
        if (tenant == null || tenant.isBlank()) return account.execute(load);
        var key = new Key<>(account.generation, tenant, query);
        CompletableFuture<V> flight;
        boolean owner;
        synchronized (this) {
            var cached = cache.get(key);
            if (cached != null) {
                if (clock.millis() < cached.expiresAt()) {
                    if (cached.failure() != null) {
                        account.count("failure_hit");
                        throw new AmapPoiException(cached.failure(), cached.message());
                    }
                    if (enabled && limit > 0) {
                        account.count("hit");
                        return cached.value();
                    }
                }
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
            account.count("joined");
            try {
                return flight.join();
            } catch (CompletionException error) {
                if (error.getCause() instanceof RuntimeException cause) throw cause;
                if (error.getCause() instanceof Error cause) throw cause;
                throw error;
            }
        }
        try {
            V value = account.execute(load);
            Duration duration = ttl.apply(value);
            synchronized (this) {
                if (account == quota && enabled && cacheEnabled && properties.isProviderResultCacheEnabled()
                        && limit > 0 && duration != null && duration.isPositive()) {
                    remember(key, limit, new Entry<>(value, null, null, clock.millis() + duration.toMillis()));
                }
                pending.remove(key);
            }
            flight.complete(value);
            return value;
        } catch (RuntimeException | Error error) {
            synchronized (this) {
                // 普通故障只在同一租户、同一请求上短时防重。限额由接口统一恢复，不能负缓存跨过零点。
                if (account == quota && error instanceof AmapPoiException ex
                        && !AmapQuota.DAILY.equals(ex.reason()) && !AmapQuota.RATE.equals(ex.reason())) {
                    int capacity = limit > 0 ? limit : 256;
                    remember(key, capacity, new Entry<>(null, ex.reason(), ex.getMessage(), clock.millis() + 3000));
                }
                pending.remove(key);
            }
            flight.completeExceptionally(error);
            throw error;
        }
    }

    private void remember(Key<K> key, int limit, Entry<V> result) {
        if (cache.size() >= limit) cache.values().removeIf(entry -> clock.millis() >= entry.expiresAt());
        while (cache.size() >= limit) cache.pollFirstEntry();
        cache.put(key, result);
    }
}
