package com.rigour.integration.infrastructure.amap;

import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.integration.infrastructure.config.AmapProperties;
import com.rigour.shared.context.RequestContext;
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

/** 每个实例、密钥及接口各一份。不记录查询内容，限额、授权拒绝及连接故障按接口短路，不影响本地计算。 */
final class AmapQuota {
    private static final Logger log = LoggerFactory.getLogger(AmapQuota.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final String DAILY = "AMAP_DAILY_LIMIT";
    static final String RATE = "AMAP_RATE_LIMIT";
    static final String BUDGET = "AMAP_BUDGET_LIMIT";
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
    private boolean budgetNotified;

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
        boolean succeeded = false;
        try {
            count("sent");
            var value = load.apply(webKey);
            count("success");
            succeeded = true;
            return value;
        } catch (AmapPoiException ex) {
            throw classify(ticket, ex);
        } finally {
            if (ticket.probe()) {
                synchronized (this) {
                    if (!succeeded && blockedReason == null && ticket.previousBlockedReason() != null) {
                        var now = clock.instant();
                        blockedReason = ticket.previousBlockedReason();
                        Instant retry = now.plusSeconds(60);
                        blockedUntil = ticket.previousBlockedUntil() != null && ticket.previousBlockedUntil().isAfter(retry)
                                ? ticket.previousBlockedUntil() : retry;
                    }
                    probeReason = null;
                }
            }
        }
    }

    private record Ticket(LocalDate day, boolean probe, String previousBlockedReason, Instant previousBlockedUntil) {}

