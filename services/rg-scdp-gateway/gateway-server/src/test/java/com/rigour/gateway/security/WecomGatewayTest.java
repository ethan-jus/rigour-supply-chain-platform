package com.rigour.gateway.security;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.shared.context.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.web.client.RestClient;

class WecomGatewayTest {
    private final WecomCallbackFilter filter=new WecomCallbackFilter(RestClient.builder(),mock(TrustedContextSigner.class),"http://test");
    private final String route="/callbacks/wecom/v1/"+"a".repeat(32);
    private int request(String method,String path,String query,int size)throws Exception{
        var r=new MockHttpServletRequest(method,path);r.setQueryString(query);r.setContent(new byte[size]);
        var response=new MockHttpServletResponse();
        filter.doFilter(r,response,new MockFilterChain());
        return response.getStatus();
    }
    @Test void freshSignedRequestToInternalHandler()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var received=new AtomicReference<com.sun.net.httpserver.Headers>();
        var content=new AtomicReference<String>();
        server.createContext("/internal/v1/integration/wecom/callback",exchange->{
            received.set(exchange.getRequestHeaders());
            content.set(new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add("Content-Type","text/plain");
            exchange.sendResponseHeaders(200,7);
            try(var stream=exchange.getResponseBody()){stream.write("success".getBytes());}
        });
        server.start();
        try{
            var props=new ContextTrustProperties();
            props.setActiveKeyId("test");
            props.setKeysBase64(Map.of("test",Base64.getEncoder().encodeToString(new byte[32])));
            var gateway=new WecomCallbackFilter(RestClient.builder(),new TrustedContextSigner(props),
                    "http://127.0.0.1:"+server.getAddress().getPort());
            var r=new MockHttpServletRequest("POST",route);
            r.setQueryString("timestamp=123&nonce=test&msg_signature=abc");
            r.addHeader(RequestHeaders.TENANT_ID,"outside");
            r.addHeader("X-Example","outside");
            r.setContent("<xml/>".getBytes());
            var response=new MockHttpServletResponse();
            gateway.doFilter(r,response,new MockFilterChain());
            assertEquals("success",response.getContentAsString());
            assertNull(received.get().getFirst(RequestHeaders.TENANT_ID));
            assertNull(received.get().getFirst("X-Example"));
            assertEquals("SERVICE",received.get().getFirst(RequestHeaders.PRINCIPAL_SCOPE));
            assertNotNull(received.get().getFirst(RequestHeaders.CONTEXT_SIGNATURE));
            assertTrue(content.get().contains("<xml/>"));
        }finally{server.stop(0);}
    }
    @Test void exactRouteQueryAndSizeOnly()throws Exception{
        assertEquals(404,request("PUT",route,"",0));
        assertEquals(404,request("POST",route+"/","",32));
        assertEquals(400,request("POST",route,"nonce=a&nonce=b",40));
        assertEquals(400,request("POST",route,"nonce=a",65537));
        assertEquals(400,request("GET",route,"nonce=a",0));
        assertEquals(200,request("GET","/api/v1/orders","",0));
    }
}
