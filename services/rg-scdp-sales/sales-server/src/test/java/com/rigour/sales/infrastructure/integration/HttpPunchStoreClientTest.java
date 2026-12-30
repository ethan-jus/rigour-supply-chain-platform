package com.rigour.sales.infrastructure.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import com.rigour.merchant.api.v1.model.PunchStoreReferences;
import com.rigour.shared.context.*;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class HttpPunchStoreClientTest {
    @Test void forwardsReaderPermissionsAndSendsCoordinatesOnlyInPostBody() throws Exception {
        var trust = new ContextTrustProperties();
        trust.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        var signer = new TrustedContextSigner(trust);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var posted = new AtomicReference<String>();
        var request = new AtomicReference<MockHttpServletRequest>();
        var point = new PunchStoreReferences.Point(UUID.randomUUID(),new BigDecimal("120.1"),new BigDecimal("30.2"),
                BigDecimal.TEN,Instant.parse("2026-12-01T01:00:00Z"));
        server.createContext(PunchStoreReferences.PATH,e->{
            var r=new MockHttpServletRequest(e.getRequestMethod(),e.getRequestURI().getRawPath());
            r.setQueryString(e.getRequestURI().getRawQuery());
            e.getRequestHeaders().forEach((key,values)->r.addHeader(key,values.getFirst()));
            request.set(r);
            posted.set(new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            var bytes=("""
                    {"code":"OK","data":[{"punchId":"%s","storeName":"球馆","storeAddress":"测试街1号","distanceMeters":13}]}
                    """.formatted(point.punchId())).getBytes(StandardCharsets.UTF_8);
            e.getResponseHeaders().set("Content-Type","application/json");
            e.sendResponseHeaders(200,bytes.length);
            e.getResponseBody().write(bytes);
            e.close();
        });
        server.start();
        try(var auth=mockStatic(AuthorizationContext.class)) {
            var user=UUID.randomUUID();
            var caller=new CallerIdentity("TENANT",user,UUID.randomUUID(),user,null,UUID.randomUUID(),1,1,1,
                    Set.of(),Set.of("sales:track:own:read","crm:pool:public-read"));
            auth.when(AuthorizationContext::requireCurrent).thenReturn(caller);
            var client=new HttpPunchStoreClient(RestClient.builder(),signer,"http://127.0.0.1:"+server.getAddress().getPort());
            assertThat(client.lookup(List.of(point))).containsExactly(
                    new PunchStoreReferences.Match(point.punchId(),"球馆","测试街1号",13));
            var r=request.get();
            assertThat(r.getMethod()).isEqualTo("POST");
            assertThat(r.getQueryString()).isNull();
            assertThat(signer.verify(r)).isTrue();
            assertThat(r.getHeader(RequestHeaders.USER_ID)).isEqualTo(user.toString());
            assertThat(r.getHeader(RequestHeaders.PERMISSIONS)).contains("crm:pool:public-read");
            var decoded=new ObjectMapper().readValue(posted.get(),PunchStoreReferences.Point[].class);
            assertThat(decoded).containsExactly(point);
        } finally { server.stop(0); }
    }
}
