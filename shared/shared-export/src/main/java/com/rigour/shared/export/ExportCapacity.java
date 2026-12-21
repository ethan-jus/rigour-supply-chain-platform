package com.rigour.shared.export;

import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.*;

/** The two heavy slots are shared by all services and replicas. Fail closed on Redis errors. */
public final class ExportCapacity {
    private static final DefaultRedisScript<Long> RELEASE =
            new DefaultRedisScript<>(
                    "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1])"
                        + " end return 0",
                    Long.class);
    private final StringRedisTemplate redis;
    private final String prefix;

    public ExportCapacity(StringRedisTemplate redis, String namespace) {
        this.redis = redis;
        this.prefix = "rigour:" + namespace + ":export:v1:";
    }

    public Lease tryAcquire(String owner, boolean images) {
        if (redis == null) throw new IllegalStateException("导出配额服务不可用");
        Lease lease = new Lease();
        boolean acquired = false;
        try {
            acquired =
                    lease.lock("owner:" + owner)
                            && (!images || lease.lock("images"))
                            && (lease.lock("slot:0") || lease.lock("slot:1"));
            return acquired ? lease : null;
        } finally {
            if (!acquired) lease.close();
        }
    }

    public final class Lease implements AutoCloseable {
        private final String token = UUID.randomUUID().toString();
        private final List<String> keys = new ArrayList<>();

        private boolean lock(String key) {
            // Longer than the job deadline. Only the holder can release the lease.
            if (!Boolean.TRUE.equals(
                    redis.opsForValue().setIfAbsent(prefix + key, token, Duration.ofMinutes(35))))
                return false;
            keys.add(prefix + key);
            return true;
        }

        @Override
        public void close() {
            for (String key : keys.reversed()) {
                try {
                    redis.execute(RELEASE, List.of(key), token);
                } catch (RuntimeException e) {
                    LoggerFactory.getLogger(ExportCapacity.class)
                            .warn(
                                    "export_lease_release_failed type={}",
                                    e.getClass().getSimpleName());
                }
            }
            keys.clear();
        }
    }
}
