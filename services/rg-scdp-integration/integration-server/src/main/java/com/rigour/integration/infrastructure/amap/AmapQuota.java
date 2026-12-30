package com.rigour.integration.infrastructure.amap;

import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.integration.infrastructure.config.AmapProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 每个实例、密钥及接口各一份。不记录查询内容，只有明确的上游限额才会触发共享冷却。 */
final class AmapQuota {
    private static final Logger log = LoggerFactory.getLogger(AmapQuota.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final String DAILY = "AMAP_DAILY_LIMIT";
    static final String RATE = "AMAP_RATE_LIMIT";
    final Object generation = new Object();
    private final String webKey;
    private final String endpoint;
    private final AmapProperties properties;
    private final MeterRegistry meters;
    private final Clock clock;
    private Instant nextStart = Instant.MIN;
    private boolean waiting;
    private String blockedReason;
    private Instant blockedUntil = Instant.MIN;
    private String probeReason;
    private LocalDate budgetDate;
    private long attempts;

    AmapQuota(String webKey, String endpoint, AmapProperties properties, MeterRegistry meters, Clock clock) {
        this.webKey = webKey;
        this.endpoint = endpoint;
        this.properties = properties;
        this.meters = meters;
        this.clock = clock;
    }

    boolean matches(String key) { return webKey.equals(key); }

    void count(String event) {
        if (meters != null) meters.counter("rigour.amap.requests", "endpoint", endpoint, "event", event).increment();
    }

    <V> V execute(Function<String,V> load) {
        var ticket = reserve();
        try {
            count("sent");
            var value = load.apply(webKey);
            count("success");
            return value;
        } catch (AmapPoiException ex) {
            throw classify(ticket, ex);
        } finally {
            if (ticket.probe()) {
                synchronized (this) { probeReason = null; }
            }
        }
    }

    private record Ticket(LocalDate day, boolean probe) {}

    // 每接口最多一人等下一个时隙。wait 释放锁，不持锁发起 HTTP，也不让请求无限排队。
    private synchronized Ticket reserve() {
        Instant now = clock.instant();
        check(now);
        if (waiting) throw denied(RATE, "queue_full");
        if (nextStart.isAfter(now)) {
            var delay = Duration.between(now, nextStart);
            if (delay.compareTo(Duration.ofSeconds(1)) > 0) throw denied(RATE, "queue_full");
            waiting = true;
            try {
                TimeUnit.NANOSECONDS.timedWait(this, delay.toNanos());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw denied(RATE, "interrupted");
            } finally {
                waiting = false;
            }
            now = clock.instant();
            check(now);
            if (nextStart.isAfter(now)) throw denied(RATE, "queue_full");
        }
        if (!matches(properties.getWebKey())) throw new AmapPoiException("地图服务配置已更新，请重试");
        int qps = Math.max(1, properties.getQps().getOrDefault(endpoint, 1));
        nextStart = now.plusNanos(Math.ceilDiv(1_000_000_000L, qps));
        attempts++;
        probeReason = blockedReason;
        var ticket = new Ticket(budgetDate, probeReason != null);
        if (probeReason != null) {
            count("probe");
            // 只在用户提出新查询时试一次，不启动后台探测。
            blockedReason = null;
        }
        return ticket;
    }

    private void check(Instant now) {
        var today = now.atZone(SHANGHAI).toLocalDate();
        if (!today.equals(budgetDate)) {
            budgetDate = today;
            attempts = 0;
        }
        if (blockedReason != null && blockedUntil.isAfter(now)) {
            throw denied(blockedReason, DAILY.equals(blockedReason) ? "daily_blocked" : "rate_blocked");
        }
        if (probeReason != null) throw denied(probeReason, "probe_busy");
        int budget = properties.getDailyBudget().getOrDefault(endpoint, 0);
        if (budget > 0 && attempts >= budget) throw denied(DAILY, "budget_blocked");
    }

    private AmapPoiException denied(String reason, String event) {
        count(event);
        return new AmapPoiException(reason, DAILY.equals(reason)
                ? "地图服务今日查询额度已用尽" : "地图查询过于频繁，请稍后重试");
    }

    private synchronized AmapPoiException classify(Ticket ticket, AmapPoiException ex) {
        var now = clock.instant();
        boolean daily = DAILY.equals(ex.reason());
        Instant until;
        if (daily) {
            var midnight = ticket.day().plusDays(1).atStartOfDay(SHANGHAI).toInstant();
            var retry = now.plus(Duration.ofMinutes(15));
            until = midnight.isBefore(retry) ? midnight : retry;
        } else if ("AMAP_10004".equals(ex.reason())) {
            until = now.plusSeconds(60);
        } else if (RATE.equals(ex.reason())) {
            until = now.plusSeconds(2);
        } else {
            count("failure");
            return ex;
        }
        String reason = daily ? DAILY : RATE;
        if (until.isAfter(now) && (blockedReason == null || until.isAfter(blockedUntil) || daily)
                && (daily || !DAILY.equals(blockedReason))) {
            blockedReason = reason;
            blockedUntil = until;
            log.warn("高德暂停外发 endpoint={} reason={} retryAfter={}", endpoint, reason, until);
        }
        return denied(reason, daily ? "upstream_daily" : "upstream_rate");
    }

    static AmapPoiException providerFailure(JsonNode response, String message) {
        String code = response == null ? "" : response.path("infocode").asText("").strip();
        if (!code.matches("[0-9]{5}") && response != null) {
            // 少数网关只返回 info。仅接受明确的上游枚举，不把回执原文带进异常。
            String info = response.path("info").asText("").split(",", 2)[0].strip();
            code = switch (info) {
                case "USER_DAILY_QUERY_OVER_LIMIT", "DAILY_QUERY_OVER_LIMIT" -> "10044";
                case "ACCESS_TOO_FREQUENT" -> "10004";
                case "INVALID_USER_IP" -> "10005";
                case "QPS_HAS_EXCEEDED_THE_LIMIT", "CQPS_HAS_EXCEEDED_THE_LIMIT",
                        "CKQPS_HAS_EXCEEDED_THE_LIMIT", "CUQPS_HAS_EXCEEDED_THE_LIMIT" -> "10021";
                default -> "";
            };
        }
        return switch (code) {
            case "10003", "10044" -> new AmapPoiException(DAILY, message);
            case "10014", "10015", "10019", "10020", "10021" -> new AmapPoiException(RATE, message);
            case "10005" -> new AmapPoiException("AMAP_IP_NOT_ALLOWED", "高德拒绝当前服务器 IP（10005），请检查 Web 服务 Key 的 IP 白名单");
            default -> new AmapPoiException(code.isEmpty() ? "AMAP_UNAVAILABLE" : "AMAP_" + code, message);
        };
    }

    static AmapPoiException httpFailure(RestClientResponseException error, ObjectMapper mapper) {
        var body = error.getResponseBodyAsByteArray();
        if (body.length > 0 && body.length <= 8192) {
            try {
                var failure = providerFailure(mapper.readTree(body), "地图服务请求失败");
                if (DAILY.equals(failure.reason()) || RATE.equals(failure.reason())
                        || "AMAP_10004".equals(failure.reason()) || "AMAP_IP_NOT_ALLOWED".equals(failure.reason())) return failure;
            } catch (RuntimeException ignored) { /* 非高德格式的网关响应按 HTTP 状态处理。 */ }
        }
        int status = error.getStatusCode().value();
        return new AmapPoiException(status == 429 ? RATE : "AMAP_HTTP_" + status, "地图服务请求失败");
    }
}
