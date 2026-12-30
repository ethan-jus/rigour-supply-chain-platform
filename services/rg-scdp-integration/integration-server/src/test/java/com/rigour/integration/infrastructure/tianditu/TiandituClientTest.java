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
            assertThat(p.longitude()).isEqualByComparingTo(GpsCoordinates.toGcj02(lng,lat).longitude());
        });
        assertThatThrownBy(()->client.search("国家图书馆","",lng,lat,1000)).isInstanceOfSatisfying(Unavailable.class,e->assertThat(e.failure).isEqualTo(Failure.LIMIT));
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
        assertThat(client.search("国家图书馆","",origin.longitude(),origin.latitude(),3000)).hasSize(1);
        var point=client.reverse(origin.longitude(),origin.latitude(),"GCJ02");
        assertThat(point.adcode()).isEqualTo("110108");
        assertThat(point.amapLongitude()).isEqualTo(origin.longitude().doubleValue());
        assertThat(point.amapLatitude()).isEqualTo(origin.latitude().doubleValue());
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