    // 每接口最多一人等下一个时隙。wait 释放锁，不持锁发起 HTTP，也不让请求无限排队。
    private synchronized Ticket reserve() {
        Instant now = clock.instant();
        check(now);
        if (waiting) throw denied(RATE, "queue_full");
        if (nextStart.isAfter(now)) {
            Instant deadline = now.plusSeconds(1);
            if (nextStart.isAfter(deadline)) throw denied(RATE, "queue_full");
            waiting = true;
            try {
                while (nextStart.isAfter(now)) {
                    var delay = Duration.between(now, nextStart);
                    if (nextStart.isAfter(deadline) || delay.isNegative() || delay.isZero()) break;
                    TimeUnit.NANOSECONDS.timedWait(this, delay.toNanos());
                    now = clock.instant();
                    check(now);
                }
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
        String previousReason = blockedReason;
        Instant previousUntil = blockedUntil;
        probeReason = blockedReason;
        var ticket = new Ticket(budgetDate, probeReason != null, previousReason, previousUntil);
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
            budgetNotified = false;
        }
        if (!properties.isEndpointEnabled(endpoint)) throw denied("AMAP_DISABLED", "disabled");
        if (blockedReason != null && blockedUntil.isAfter(now)) {
            throw denied(blockedReason, DAILY.equals(blockedReason) ? "daily_blocked"
                    : RATE.equals(blockedReason) ? "rate_blocked" : "circuit_blocked");
        }
        if (probeReason != null) throw denied(probeReason, "probe_busy");
        int budget = properties.getDailyBudget().getOrDefault(endpoint, 0);
        if (budget > 0 && attempts >= budget) {
            if (!budgetNotified) {
                log.warn("高德未外发 endpoint={} source=local reason={} attempts={} budget={}", endpoint, BUDGET, attempts, budget);
                budgetNotified = true;
            }
            throw denied(BUDGET, "budget_blocked");
        }
        budgetNotified = false;
    }

    private static boolean accessRestricted(String reason) {
        return switch (reason) {
            case "AMAP_10001", "AMAP_10002", "AMAP_IP_NOT_ALLOWED", "AMAP_10006", "AMAP_10007",
                    "AMAP_10008", "AMAP_10009", "AMAP_10010", "AMAP_10012", "AMAP_10013",
                    "AMAP_10026", "AMAP_10041", "AMAP_40000", "AMAP_40002",
                    "AMAP_HTTP_401", "AMAP_HTTP_403" -> true;
            default -> false;
        };
    }

    private static boolean temporaryOutage(String reason) {
        // 10016/10017 是单次业务响应，保留同租户同参数短时防重，不跨租户扩大拒绝范围。
        return "AMAP_CONNECTION_FAILED".equals(reason) || reason.startsWith("AMAP_HTTP_5");
    }

    static boolean managedFailure(String reason) {
        return DAILY.equals(reason) || BUDGET.equals(reason) || RATE.equals(reason)
                || accessRestricted(reason) || temporaryOutage(reason) || "AMAP_DISABLED".equals(reason);
    }

    private static String hint(String reason) {
        return switch (reason) {
            case DAILY -> "地图服务调用受限，请使用公司名录或手动提报";
            case BUDGET -> "地图查询已达到系统预算";
            case RATE -> "地图查询繁忙，请稍后重试";
            case "AMAP_DISABLED" -> "地图查询已暂停";
            case "AMAP_IP_NOT_ALLOWED" -> "高德拒绝当前服务器 IP（10005），请检查 Web 服务 Key 的 IP 白名单";
            default -> "地图服务暂不可用";
        };
    }

    private AmapPoiException denied(String reason, String event) {
        count(event);
        return new AmapPoiException(reason, hint(reason));
    }

    private synchronized AmapPoiException classify(Ticket ticket, AmapPoiException ex) {
        var now = clock.instant();
        String reason = ex.reason();
        Instant until;
        String event;
        if (DAILY.equals(reason)) {
            var midnight = ticket.day().plusDays(1).atStartOfDay(SHANGHAI).toInstant();
            var retry = now.plus(Duration.ofMinutes(15));
            until = midnight.isBefore(retry) ? midnight : retry;
            event = "upstream_daily";
        } else if ("AMAP_10004".equals(reason) || RATE.equals(reason)) {
            until = now.plusSeconds("AMAP_10004".equals(reason) ? 60 : 2);
            reason = RATE;
            event = "upstream_rate";
        } else if (accessRestricted(reason)) {
            until = now.plus(Duration.ofMinutes(15));
            event = switch (reason) {
                case "AMAP_10026" -> "upstream_account_blocked";
                case "AMAP_40000" -> "upstream_balance";
                case "AMAP_40002", "AMAP_10041" -> "upstream_expired";
                default -> "upstream_access";
            };
        } else if (temporaryOutage(reason)) {
            until = now.plusSeconds(10);
            event = "upstream_outage";
        } else {
            count("failure");
            log.warn("高德请求失败 requestId={} endpoint={} reason={} providerCode={}",
                    RequestContext.getRequestId(), endpoint, reason, ex.providerCode());
            return ex;
        }
        count(event);
        // 并行在途的迟到短限流不能覆盖已有的授权或额度冷却。
        if (until.isAfter(now) && (blockedReason == null || until.isAfter(blockedUntil))
                && (blockedReason == null || !(DAILY.equals(blockedReason) || accessRestricted(blockedReason))
                        || DAILY.equals(reason) || accessRestricted(reason))) {
            blockedReason = reason;
            blockedUntil = until;
        }
        log.warn("高德暂停外发 requestId={} endpoint={} event={} reason={} providerCode={} retryAfter={}",
                RequestContext.getRequestId(), endpoint, event, ex.reason(), ex.providerCode(), blockedUntil);
        return new AmapPoiException(reason, hint(reason), ex.providerCode());
    }

    static AmapPoiException providerFailure(JsonNode response, String message) {
        String code = response == null ? "" : response.path("infocode").asText("").strip();
        if (!code.matches("[0-9]{5}") && response != null) {
            // 少数网关只返回 info。仅接受明确的上游枚举，不把回执原文带进异常。
            String info = response.path("info").asText("").split(",", 2)[0].strip();
            code = switch (info) {
                case "USER_DAILY_QUERY_OVER_LIMIT" -> "10044";
                case "DAILY_QUERY_OVER_LIMIT" -> "10003";
                case "INVALID_USER_KEY" -> "10001";
                case "SERVICE_NOT_AVAILABLE" -> "10002";
                case "INSUFFICIENT_PRIVILEGES" -> "10012";
                case "USER_KEY_RECYCLED" -> "10013";
                case "NO_EFFECTIVE_INTERFACE" -> "10041";
                case "QUOTA_PLAN_RUN_OUT" -> "40000";
                case "SERVICE_EXPIRED" -> "40002";
                case "ACCESS_TOO_FREQUENT" -> "10004";
                case "INVALID_USER_IP" -> "10005";
                case "QPS_HAS_EXCEEDED_THE_LIMIT" -> "10014";
                case "CQPS_HAS_EXCEEDED_THE_LIMIT" -> "10019";
                case "CKQPS_HAS_EXCEEDED_THE_LIMIT" -> "10020";
                case "CUQPS_HAS_EXCEEDED_THE_LIMIT" -> "10021";
                default -> "";
            };
        }
        String reason = switch (code) {
            case "10003", "10044" -> DAILY;
            case "10014", "10015", "10019", "10020", "10021", "10029" -> RATE;
            case "10005" -> "AMAP_IP_NOT_ALLOWED";
            default -> code.isEmpty() ? "AMAP_UNAVAILABLE" : "AMAP_" + code;
        };
        return new AmapPoiException(reason, "AMAP_IP_NOT_ALLOWED".equals(reason) ? hint(reason) : message, code);
    }

    static AmapPoiException httpFailure(RestClientResponseException error, ObjectMapper mapper) {
        var body = error.getResponseBodyAsByteArray();
        if (body.length > 0 && body.length <= 8192) {
            try {
                var failure = providerFailure(mapper.readTree(body), "地图服务请求失败");
                if (failure.providerCode() != null && !"10000".equals(failure.providerCode())) return failure;
            } catch (RuntimeException ignored) { /* 非高德格式的网关响应按 HTTP 状态处理。 */ }
        }
        int status = error.getStatusCode().value();
        return new AmapPoiException(status == 429 ? RATE : "AMAP_HTTP_" + status, "地图服务请求失败");
    }
}
