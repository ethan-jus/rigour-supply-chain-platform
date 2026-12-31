package com.rigour.integration.infrastructure.tianditu;

import com.rigour.integration.application.port.out.StoreMapBackup.*;
import com.rigour.shared.core.math.GpsCoordinates;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class TiandituClientTest {
    private final RestClient.Builder builder=RestClient.builder().baseUrl("https://api.tianditu.gov.cn");
    private final MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
    private final SimpleMeterRegistry meters=new SimpleMeterRegistry();
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-30T01:00:00Z"), ZoneOffset.UTC);
    private final TiandituClient client=new TiandituClient(builder.build(),new ObjectMapper(),meters,"test",true,2,1,clock);
    private final BigDecimal lng=new BigDecimal("116.319033"),lat=new BigDecimal("39.941548");
    private static final String SAMPLE="""
            {"status":{"infocode":1000},"count":"3","pois":[
              {"hotPointID":"T_01","name":"国家图书馆","countyCode":"156110108","lonlat":"116.319033,39.941548","address":"中关村南大街33号","typeCode":"180203"},
              {"hotPointID":"T_01","name":"重复","countyCode":"156110108","lonlat":"116.32,39.95","address":"大街33号"},
              {"hotPointID":"T_02","name":"缺坐标","countyCode":"156110108","lonlat":"0,0","address":"大街33号"}]}
            """;
    @Test void cityDetailOneCallAndBudgetSharedWithAround() {
        server.expect(req->assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("/v2/search?","国家图书馆","156110000","\"queryType\":12","\"show\":2"))
                .andRespond(withSuccess(SAMPLE, MediaType.TEXT_PLAIN));
        var hit=client.search("国家图书馆","110000",null,null,null);
        assertThat(hit).singleElement().satisfies(p->{
            assertThat(p.areaCode()).isEqualTo("110108");
            assertThat(p.provider()).isEqualTo("TIANDITU");
            assertThat(p.typeCode()).isNull();
            assertThat(p.tiandituTypeCode()).isNull();
            assertThat(p.longitude()).isEqualByComparingTo(GpsCoordinates.toGcj02(lng,lat).longitude());
        });
        assertThatThrownBy(()->client.search("国家图书馆","",lng,lat,1000)).isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.LIMIT));
        server.verify();
    }
    private static String place(int id, String name, String code) {
        return """
                {"hotPointID":"S%d","name":"%s","address":"南门大街%d号","countyCode":"156110101",
                 "lonlat":"116.42,39.89","typeCode":"%s"}
                """.formatted(id,name,id,code);
    }
    @Test void ambiguousGateWordFindsBusinessesBeyondFirstHundredInOneRequest() {
        var rows = new java.util.ArrayList<String>();
        for (int i=0; i<100; i++) rows.add(place(i,"大学"+i+"南门","160100"));
        rows.add(place(101,"商场（南门）","130100"));
        rows.add(place(102,"南门-公交站",""));
        rows.add(place(103,"南门东街","230230"));
        rows.add(place(104,"南门社区","260115"));
        rows.add(place(105,"某餐馆","110101")); // 仅地址含南门
        rows.add(place(106,"宏源南门涮肉","110101"));
        rows.add(place(107,"南门理发","210204"));
        rows.add(place(108,"南门涮肉(天坛南门店)","110101"));
        rows.add(place(108,"重复南门涮肉","110101"));
        rows.add(place(109,"南门烤鱼",""));
        rows.add(place(110,"南门仓社区北门","120200"));
        rows.add(place(111,"大学南门店","130100"));
        rows.add(place(112,"南门仓社区地下停车场",""));
        rows.add(place(113,"南门仓社区卫生服务站",""));
        rows.add(place(114,"南门涮肉(停车场店)","110101"));
        rows.add(place(115,"南门社区便利店",""));
        server.expect(req -> assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("\"keyWord\":\"南门\"","\"queryType\":12","156110000","\"count\":150","\"start\":0")
                .doesNotContain("涮肉","mapBound","pointLonlat"))
                .andRespond(withSuccess("""
                    {"status":{"infocode":1000},"count":285658,"pois":[%s]}
                    """.formatted(String.join(",",rows)),MediaType.APPLICATION_JSON));
        var hits = client.search("南门","110000",null,null,null);
        assertThat(hits).extracting(p->p.name()).containsExactly("南门理发","南门涮肉(天坛南门店)","南门烤鱼",
                "南门涮肉(停车场店)","南门社区便利店","宏源南门涮肉","大学南门店");
        assertThat(hits).allMatch(p->p.tiandituTypeCode()==null && p.typeCode()==null);
        assertThat(meters.get("rigour.tianditu.requests").tag("event","sent").counter().count()).isEqualTo(1);
        server.verify();
    }
    @Test void nearbyGateUsesViewportAndOnlyEntrancesAreAnEmptyResult() {
        var center=GpsCoordinates.toGcj02(lng,lat);
        server.expect(req -> assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("\"keyWord\":\"东门\"","\"queryType\":2","mapBound","\"count\":150")
                .doesNotContain("specify","pointLonlat","queryRadius"))
                .andRespond(withSuccess("""
                    {"status":{"infocode":1000},"count":2,"pois":[%s,%s]}
                    """.formatted(place(1,"社区东门","120200"),place(2,"学校东门","160100")), MediaType.APPLICATION_JSON));
        assertThat(client.search("东门","",center.longitude(),center.latitude(),3000)).isEmpty();
        server.verify();
    }
    @Test void compoundDirectionDoesNotConfuseEntranceNotesWithBranchNames() {
        server.expect(req -> assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("\"keyWord\":\"东南门\"","\"count\":150"))
                .andRespond(withSuccess("""
                    {"status":{"infocode":1000},"count":5,"pois":[%s,%s,%s,%s,%s]}
                    """.formatted(place(1,"学院东南门(人行门)","160100"),place(2,"园区东南门（车行门）",""),
                        place(3,"东南门公交车站",""),place(4,"台球厅（东南门店）",""),place(5,"东南门便利店","")),
                        MediaType.APPLICATION_JSON));
        assertThat(client.search(" 东南门 ","110000",null,null,null)).extracting(p->p.name())
                .containsExactly("东南门便利店","台球厅（东南门店）");
        server.verify();
    }
    @Test void fullBrandKeepsRegularRegionalQueryEvenIfItContainsGateWords() {
        server.expect(req -> assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("\"keyWord\":\"南门涮肉\"","\"queryType\":12","\"count\":20"))
                .andRespond(withSuccess("""
                    {"status":{"infocode":1000},"count":1,"pois":[%s]}
                    """.formatted(place(1,"南门涮肉(东门店)","110101")),MediaType.APPLICATION_JSON));
        assertThat(client.search("南门涮肉","110000",null,null,null)).extracting(p->p.name()).containsExactly("南门涮肉(东门店)");
        server.verify();
    }
    @Test void nearbyReturnsOnlyScopedSixDigitClassificationAndNeverAssignsAmapIndustry() {
        server.expect(req -> assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("饭店","\"queryType\":3","\"queryRadius\":3000","\"count\":20")
                .doesNotContain("mapBound"))
                .andRespond(withSuccess("""
                {"status":{"infocode":1000},"count":"3","pois":[
                  {"hotPointID":"T_11","name":"南门涮肉","address":"一路1号","countyCode":"156110101","lonlat":"116.42,39.89","typeCode":"110101"},
                  {"hotPointID":"T_12","name":"快食铺","address":"一路2号","countyCode":"156110101","lonlat":"116.42,39.89","typeCode":110200},
                  {"hotPointID":"T_13","name":"测试店","address":"一路3号","countyCode":"156110101","lonlat":"116.42,39.89","typeCode":"110101;invalid"}
                ]}
                """,MediaType.APPLICATION_JSON));
        var found=client.search("饭店","",lng,lat,3000);
        assertThat(found).extracting(p->p.tiandituTypeCode()).containsExactly("110101","110200",null);
        assertThat(found).allSatisfy(p -> assertThat(p.typeCode()).isNull());
        server.verify();
    }
    @Test void aroundAndReverseKeepOneCoordinateSystemAndSeparateBudgets() {
        var origin=GpsCoordinates.toGcj02(lng,lat);
        server.expect(req->assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("\"queryType\":3","116.31903","39.94154","\"queryRadius\":3000"))
                .andRespond(withSuccess(SAMPLE,MediaType.APPLICATION_JSON));
        server.expect(req->assertThat(URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8))
                .contains("/geocoder?","116.31903","type=geocode")).andRespond(withSuccess("""
                {"status":"0","result":{"formatted_address":"中关村南大街33号","addressComponent":{"county_code":"156110108"}}}
                """,MediaType.TEXT_PLAIN));
        assertThat(client.search("台球馆","",origin.longitude(),origin.latitude(),3000)).hasSize(1);
        var point=client.reverse(origin.longitude(),origin.latitude(),"GCJ02");
        assertThat(point.adcode()).isEqualTo("110108");
        assertThat(point.amapLongitude()).isEqualTo(origin.longitude().doubleValue());
        assertThat(point.amapLatitude()).isEqualTo(origin.latitude().doubleValue());
        server.verify();
    }
    @Test void namedStoreSearchUsesOneViewportAcrossDistrictsAndKeepsCandidatesBeyondFirstTwenty() {
        var origin=GpsCoordinates.toGcj02(lng,lat);
        server.expect(req -> {
            String url = URLDecoder.decode(req.getURI().toString(),StandardCharsets.UTF_8);
            assertThat(url).contains("南门涮肉","\"queryType\":2","\"count\":50","\"show\":2","\"start\":0")
                    .doesNotContain("pointLonlat","queryRadius","specify");
            var edges = url.split("\"mapBound\":\"")[1].split("\"")[0].split(",");
            assertThat(edges).hasSize(4);
            double west=Double.parseDouble(edges[0]),south=Double.parseDouble(edges[1]),
                    east=Double.parseDouble(edges[2]),north=Double.parseDouble(edges[3]);
            assertThat((west+east)/2).isCloseTo(lng.doubleValue(),within(0.000003d));
            assertThat((south+north)/2).isCloseTo(lat.doubleValue(),within(0.000003d));
            assertThat(east-west).isBetween(0.070d,0.073d);
            assertThat(north-south).isBetween(0.054d,0.055d);
        }).andRespond(withSuccess("""
                {"status":{"infocode":1000},"count":21,"pois":[%s]}
                """.formatted(java.util.stream.IntStream.rangeClosed(1,21).mapToObj(i->"""
                  {"hotPointID":"N%d","name":"南门涮肉","address":"%d号","countyCode":"156%s","lonlat":"116.32,39.94"}
                  """.formatted(i,i,i==21?"110105":"110101")).collect(java.util.stream.Collectors.joining(","))),
                MediaType.APPLICATION_JSON));
        var hits=client.search("南门涮肉","110000",origin.longitude(),origin.latitude(),3000);
        assertThat(hits).hasSize(21);
        assertThat(hits.getLast().areaCode()).isEqualTo("110105");
        server.verify();
    }
    private final class SearchClock extends Clock {
        Instant now=clock.instant();
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now,zone); }
        @Override public Instant instant() { return now; }
        void advance(int seconds) { now=now.plusSeconds(seconds); }
    }
    @Test void isolatedSearchTimeoutLeavesNextRequestAvailableButRepeatedTimeoutsPauseSearch() {
        var time=new SearchClock();
        var api=new TiandituClient(builder.build(),new ObjectMapper(),meters,"test",true,2,5,time);
        server.expect(req->{}).andRespond(withException(new java.net.SocketTimeoutException("private-url")));
        server.expect(req->{}).andRespond(withSuccess(SAMPLE,MediaType.APPLICATION_JSON));
        server.expect(req->{}).andRespond(withException(new java.net.SocketTimeoutException()));
        server.expect(req->{}).andRespond(withException(new java.net.SocketTimeoutException()));
        server.expect(req->{}).andRespond(withSuccess(SAMPLE,MediaType.APPLICATION_JSON));
        assertThatThrownBy(()->api.search("南门","110000",null,null,null))
                .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.CONNECTION))
                .hasMessageNotContaining("private-url");
        // 一次失败仍占用 QPS 和当日预算，不在接入层内自行重试。
        assertThatThrownBy(()->api.search("南门","",lng,lat,1000))
                .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.LIMIT));
        time.advance(1);
        assertThat(api.search("饭店","",lng,lat,1000)).hasSize(1);
        for(int i=0;i<3;i++){
            time.advance(1);
            assertThatThrownBy(()->api.search("南门","110000",null,null,null))
                    .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.CONNECTION));
        }
        assertThat(meters.get("rigour.tianditu.requests").tag("event","blocked").counter().count()).isEqualTo(1);
        time.advance(10);
        assertThat(api.search("南门涮肉","",lng,lat,3000)).hasSize(1);
        time.advance(1);
        assertThatThrownBy(()->api.search("饭店","",lng,lat,1000))
                .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.LIMIT));
        server.verify();
    }
    @Test void providerRateLimitStillBlocksImmediatelyForOneMinute() {
        var time=new SearchClock();
        var api=new TiandituClient(builder.build(),new ObjectMapper(),meters,"test",true,2,3,time);
        server.expect(req->{}).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(req->{}).andRespond(withSuccess(SAMPLE,MediaType.APPLICATION_JSON));
        for(int i=0;i<2;i++){
            assertThatThrownBy(()->api.search("店","110000",null,null,null))
                    .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.LIMIT));
            time.advance(30);
        }
        assertThat(api.search("店","110000",null,null,null)).hasSize(1);
        server.verify();
    }
    @Test void separatedTimeoutsDoNotTripSearchAndReverseStillHasItsOwnCooldown() {
        var time=new SearchClock();
        var api=new TiandituClient(builder.build(),new ObjectMapper(),meters,"test",true,2,4,time);
        for(int i=0;i<3;i++) server.expect(req->{}).andRespond(withException(new java.net.SocketTimeoutException()));
        server.expect(req->{}).andRespond(withSuccess("""
                {"status":{"infocode":1000},"count":"1","pois":[%s]}
                """.formatted(place(1,"南门仓社区地下停车场","")),MediaType.APPLICATION_JSON));
        for(int i=0;i<2;i++) {
            assertThatThrownBy(()->api.reverse(lng,lat,"GCJ02"))
                    .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.CONNECTION));
            time.advance(1);
        }
        assertThat(meters.get("rigour.tianditu.requests").tag("endpoint","reverse").tag("event","blocked")
                .counter().count()).isEqualTo(1);
        assertThatThrownBy(()->api.search("南门","110000",null,null,null)).isInstanceOf(Unavailable.class);
        time.advance(11);
        assertThatThrownBy(()->api.search("南门","110000",null,null,null)).isInstanceOf(Unavailable.class);
        time.advance(1);
        assertThat(api.search("南门仓社区地下停车场","110000",null,null,null)).hasSize(1);
        server.verify();
    }
    @Test void accessDenialOpensCircuitAndNeverEchoesResponse() {
        server.expect(req->{}).andRespond(withStatus(HttpStatus.FORBIDDEN).body("credential"));
        for (int i=0;i<2;i++) assertThatThrownBy(()->client.search("店","110000",null,null,null))
                .isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.ACCESS))
                .hasMessageNotContaining("credential");
        assertThat(meters.get("rigour.tianditu.requests").tag("event","blocked").counter().count()).isEqualTo(1);
        server.verify();
    }
    @Test void validEmptyResultDoesNotTriggerRetries() {
        server.expect(req->{}).andRespond(withSuccess("{\"status\":{\"infocode\":1000},\"count\":\"0\"}",MediaType.APPLICATION_JSON));
        assertThat(client.search("店","110000",null,null,null)).isEmpty();
        server.verify();
    }
}
