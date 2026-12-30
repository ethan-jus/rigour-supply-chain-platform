package com.rigour.gateway.security;

import static org.junit.jupiter.api.Assertions.*;
import com.rigour.shared.context.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.web.client.RestClient;

class WecomGroupLaunchFilterTest {
    @Test
    void forwardsOnlyExactLaunchRoutesWithFreshSignedGatewayIdentity() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var capturedHeaders = new AtomicReference<com.sun.net.httpserver.Headers>();
        server.createContext("/internal/v1/crm/wecom/groups/launch/", exchange -> {
            capturedHeaders.set(exchange.getRequestHeaders());
            byte[] body = "{\"code\":\"OK\",\"data\":{\"groupName\":\"瑞盖服务群-123\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            var props = new ContextTrustProperties();
            props.setActiveKeyId("test");
            props.setKeysBase64(Map.of("test", Base64.getEncoder().encodeToString(new byte[32])));
            var filter = new WecomGroupLaunchFilter(
                    RestClient.builder(),
                    new TrustedContextSigner(props),
                    "http://127.0.0.1:" + server.getAddress().getPort());

            String token = "a".repeat(40);
            var req = new MockHttpServletRequest("GET", WecomGroupLaunchFilter.PUBLIC_PREFIX + token);
            req.addHeader(RequestHeaders.TENANT_ID, "spoofed");
            var res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());

            assertEquals(200, res.getStatus());
            assertTrue(res.getContentAsString().contains("瑞盖服务群-123"));
            assertNull(capturedHeaders.get().getFirst(RequestHeaders.TENANT_ID));
            assertEquals("SERVICE", capturedHeaders.get().getFirst(RequestHeaders.PRINCIPAL_SCOPE));
            assertEquals(WecomGroupLaunchFilter.PERMISSION, capturedHeaders.get().getFirst(RequestHeaders.PERMISSIONS));
            assertNotNull(capturedHeaders.get().getFirst(RequestHeaders.CONTEXT_SIGNATURE));

            // 非法短 token 或未授权动作均 404
            var badReq = new MockHttpServletRequest("GET", WecomGroupLaunchFilter.PUBLIC_PREFIX + "short");
            var badRes = new MockHttpServletResponse();
            filter.doFilter(badReq, badRes, new MockFilterChain());
            assertEquals(404, badRes.getStatus());

            var badAction = new MockHttpServletRequest("POST", WecomGroupLaunchFilter.PUBLIC_PREFIX + token + "/delete");
            var badActionRes = new MockHttpServletResponse();
            filter.doFilter(badAction, badActionRes, new MockFilterChain());
            assertEquals(404, badActionRes.getStatus());
        } finally {
            server.stop(0);
        }
    }
}
