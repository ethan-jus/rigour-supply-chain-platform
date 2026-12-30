package com.rigour.integration.infrastructure.amap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.rigour.integration.application.port.out.AmapPoiClient.NearbyPoiPage;
import com.rigour.integration.application.port.out.AmapPoiClient.GpsPoint;
import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.integration.infrastructure.config.AmapProperties;
import com.rigour.shared.context.TenantContext;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class RestAmapPoiClientTest {

    private final AmapProperties properties = properties();

    @BeforeEach void tenant() { TenantContext.setTenantId("tenant-a"); }
    @AfterEach void clear() { TenantContext.clear(); }

    private static String poi(String name) {
        return """
                {"status":"1","count":"1","pois":[{"id":"B001","name":"%s","location":"120.1,30.2"}]}
                """.formatted(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "around", "detail"})
    void mergesOnlyInFlightRequestsAndRefetchesUncachedResults(String endpoint) throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        if (!endpoint.equals("detail")) properties.setNearbyCacheTtl(Duration.ZERO);
        var client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.expect(requestTo(containsString("/place/" + endpoint))).andRespond(request -> {
            started.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return withSuccess(poi("旧名称"), MediaType.APPLICATION_JSON).createResponse(request);
        });
        server.expect(requestTo(containsString("/place/" + endpoint)))
                .andRespond(withSuccess(poi("新名称"), MediaType.APPLICATION_JSON));
        Supplier<String> query = () -> switch (endpoint) {
            case "text" -> client.searchText("门店", "330105", 1, 20).items().getFirst().name();
            case "around" -> client.searchAround("门店", BigDecimal.ONE, BigDecimal.ONE, 3000, 1, 20)
                    .items().getFirst().name();
            default -> client.detail("B001").name();
        };
        var first = tenantTask(query);
        var second = tenantTask(query);
        Thread.startVirtualThread(first);
        try {
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            var waiting = Thread.startVirtualThread(second);
            await().atMost(Duration.ofSeconds(3)).until(() -> waiting.getState() == Thread.State.WAITING);
        } finally {
            release.countDown();
        }
        assertThat(first.get(3, TimeUnit.SECONDS)).isEqualTo("旧名称");
        assertThat(second.get(3, TimeUnit.SECONDS)).isEqualTo("旧名称");
        assertThat(query.get()).isEqualTo("新名称");
        server.verify();
    }

    private static FutureTask<String> tenantTask(Supplier<String> query) {
        return new FutureTask<>(() -> {
            TenantContext.setTenantId("tenant-a");
            try { return query.get(); }
            finally { TenantContext.clear(); }
        });
    }

    @Test void searchesAndTemporaryFailuresAreTenantScoped() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/text")))
                .andRespond(withSuccess("{\"status\":\"0\",\"infocode\":\"10016\"}", MediaType.APPLICATION_JSON));
        for (var tenant : List.of("tenant-b", "tenant-a")) {
            for (var endpoint : List.of("text", "around")) {
                server.expect(requestTo(containsString("/place/" + endpoint)))
                        .andRespond(withSuccess(poi(tenant), MediaType.APPLICATION_JSON));
            }
        }
        assertThatThrownBy(() -> client.searchText("门店", "330105", 1, 20)).isInstanceOf(AmapPoiException.class);
        assertThatThrownBy(() -> client.searchText("门店", "330105", 1, 20)).isInstanceOf(AmapPoiException.class);
        for (var tenant : List.of("tenant-b", "tenant-a", "tenant-b")) {
            TenantContext.setTenantId(tenant);
            assertThat(client.searchText("tenant-a".equals(tenant) ? "另一家" : "门店", "330105", 1, 20).items().getFirst().name()).isEqualTo(tenant);
            assertThat(client.searchAround("门店", BigDecimal.ONE, BigDecimal.ONE, 3000, 1, 20)
                    .items().getFirst().name()).isEqualTo(tenant);
        }
        server.verify();
    }

    @Test
    void normalizesGpsWithoutWebKeyOrUpstreamRequest() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        properties.setWebKey("");
        var client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        var point = client.convertGps(new BigDecimal("116.397128"), new BigDecimal("39.916527"));
        assertThat(point.coordinateSystem()).isEqualTo("GCJ02");
        assertThat(point.longitude()).isEqualByComparingTo("116.403372");
        assertThat(point.latitude()).isEqualByComparingTo("39.917931");
        server.verify();
    }

    @Test
    void batchUsesSameLocalConversionPreservingOrderAndDuplicatesEvenWithConfiguredKey() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        var first = new GpsPoint(new BigDecimal("120.100"), new BigDecimal("30.200"));
        var second = new GpsPoint(new BigDecimal("120.101"), new BigDecimal("30.201"));
        var a = client.convertGps(first.longitude(), first.latitude());
        var b = client.convertGps(second.longitude(), second.latitude());
        assertThat(a).isNotEqualTo(b);
        assertThat(client.convertGpsBatch(List.of(first, second, first))).containsExactly(a, b, a);
        assertThat(client.convertGpsBatch(java.util.Collections.nCopies(40, first))).hasSize(40).containsOnly(a);
        server.verify();
    }

    @Test
    void rejectsInvalidPointsAndInvalidBatchSizesBeforeConversion() {
        var client = new RestAmapPoiClient(RestClient.builder().build(), properties, JsonMapper.builder().build());
        var point = new GpsPoint(BigDecimal.ONE, BigDecimal.ONE);
        assertThatThrownBy(() -> client.convertGpsBatch(List.of())).isInstanceOf(AmapPoiException.class);
        assertThatThrownBy(() -> client.convertGpsBatch(java.util.Collections.nCopies(41, point)))
                .isInstanceOf(AmapPoiException.class);
        assertThatThrownBy(() -> client.convertGpsBatch(List.of(point, new GpsPoint(null, BigDecimal.ONE))))
                .isInstanceOf(AmapPoiException.class);
        assertThatThrownBy(() -> client.convertGps(new BigDecimal("180.0001"), BigDecimal.ZERO))
                .isInstanceOf(AmapPoiException.class);
        assertThatThrownBy(() -> client.convertGps(BigDecimal.ZERO, new BigDecimal("-90.0001")))
                .isInstanceOf(AmapPoiException.class);
    }

    @Test void ipWhitelistRejectionHasSafeStableReasonForSearchAndDetail() {
        RestClient.Builder builder=RestClient.builder();
        MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client=new RestAmapPoiClient(builder.build(),properties,JsonMapper.builder().build());
        String denied="{\"status\":\"0\",\"info\":\"INVALID_USER_IP\",\"infocode\":\"10005\",\"diagnostic\":\"private secret\"}";
        server.expect(requestTo(containsString("/place/text"))).andRespond(withSuccess(denied,MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/place/detail"))).andRespond(withSuccess(denied,MediaType.APPLICATION_JSON));
        for(Runnable call:java.util.List.<Runnable>of(()->client.searchText("球馆","330105",1,20),()->client.detail("B001"))) {
            assertThatThrownBy(call::run).isInstanceOfSatisfying(AmapPoiException.class,e->{
                assertThat(e.reason()).isEqualTo("AMAP_IP_NOT_ALLOWED");
                assertThat(e.getMessage()).contains("10005").doesNotContain("secret");
            });
        }
        server.verify();
    }

    @Test void readsPoiDetailAndPublicPhoneButRejectsMismatchedIdentity() {
        RestClient.Builder builder=RestClient.builder();
        MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client=new RestAmapPoiClient(builder.build(),properties,JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/detail")))
                .andExpect(queryParam("id","B001"))
                .andExpect(queryParam("extensions","all"))
                .andRespond(withSuccess("""
                  {"status":"1","pois":[{"id":"B001","name":"台球厅","adcode":"330105","tel":"0571-12345678","location":"120.15,30.28"}]}
                  """,MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/place/detail")))
                .andRespond(withSuccess("""
                  {"status":"1","pois":[{"id":"OTHER","name":"错误门店","location":"120.15,30.28"}]}
                  """,MediaType.APPLICATION_JSON));
        assertThat(client.detail("B001").publicPhone()).isEqualTo("0571-12345678");
        assertThatThrownBy(()->client.detail("B001")).isInstanceOf(AmapPoiException.class);
        server.verify();
    }

    @Test
    void parsesAroundResponseWithoutKeyInLogs() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/around")))
                .andExpect(queryParam("extensions", "all"))
                .andExpect(queryParam("key", "test-amap-key"))
                .andExpect(queryParam("location", "120.1,30.2"))
                .andExpect(queryParam("radius", "3000"))
                .andExpect(queryParam("keywords", "%E4%BE%BF%E5%88%A9%E5%BA%97"))
                .andRespond(withSuccess("""
                        {"status":"1","info":"OK","count":"2","pois":[
                          {"id":"B001","name":"测试便利店A","type":"购物服务",
                           "typecode":"060100","address":"科技园路1号",
                           "location":"120.100000,30.200000","distance":"120",
                           "cityname":"杭州市","adcode":"330106"},
                          {"id":"B002","name":"测试便利店B","type":"购物服务",
                           "typecode":"060100","address":"科技园路2号",
                           "location":"120.101000,30.201000","distance":"260"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        NearbyPoiPage page = client.searchAround("便利店", new BigDecimal("120.1"),
                new BigDecimal("30.2"), 3000, 1, 20);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(2);
        assertThat(page.items().get(0).poiId()).isEqualTo("B001");
        assertThat(page.items().get(0).name()).isEqualTo("测试便利店A");
        assertThat(page.items().get(0).distanceMeters()).isEqualByComparingTo("120");
        assertThat(page.items().get(0).cityName()).isEqualTo("杭州市");
        assertThat(page.items().get(0).adcode()).isEqualTo("330106");
        assertThat(page.items().get(1).longitude()).isEqualByComparingTo("120.101000");
        NearbyPoiPage cached = client.searchAround("便利店", new BigDecimal("120.10004"),
                new BigDecimal("30.20004"), 3000, 1, 20);
        assertThat(cached).isEqualTo(page);
        server.verify();
    }

    @Test
    void searchesTextInsideCityWithoutASelectionRadiusAndCachesTheKeyword() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/text")))
                .andExpect(queryParam("extensions", "all"))
                .andExpect(queryParam("key", "test-amap-key"))
                .andExpect(queryParam("keywords", "%E5%8F%B0%E7%90%83%E4%BF%B1%E4%B9%90%E9%83%A8"))
                .andExpect(queryParam("city", "%E5%8C%97%E4%BA%AC"))
                .andExpect(queryParam("citylimit", "true"))
                .andExpect(queryParam("offset", "25"))
                .andExpect(queryParam("page", "1"))
                .andRespond(withSuccess("""
                        {"status":"1","info":"OK","count":"1","pois":[
                          {"id":"B201","name":"城市内远距台球俱乐部","type":"体育休闲服务",
                           "typecode":"080000","address":"北京市海淀区远距路1号",
                           "location":"116.500000,39.990000",
                           "cityname":"北京市","adcode":"110108"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        NearbyPoiPage page = client.searchText("台球俱乐部", "北京", 1, 25);

        assertThat(page.items()).singleElement().satisfies(poi -> {
            assertThat(poi.poiId()).isEqualTo("B201");
            assertThat(poi.distanceMeters()).isNull();
            assertThat(poi.cityName()).isEqualTo("北京市");
        });
        assertThat(client.searchText("台球俱乐部", "北京", 1, 25)).isEqualTo(page);
        server.verify();
    }

    @Test
    void toleratesEmptyArrayScalarsAndSkipsOnlyMalformedPois() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/around")))
                .andRespond(withSuccess("""
                        {"status":"1","info":"OK","count":[],"pois":[
                          {"id":"B101","name":"空字段门店","type":[],"typecode":[],"address":[],
                           "location":"120.100000,30.200000","distance":120},
                          {"id":[],"name":"缺少ID","address":"坏数据",
                           "location":"120.101000,30.201000","distance":"20"},
                          "not-an-object",
                          {"id":"B102","name":"正常门店","type":"体育休闲服务",
                           "typecode":"080000","address":"科技园路2号",
                           "location":"120.102000,30.202000","distance":[]}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        NearbyPoiPage page = client.searchAround("门店", new BigDecimal("120.1"),
                new BigDecimal("30.2"), 3000, 1, 20);

        assertThat(page.total()).isZero();
        assertThat(page.items()).extracting(item -> item.poiId())
                .containsExactly("B101", "B102");
        assertThat(page.items().get(0).address()).isNull();
        assertThat(page.items().get(0).type()).isNull();
        assertThat(page.items().get(0).distanceMeters()).isEqualByComparingTo("120");
        assertThat(page.items().get(1).distanceMeters()).isNull();
        server.verify();
    }

    @Test
    void rejectsMalformedPoisContainerInsteadOfReportingAnEmptyResult() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/around")))
                .andRespond(withSuccess("""
                        {"status":"1","info":"OK","count":"1","pois":{}}
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.searchAround("门店", new BigDecimal("120.1"),
                new BigDecimal("30.2"), 3000, 1, 20))
                .isInstanceOf(AmapPoiException.class);
        server.verify();
    }

    @Test
    void failsWhenUpstreamReturnsBusinessError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestAmapPoiClient client = new RestAmapPoiClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(requestTo(containsString("/place/around")))
                .andRespond(withSuccess("""
                        {"status":"0","info":"INVALID_USER_KEY","count":"0","pois":[]}
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.searchAround(null, new BigDecimal("120.1"),
                new BigDecimal("30.2"), 3000, 1, 20))
                .isInstanceOf(AmapPoiException.class);
    }

    @Test
    void failsWhenKeyMissing() {
        AmapProperties empty = properties();
        empty.setWebKey("");
        RestAmapPoiClient client = new RestAmapPoiClient(RestClient.builder().build(), empty,
                JsonMapper.builder().build());
        assertThatThrownBy(() -> client.searchAround(null, new BigDecimal("120.1"),
                new BigDecimal("30.2"), 3000, 1, 20))
                .isInstanceOf(AmapPoiException.class);
    }

    private static AmapProperties properties() {
        AmapProperties properties = new AmapProperties();
        properties.setWebKey("test-amap-key");
        properties.setProviderResultCacheEnabled(true);
        properties.setQps(java.util.Map.of("around", 100, "text", 100, "detail", 100, "reverse", 100));
        properties.setConnectTimeout(Duration.ofSeconds(1));
        properties.setReadTimeout(Duration.ofSeconds(1));
        return properties;
    }
}
