package com.rigour.integration.infrastructure.amap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.integration.application.port.out.StoreMapBackup;
import com.rigour.integration.application.service.StoreLookupService;
import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import com.rigour.integration.infrastructure.config.AmapProperties;
import com.rigour.shared.context.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class AmapQuotaTest {
    private static final String DAILY = "AMAP_DAILY_LIMIT";
    private static final String RATE = "AMAP_RATE_LIMIT";
    private static final String NO_MATCH = """
            {"status":"1","count":"0","pois":[]}
            """;
    private static final String POI = """
            {"status":"1","count":"1","pois":[{"id":"B001","name":"球馆","location":"120.1,30.2"}]}
            """;
    private static final String ADDRESS = """
            {"status":"1","regeocode":{"formatted_address":"测试地点"}}
            """;
    private static final String DENIED = """
            {"status":"0","infocode":"10044","info":"USER_DAILY_QUERY_OVER_LIMIT","detail":"do not forward"}
            """;

    private static final class TestClock extends Clock {
        Instant time = Instant.parse("2026-12-30T06:00:00Z");
        void advance(int seconds) { time = time.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
        @Override public Instant instant() { return time; }
    }

    private final TestClock clock = new TestClock();
    private final AmapProperties settings = new AmapProperties();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final RestAmapPoiClient pois = new RestAmapPoiClient(builder.build(), settings,
            JsonMapper.builder().build(), new Wgs84Gcj02Converter(), meters, clock);
    private final AmapReverseGeocoder reverse = new AmapReverseGeocoder(builder.build(), settings,
            JsonMapper.builder().build(), new Wgs84Gcj02Converter(), meters, clock);

    @BeforeEach void prepare() {
        TenantContext.setTenantId("tenant-A");
        settings.setWebKey("test-key");
    }

    @AfterEach void clear() {
        TenantContext.clear();
        server.verify();
        meters.close();
    }

    private void response(String path, String payload) {
        server.expect(requestTo(containsString(path))).andRespond(withSuccess(payload, MediaType.APPLICATION_JSON));
    }

    private void denied(Runnable action, String expected) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AmapPoiException.class, ex -> {
            assertThat(ex.reason()).isEqualTo(expected);
            assertThat(ex.getMessage()).doesNotContain("do not forward", "test-key");
        });
    }

    private double count(String endpoint, String event) {
        return meters.get("rigour.amap.requests").tags("endpoint", endpoint, "event", event).counter().count();
    }

    private void around(String keyword) {
        pois.searchAround(keyword, BigDecimal.ONE, BigDecimal.ONE, 3000, 1, 20);
    }

    @ParameterizedTest
    @ValueSource(strings = {DENIED, "{\"status\":\"0\",\"infocode\":10003}",
            "{\"status\":\"0\",\"info\":\"USER_DAILY_QUERY_OVER_LIMIT\"}"})
    void dailyLimitStopsNewRequestsAcrossQueriesButDoesNotDisableOtherEndpointsOrLocalGps(String payload) {
        response("/place/around", payload);
        response("/place/text", POI);
        response("/place/detail", POI);
        response("/geocode/regeo", ADDRESS);
        response("/place/around", POI);
        denied(() -> around("a"), DAILY);
        for (int i=0; i<77; i++) {
            TenantContext.setTenantId("tenant-" + i);
            String next = "门店" + i;
            denied(() -> around(next), DAILY);
        }
        assertThat(count("around", "sent")).isEqualTo(1);
        assertThat(count("around", "daily_blocked")).isEqualTo(77);
        assertThat(pois.searchText("球馆", "330105", 1, 20).total()).isOne();
        assertThat(pois.detail("B001").name()).isEqualTo("球馆");
        assertThat(reverse.resolveGcj02(BigDecimal.ONE, BigDecimal.ONE).status()).isEqualTo("RESOLVED");
        assertThat(pois.convertGps(BigDecimal.ONE, BigDecimal.ONE).coordinateSystem()).isEqualTo("GCJ02");
        clock.advance(899);
        denied(() -> around("b"), DAILY);
        clock.advance(1);
        around("b");
        assertThat(count("around", "probe")).isEqualTo(1);
        assertThat(count("around", "success")).isEqualTo(1);
        meters.forEachMeter(meter -> assertThat(meter.getId().getTags().toString())
                .doesNotContain("tenant", "门店", "test-key", "球馆"));
    }

    @Test void quotaResetsAtBeijingMidnightAndDoesNotCacheDenialThroughReset() {
        clock.time = Instant.parse("2026-12-30T15:59:58Z");
        response("/place/text", DENIED);
        response("/place/text", POI);
        denied(() -> pois.searchText("甲", "330100", 1, 20), DAILY);
        clock.advance(1);
        denied(() -> pois.searchText("甲", "330100", 1, 20), DAILY);
        clock.advance(1);
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isOne();
    }

    @Test void reverseFailureHasStableCodeAndRecoversForAnIdenticalCoordinate() {
        response("/geocode/regeo", DENIED);
        response("/geocode/regeo", ADDRESS);
        assertThat(reverse.resolveGcj02(BigDecimal.ONE, BigDecimal.ONE).errorCode()).isEqualTo(DAILY);
        assertThat(reverse.resolve(BigDecimal.TEN, BigDecimal.TEN).errorCode()).isEqualTo(DAILY);
        clock.advance(900);
        assertThat(reverse.resolveGcj02(BigDecimal.ONE, BigDecimal.ONE).address()).isEqualTo("测试地点");
    }

    @ParameterizedTest
    @ValueSource(strings = {"10004", "10014", "10015", "10019", "10020", "10021", "http429"})
    void rateLimitsExpireFasterThanDailyLimits(String code) {
        if (code.equals("http429")) server.expect(requestTo(containsString("/place/detail")))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        else response("/place/detail", "{\"status\":\"0\",\"infocode\":\"" + code + "\"}");
        response("/place/detail", POI);
        denied(() -> pois.detail("B001"), RATE);
        clock.advance("10004".equals(code) ? 59 : 1);
        denied(() -> pois.detail("B002"), RATE);
        clock.advance(1);
        assertThat(pois.detail("B001").poiId()).isEqualTo("B001");
    }

    @Test void deniedHttpEnvelopeAndCredentialRotationCannotPoisonANewKey() {
        server.expect(requestTo(containsString("key=test-key"))).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(MediaType.APPLICATION_JSON).body(DENIED));
        server.expect(requestTo(containsString("key=new-key"))).andRespond(withSuccess(POI, MediaType.APPLICATION_JSON));
        denied(() -> around("x"), DAILY);
        denied(() -> around("y"), DAILY);
        settings.setWebKey("new-key");
        around("y");
        assertThat(count("around", "sent")).isEqualTo(2);
    }

    @Test void disabledPrimaryGoesStraightToBackupWithoutAnAmapRequestOrCoordinateShift() {
        settings.setSearchEnabled(false);
        settings.setReverseEnabled(false);
        var backup = mock(StoreMapBackup.class);
        var lookup = new StoreLookupService(pois, reverse, backup);
        var lng = new BigDecimal("116.4");
        var lat = new BigDecimal("39.9");
        var row = new Poi("td", "测试店", "示例路", null, null, "110101", lng, lat, "TIANDITU");
        var point = new IntakeLocation("RESOLVED", "示例路", "110101", 116.4, 39.9, "TIANDITU");
        when(backup.enabled()).thenReturn(true);
        when(backup.search("测试店", "110101", null, null, null)).thenReturn(List.of(row));
        when(backup.search("测试店", "", lng, lat, 3000)).thenReturn(List.of(row));
        when(backup.reverse(lng, lat, "GCJ02")).thenReturn(point);
        assertThat(lookup.search("测试店", "110101", null, null, null)).containsExactly(row);
        assertThat(lookup.search("测试店", "", lng, lat, 3000)).containsExactly(row);
        assertThat(lookup.punchAddress(lng, lat)).isEqualTo(point);
        verify(backup).reverse(lng, lat, "GCJ02");
        // 没有为高德配置任何 Mock 响应，意外的 HTTP 请求会直接失败。
    }

    @Test void searchAndReverseAreIndependentAndDisabledOperationsNeverReuseProviderData() {
        settings.setProviderResultCacheEnabled(true);
        response("/geocode/regeo", ADDRESS);
        response("/place/text", POI);
        settings.setSearchEnabled(false);
        denied(() -> pois.searchText("甲", "330105", 1, 20), "AMAP_DISABLED");
        denied(() -> around("甲"), "AMAP_DISABLED");
        denied(() -> pois.detail("B001"), "AMAP_DISABLED");
        assertThat(reverse.resolveGcj02(BigDecimal.ONE, BigDecimal.ONE).status()).isEqualTo("RESOLVED");
        settings.setReverseEnabled(false);
        assertThat(reverse.resolveGcj02(BigDecimal.ONE, BigDecimal.ONE).errorCode()).isEqualTo("AMAP_DISABLED");
        assertThat(reverse.resolve(BigDecimal.TEN, BigDecimal.TEN).errorCode()).isEqualTo("AMAP_DISABLED");
        assertThat(pois.convertGps(BigDecimal.ONE, BigDecimal.ONE).coordinateSystem()).isEqualTo("GCJ02");
        settings.setSearchEnabled(true);
        assertThat(pois.searchText("甲", "330105", 1, 20).total()).isOne();
        settings.setSearchEnabled(false);
        denied(() -> pois.searchText("甲", "330105", 1, 20), "AMAP_DISABLED");
        assertThat(count("text", "sent")).isOne();
        assertThat(count("reverse", "sent")).isOne();
    }

    @Test void disabledProviderDoesNotSendOrReuseResultsWhileLocalConversionRemainsAvailable() {
        settings.setProviderResultCacheEnabled(true);
        response("/place/text", POI);
        response("/place/text", NO_MATCH);
        assertThat(pois.searchText("甲","330105",1,20).total()).isOne();
        settings.setWebServiceEnabled(false);
        denied(() -> pois.searchText("甲","330105",1,20), "AMAP_DISABLED");
        denied(() -> pois.detail("B001"), "AMAP_DISABLED");
        denied(() -> around("甲"), "AMAP_DISABLED");
        assertThat(reverse.resolveGcj02(BigDecimal.ONE, BigDecimal.ONE).errorCode()).isEqualTo("AMAP_DISABLED");
        assertThat(pois.convertGps(BigDecimal.ONE, BigDecimal.ONE).coordinateSystem()).isEqualTo("GCJ02");
        assertThat(count("text", "sent")).isOne();
        settings.setWebServiceEnabled(true);
        clock.advance(1);
        assertThat(pois.searchText("甲","330105",1,20).total()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings={"10001","10002","10012","10026","10041","40000","40002"})
    void authSuspensionExpiryAndBalanceAreNotMistakenForDailyExhaustion(String code) {
        server.expect(requestTo(containsString("/place/text"))).andRespond(withStatus(HttpStatus.FORBIDDEN)
                .contentType(MediaType.APPLICATION_JSON).body("""
                    {"infocode":"%s", "info":"private", "detail":"do not forward"}
                    """.formatted(code)));
        response("/place/text", NO_MATCH);
        var reason = "AMAP_" + code;
        denied(() -> pois.searchText("甲","330105",1,20), reason);
        clock.advance(899);
        denied(() -> pois.searchText("乙","330105",1,20), reason);
        assertThat(count("text","sent")).isOne();
        clock.advance(1);
        assertThat(pois.searchText("甲","330105",1,20).total()).isZero();
    }

    @Test void infoOnlyReplyKeepsTheExactKnownCodeButNeverTheRawDetail() {
        var mapper = JsonMapper.builder().build();
        for (var item : Map.of("USER_DAILY_QUERY_OVER_LIMIT","10044","DAILY_QUERY_OVER_LIMIT","10003",
                "QUOTA_PLAN_RUN_OUT","40000").entrySet()) {
            var failure = AmapQuota.providerFailure(mapper.readTree(
                    "{\"info\":\"" + item.getKey() + ",secret\"}"), "地图不可用");
            assertThat(failure.providerCode()).isEqualTo(item.getValue());
            assertThat(failure.getMessage()).doesNotContain("secret");
        }
        var other = AmapQuota.providerFailure(mapper.readTree("{\"infocode\":\"key=secret\"}"), "地图不可用");
        assertThat(other.reason()).isEqualTo("AMAP_UNAVAILABLE");
        assertThat(other.providerCode()).isNull();
    }

    @Test void configurableBudgetCountsOnlyExternalAttemptsAndCanBeRaised() {
        settings.setDailyBudget(Map.of("around", 1));
        settings.setProviderResultCacheEnabled(true);
        response("/place/around", NO_MATCH);
        response("/place/around", POI);
        response("/place/around", POI);
        around("ABC");
        around("  abc  ");
        denied(() -> around("other"), AmapQuota.BUDGET);
        assertThat(count("around", "hit")).isOne();
        assertThat(count("around", "budget_blocked")).isOne();
        settings.setDailyBudget(Map.of("around", 2));
        clock.advance(1);
        around("other");
        denied(() -> around("third"), AmapQuota.BUDGET);
        clock.advance(86400);
        around("third");
    }

    @Test void successfulResultCacheDisabledByDefaultAndClearedOnRevokeAndRotation() {
        for (String payload : new String[]{NO_MATCH, POI, POI, NO_MATCH, POI}) response("/place/text", payload);
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isZero();
        clock.advance(1);
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isOne();
        settings.setProviderResultCacheEnabled(true);
        clock.advance(1);
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isOne();
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isOne();
        settings.setWebKey("other");
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isZero();
        settings.setProviderResultCacheEnabled(false);
        clock.advance(1);
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isOne();
        assertThat(count("text", "sent")).isEqualTo(5);
        assertThat(count("text", "hit")).isOne();
    }

    @Test void malformedResultsDoNotBecomeEmptyMatchesAndFailOnlyTheSameRequestForThreeSeconds() {
        response("/place/text", "{\"status\":\"1\",\"count\":\"1\",\"pois\":[{\"location\":\"181,91\"}]}");
        response("/place/text", POI);
        response("/place/text", NO_MATCH);
        denied(() -> pois.searchText("甲", "330100", 1, 20), "AMAP_UNAVAILABLE");
        clock.advance(1);
        denied(() -> pois.searchText("甲", "330100", 1, 20), "AMAP_UNAVAILABLE");
        TenantContext.setTenantId("tenant-B");
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isOne();
        TenantContext.setTenantId("tenant-A");
        clock.advance(2);
        assertThat(pois.searchText("甲", "330100", 1, 20).total()).isZero();
        assertThat(count("text", "failure_hit")).isOne();
    }

    @Test void oneProbeAtATimeAfterCooldownEvenWhenManyUsersRetry() throws Exception {
        var guard = new AmapQuota("test-key", "text", settings, meters, clock);
        denied(() -> guard.execute(k -> { throw new AmapPoiException(DAILY,"超额"); }), DAILY);
        clock.advance(900);
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var probe = new FutureTask<>(() -> guard.execute(k -> {
            entered.countDown();
            try { return finish.await(4, TimeUnit.SECONDS); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        }));
        Thread.startVirtualThread(probe);
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            denied(() -> guard.execute(Function.identity()), DAILY);
        } finally { finish.countDown(); }
        assertThat(probe.get(3, TimeUnit.SECONDS)).isTrue();
        assertThat(count("text", "sent")).isEqualTo(2);
    }

    @Test void applicationSettingsBindPerEndpointAndDefaultToNoProviderDataStorage() throws Exception {
        var env = new MockEnvironment();
        var yaml = new YamlPropertySourceLoader().load("integration", new ClassPathResource("application.yml"));
        yaml.forEach(env.getPropertySources()::addLast);
        var defaults = Binder.get(env).bind("rigour.amap", AmapProperties.class).get();
        assertThat(defaults.isProviderResultCacheEnabled()).isFalse();
        assertThat(defaults.isEndpointEnabled("around")).isFalse();
        assertThat(defaults.isEndpointEnabled("text")).isFalse();
        assertThat(defaults.isEndpointEnabled("detail")).isFalse();
        assertThat(defaults.isEndpointEnabled("reverse")).isTrue();
        assertThat(defaults.getQps()).containsExactlyInAnyOrderEntriesOf(
                Map.of("around",1, "text",1, "detail",1, "reverse",1));
        assertThat(defaults.getDailyBudget().values()).containsOnly(0);
        env.setProperty("RIGOUR_AMAP_PROVIDER_RESULT_CACHE_ENABLED","true");
        env.setProperty("RIGOUR_AMAP_SEARCH_ENABLED", "true");
        env.setProperty("RIGOUR_AMAP_REVERSE_ENABLED", "false");
        env.setProperty("RIGOUR_AMAP_QPS_TEXT","7");
        env.setProperty("RIGOUR_AMAP_DAILY_BUDGET_AROUND","123");
        var enabled = Binder.get(env).bind("rigour.amap", AmapProperties.class).get();
        assertThat(enabled.isProviderResultCacheEnabled()).isTrue();
        assertThat(enabled.isEndpointEnabled("text")).isTrue();
        assertThat(enabled.isEndpointEnabled("reverse")).isFalse();
        assertThat(enabled.getQps()).containsEntry("text", 7).containsEntry("around", 1);
        assertThat(enabled.getDailyBudget()).containsEntry("around",123).containsEntry("text",0);
    }

    @Test void expiryDoesNotLetACachedPositiveResultHideOngoingProviderFailure() {
        settings.setProviderResultCacheEnabled(true);
        response("/place/text", POI);
        response("/place/text", DENIED);
        assertThat(pois.searchText("甲","330100",1,20).total()).isOne();
        clock.advance(1);
        denied(() -> pois.searchText("乙","330100",1,20), DAILY);
        assertThat(pois.searchText("甲","330100",1,20).total()).isOne();
        clock.advance(299);
        denied(() -> pois.searchText("甲","330100",1,20), DAILY);
    }

    @Test void differentQueriesQueueForOnlyOneSlotAndRejectFurtherBacklog() throws Exception {
        var guard = new AmapQuota("test-key", "text", settings, meters, Clock.systemUTC());
        var calls = new AtomicInteger();
        Function<String,Integer> loader = k -> calls.incrementAndGet();
        long started = System.nanoTime();
        assertThat(guard.execute(loader)).isOne();
        var second = new FutureTask<>(() -> guard.execute(loader));
        var worker = Thread.startVirtualThread(second);
        await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofMillis(800))
                .until(() -> worker.getState() == Thread.State.TIMED_WAITING);
        denied(() -> guard.execute(loader), RATE);
        assertThat(second.get(2, TimeUnit.SECONDS)).isEqualTo(2);
        assertThat(Duration.ofNanos(System.nanoTime()-started)).isGreaterThanOrEqualTo(Duration.ofMillis(990));
        assertThat(count("text", "queue_full")).isOne();
    }
}
