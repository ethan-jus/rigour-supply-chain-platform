package com.rigour.merchant.infrastructure.integration;

import static org.assertj.core.api.Assertions.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;

class HttpStorePoiClientTest {
    HttpServer server;HttpStorePoiClient client;TrustedContextSigner signer;
    String body;int status;MockHttpServletRequest request;
    @BeforeEach void start()throws Exception {
        var trust=new ContextTrustProperties();trust.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        signer=new TrustedContextSigner(trust);
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/integration",exchange->{
            request=new MockHttpServletRequest("GET",exchange.getRequestURI().getRawPath());
            request.setQueryString(exchange.getRequestURI().getRawQuery());
            exchange.getRequestHeaders().forEach((key,values)->request.addHeader(key,values.getFirst()));
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });
        server.start();client=new HttpStorePoiClient(RestClient.builder(),signer,"http://127.0.0.1:"+server.getAddress().getPort());
    }
    @AfterEach void stop(){if(server!=null)server.stop(0);}
    @Test void signsServiceIdentityAndReadsRealHttpJsonContract() {
        status=200;body="""
          {"code":"OK","data":[{"id":"B001","name":"球馆","address":"地址","publicPhone":null,"typeCode":"080113","areaCode":"330105","longitude":120.1,"latitude":30.2}]}
          """;
        assertThat(client.search(UUID.randomUUID().toString(),"球馆","330105")).singleElement().satisfies(p->assertThat(p.areaCode()).isEqualTo("330105"));
        assertThat(signer.verify(request)).isTrue();
        assertThat(request.getHeader(RequestHeaders.PERMISSIONS)).isEqualTo("integration:amap:read");
    }
    @Test void optionalSearchCodeCrossesInternalHttpAndIsAbsentFromAdmission() {
        status=200;body="""
          {"code":"OK","data":[{"id":"T1","name":"南门涮肉","address":"一路8号","provider":"TIANDITU","tiandituTypeCode":"110101","areaCode":"110101","longitude":116.4,"latitude":39.9}]}
          """;
        var poi=client.discover(UUID.randomUUID().toString(),"饭店","110101",116.4,39.9,3000).getFirst();
        assertThat(poi.tiandituTypeCode()).isEqualTo("110101");
        assertThat(poi.typeCode()).isNull();
        var mapper=new tools.jackson.databind.ObjectMapper();
        assertThat(mapper.writeValueAsString(poi.withoutSearchMetadata())).doesNotContain("tiandituTypeCode");
    }
    @Test void dualProviderUsesDedicatedScopeAndPreservesOnlySafeFailureDetails() {
        String tenant=UUID.randomUUID().toString();
        status=200;body="""
          {"code":"OK","data":[{"id":"T_01","provider":"TIANDITU","name":"甲+乙","address":"地址","areaCode":"330105","longitude":120.1,"latitude":30.2}]}
          """;
        assertThat(client.discover(tenant,"甲+乙","330105",null,null,null)).singleElement()
                .satisfies(p->assertThat(p.provider()).isEqualTo("TIANDITU"));
        assertThat(request.getQueryString()).contains("%2B").doesNotContain("afterMiss");
        assertThat(client.afterMiss(tenant,"甲+乙","330105",null,null,null)).hasSize(1);
        assertThat(request.getQueryString()).contains("afterMiss=true","%2B");
        assertThat(signer.verify(request)).isTrue();
        assertThat(request.getHeader(RequestHeaders.PERMISSIONS)).isEqualTo("integration:store-lookup:read");
        status=503;body="""
          {"code":"SERVICE_UNAVAILABLE","message":"secret","details":[{"field":"amap","reason":"AMAP_DAILY_LIMIT","message":"secret"},
             {"field":"tianditu","reason":"TIANDITU_ACCESS","message":"secret"}]}
          """;
        assertThatThrownBy(()->client.discoverLocation(tenant,120,30,"GCJ02")).isInstanceOfSatisfying(BusinessException.class,e->{
            assertThat(e.getDetails()).extracting(d->d.reason()).containsExactly("AMAP_DAILY_LIMIT","TIANDITU_ACCESS");
            assertThat(e.getDetails().toString()).doesNotContain("secret");
        });
    }
    @Test void preservesOnlyKnownProviderReasonWithoutRawRemoteMessage() {
        status=503;body="""
          {"code":"SERVICE_UNAVAILABLE","message":"private secret","details":[{"field":"amap","reason":"AMAP_IP_NOT_ALLOWED","message":"remote secret"}]}
          """;
        assertThatThrownBy(()->client.detail(UUID.randomUUID().toString(),"B001")).isInstanceOfSatisfying(BusinessException.class,e->{
            assertThat(e.getMessage()).contains("10005").doesNotContain("secret");
            assertThat(e.getDetails()).singleElement().satisfies(d->assertThat(d.reason()).isEqualTo("AMAP_IP_NOT_ALLOWED"));
        });
    }
    @Test void quotaReasonsArePreservedOnSearchAndLocationWithoutForwardingProviderMessages() {
        String tenant=UUID.randomUUID().toString();
        for (String reason:List.of("AMAP_DAILY_LIMIT","AMAP_RATE_LIMIT")) {
            status=503;
            body="""
                {"code":"SERVICE_UNAVAILABLE","message":"private secret","details":[{"field":"amap","reason":"%s","message":"private secret"}]}
                """.formatted(reason);
            assertUnavailable(reason,()->client.around(tenant,"球馆",120.1,30.2,3000));
            assertUnavailable(reason,()->client.search(tenant,"球馆","330105"));
            status=200;
            body="""
                {"code":"OK","data":{"status":"FAILED","errorCode":"%s","address":"private secret"}}
                """.formatted(reason);
            assertUnavailable(reason,()->client.resolve(tenant,120.1,30.2,"GCJ02"));
        }
    }
    private static void assertUnavailable(String reason,Runnable query) {
        assertThatThrownBy(query::run).isInstanceOfSatisfying(BusinessException.class,e->{
            assertThat(e.getErrorCode()).isEqualTo(com.rigour.shared.core.api.ErrorCode.SERVICE_UNAVAILABLE);
            assertThat(e.getMessage()).doesNotContain("secret");
            assertThat(e.getDetails()).singleElement().satisfies(d->{
                assertThat(d.field()).isEqualTo("amap");
                assertThat(d.reason()).isEqualTo(reason);
                assertThat(d.message()).doesNotContain("secret");
            });
        });
    }
    @Test void nonDailyFailuresReturnSafeReasonsForSearchAndReverseCoding() {
        String tenant = UUID.randomUUID().toString();
        var examples = java.util.Map.of("AMAP_10026", "AMAP_ACCOUNT_BLOCKED", "AMAP_10041", "AMAP_SERVICE_EXPIRED",
                "AMAP_40000", "AMAP_BALANCE_EXHAUSTED", "AMAP_10001", "AMAP_ACCESS_DENIED",
                "AMAP_DISABLED", "AMAP_DISABLED", "AMAP_BUDGET_LIMIT", "AMAP_BUDGET_LIMIT",
                "AMAP_CONNECTION_FAILED", "AMAP_CONNECTION_FAILED", "AMAP_FOREIGN_SECRET", "AMAP_UNAVAILABLE");
        for (var example : examples.entrySet()) {
            status = 503;
            body = """
                {"code":"SERVICE_UNAVAILABLE","details":[{"field":"amap","reason":"%s","message":"secret"}]}
                """.formatted(example.getKey());
            assertUnavailable(example.getValue(), () -> client.search(tenant, "球馆", "330105"));
            status = 200;
            body = """
                {"code":"OK","data":{"status":"FAILED","errorCode":"%s"}}
                """.formatted(example.getKey());
            assertUnavailable(example.getValue(), () -> client.resolve(tenant,120.1,30.2,"GCJ02"));
        }
        body = """
            {"code":"OK","data":{"status":"KEY_MISSING","errorCode":"AMAP_WEB_KEY_MISSING"}}
            """;
        assertUnavailable("AMAP_WEB_KEY_MISSING", () -> client.resolve(tenant,120.1,30.2,"WGS84"));
    }
    @Test void unknownUpstreamFailureNeverLeaksRawDiagnostics() {
        status=500;body="private upstream secret";
        assertThatThrownBy(()->client.detail(UUID.randomUUID().toString(),"B001")).isInstanceOf(BusinessException.class).hasMessageNotContaining("secret");
    }
    @Test void intakeVerificationSendsOnlyNameDistrictAndPage() {
        status=200;body="""
          {"code":"OK","data":{"items":[{"poiId":"B001","name":"瑞盖成都分公司","adcode":"510108","longitude":104.1,"latitude":30.6}],"total":21}}
          """;
        var page=client.searchPage(UUID.randomUUID().toString(),"瑞盖成都分公司","510108",2);
        assertThat(page.total()).isEqualTo(21);
        assertThat(page.items()).singleElement().satisfies(p->assertThat(p.areaCode()).isEqualTo("510108"));
        assertThat(request.getRequestURI()).isEqualTo("/internal/v1/integration/amap/pois");
        assertThat(java.net.URLDecoder.decode(request.getQueryString(),StandardCharsets.UTF_8))
                .isEqualTo("keyword=瑞盖成都分公司&city=510108&page=2&size=20");
        assertThat(signer.verify(request)).isTrue();
    }
    @Test void nearbyContractMapsProviderIdentifiersAndKeepsSignedRadiusQuery() {
        status=200;body="""
          {"code":"OK","data":{"items":[{"poiId":"B001","name":"球馆","address":"地址","publicPhone":null,"typeCode":"080113","adcode":"330105","longitude":120.1,"latitude":30.2}],"total":1}}
          """;
        assertThat(client.around(UUID.randomUUID().toString(),"",120.1,30.2,1000)).singleElement().satisfies(p->{
            assertThat(p.id()).isEqualTo("B001");assertThat(p.areaCode()).isEqualTo("330105");assertThat(p.longitude()).isEqualByComparingTo("120.1");
        });
        assertThat(signer.verify(request)).isTrue();assertThat(request.getQueryString()).contains("radius=1000").contains("size=20");
    }
    @Test void nearbyOriginIsCalculatedEvenWhenIntegrationIsOffline() {
        body = "{}";
        status = 503;
        var point = client.convertGps(UUID.randomUUID().toString(), 116.397128, 39.916527);
        assertThat(point.coordinateSystem()).isEqualTo("GCJ02");
        assertThat(point.longitude()).isEqualTo(116.403372);
        assertThat(point.latitude()).isEqualTo(39.917931);
        assertThat(request).isNull();
    }
    @Test void locationResolutionUsesTheCorrectCoordinateEndpoint() {
        status=200;body="""
          {"code":"OK","data":{"status":"RESOLVED","formattedAddress":"浙江省杭州市","adcode":"330105","amapLongitude":120.105,"amapLatitude":30.202}}
          """;
        assertThat(client.resolve(UUID.randomUUID().toString(),120.1,30.2,"WGS84").amapLongitude()).isEqualTo(120.105);
        assertThat(request.getRequestURI()).endsWith("/reverse-geocode");assertThat(signer.verify(request)).isTrue();
        client.resolve(UUID.randomUUID().toString(),120.105,30.202,"GCJ02");
        assertThat(request.getRequestURI()).endsWith("/reverse-geocode/gcj02");assertThat(signer.verify(request)).isTrue();
    }
}
