package com.rigour.analytics;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.analytics.infrastructure.integration.HttpBiSourceSnapshotClient;
import com.rigour.shared.context.TrustedContextSigner;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

class DirectorySourceTest {
    @Test void switchAndTenantIsolation(@TempDir Path root) throws Exception {
        UUID t=UUID.randomUUID();
        var signer=mock(TrustedContextSigner.class);
        when(signer.sign(anyString(),anyString(),isNull(),anyMap())).thenReturn(new TrustedContextSigner.SignedContext("k","0","s"));
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var url="http://127.0.0.1:"+server.getAddress().getPort();
        server.createContext("/internal/v1/crm/analytics-source/wecom-directory", x->{
            byte[] body=("""
                {"tenant":"%s","observed":123,"sellers":[{"id":"1","code":"A","department":"2","days":{"2026-12-01":[0]}}],
                "reconciliation":{"enterprise":2}}
                """).formatted(t).getBytes();
            x.getResponseHeaders().set("Content-Type","application/json");
            x.sendResponseHeaders(200,body.length);
            try(var out=x.getResponseBody()){out.write(body);}
        });
        server.start();
        try{
            var client=new HttpBiSourceSnapshotClient(signer,url,url,url,url,url,url,RestClient.builder());
            Path file=root.resolve("old.json");
            Files.writeString(file,"{\"tenant\":\""+t+"\",\"observed\":100,\"sellers\":[]}");
            ReflectionTestUtils.setField(client,"snapshotPath",file.toString());
            assertThat(client.snapshot(t).orElseThrow().observed()).isEqualTo(100);
            ReflectionTestUtils.setField(client,"wecomSource","crm-db");
            assertThat(client.snapshot(t).orElseThrow().reconciliation()).containsEntry("enterprise",2);
            assertThat(client.snapshot(UUID.randomUUID()).orElseThrow().observed()).isZero();
        }finally{server.stop(0);}
    }
}
