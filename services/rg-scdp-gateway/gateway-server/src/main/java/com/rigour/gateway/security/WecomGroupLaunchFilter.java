package com.rigour.gateway.security;

import com.rigour.shared.context.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 企微一键拉群免登落地页安全代理：
 * 仅允许高熵一次性 launch_token 访问建群确认/JS-SDK 签名/建群回写 3 个精确端点，
 * 由 Gateway 构造全新受信任服务身份签名转发至 CRM，绝不透传外部请求头。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class WecomGroupLaunchFilter extends OncePerRequestFilter {
    public static final String PUBLIC_PREFIX = "/api/v1/public/wecom/group-launch/";
    public static final String INTERNAL_PREFIX = "/internal/v1/crm/wecom/groups/launch/";
    public static final String PERMISSION = "crm:wecom:group-launch-public";

    private static final UUID GATEWAY_PRINCIPAL =
            UUID.nameUUIDFromBytes("service:rigour-gateway".getBytes(StandardCharsets.UTF_8));

    private final RestClient client;
    private final String crmBase;
    private final TrustedContextSigner signer;
    private final Semaphore slots = new Semaphore(64);
    private final Map<String, Integer> counts = new HashMap<>();
    private long second;

    public WecomGroupLaunchFilter(
            RestClient.Builder builder,
            TrustedContextSigner signer,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base) {
        this.signer = signer;
        this.crmBase = base.replaceAll("/+$", "");
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(12));
        this.client = builder.clone().requestFactory(factory).build();
    }

    private synchronized boolean accept(String source) {
        long now = System.currentTimeMillis() / 1000;
        if (second != now) {
            second = now;
            counts.clear();
        }
        return (counts.size() < 4096 || counts.containsKey(source))
                && counts.merge(source, 1, Integer::sum) <= 30;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PUBLIC_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain unused)
            throws IOException {
        res.setHeader("Cache-Control", "no-store");
        res.setContentType("application/json;charset=UTF-8");

        String tail = req.getRequestURI().substring(PUBLIC_PREFIX.length());
        String method = req.getMethod();
        String[] parts = tail.split("/", -1);
        boolean validRoute = (parts.length == 1 && "GET".equals(method) && parts[0].matches("[A-Za-z0-9_-]{32,64}"))
                || (parts.length == 2 && "POST".equals(method) && parts[0].matches("[A-Za-z0-9_-]{32,64}")
                        && Set.of("signature", "complete").contains(parts[1]));
        if (!validRoute) {
            res.setStatus(HttpServletResponse.SC_NOT_FOUND);
            res.getWriter().write("{\"code\":\"NOT_FOUND\",\"message\":\"无效的企微建群链接\"}");
            return;
        }
        if (!accept(req.getRemoteAddr()) || !slots.tryAcquire()) {
            res.setStatus(429);
            res.getWriter().write("{\"code\":\"RATE_LIMITED\",\"message\":\"请求过于频繁，请稍后再试\"}");
            return;
        }
        try {
            byte[] bodyBytes = new byte[0];
            if ("POST".equals(method)) {
                if (req.getContentLengthLong() > 4096) {
                    res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                    res.getWriter().write("{\"code\":\"BAD_REQUEST\",\"message\":\"请求内容过大\"}");
                    return;
                }
                bodyBytes = req.getInputStream().readNBytes(4097);
                if (bodyBytes.length > 4096) {
                    res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                    res.getWriter().write("{\"code\":\"BAD_REQUEST\",\"message\":\"请求内容过大\"}");
                    return;
                }
            }

            URI target = URI.create(crmBase + INTERNAL_PREFIX + tail);
            var actor = new CallerIdentity(
                    "SERVICE", GATEWAY_PRINCIPAL, null, null, null,
                    UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(PERMISSION));
            var headers = OutboundContextHeaders.caller(signer, method, target, actor);

            byte[] responseBody;
            if ("GET".equals(method)) {
                responseBody = client.get()
                        .uri(target)
                        .headers(h -> headers.forEach(h::set))
                        .retrieve()
                        .body(byte[].class);
            } else {
                responseBody = client.post()
                        .uri(target)
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(h -> headers.forEach(h::set))
                        .body(bodyBytes.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : bodyBytes)
                        .retrieve()
                        .body(byte[].class);
            }
            res.setStatus(HttpServletResponse.SC_OK);
            if (responseBody != null) {
                res.getOutputStream().write(responseBody);
            }
        } catch (RestClientResponseException ex) {
            res.setStatus(ex.getStatusCode().value());
            byte[] err = ex.getResponseBodyAsByteArray();
            if (err.length > 0) {
                res.getOutputStream().write(err);
            } else {
                res.getWriter().write("{\"code\":\"UPSTREAM_ERROR\",\"message\":\"建群任务处理失败\"}");
            }
        } catch (Exception ex) {
            res.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            res.getWriter().write("{\"code\":\"SERVICE_UNAVAILABLE\",\"message\":\"建群服务暂不可用，请稍后重试\"}");
        } finally {
            slots.release();
        }
    }
}
