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
