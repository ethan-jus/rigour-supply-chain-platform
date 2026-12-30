package com.rigour.integration.infrastructure.amap;
import com.rigour.integration.application.port.out.ReverseGeocoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.rigour.integration.infrastructure.config.AmapProperties;
import com.rigour.shared.context.TenantContext;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class AmapReverseGeocoderTest {

    @BeforeEach void tenant() { TenantContext.setTenantId("tenant-a"); }
    @AfterEach void clear() { TenantContext.clear(); }

    @Test
    void convertsGpsLocallyAndCallsOnlyReverseGeocode() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        Wgs84Gcj02Converter converter = mock(Wgs84Gcj02Converter.class);
        when(converter.convert(new BigDecimal("116.4251234"), new BigDecimal("39.8867886")))
                .thenReturn(new Wgs84Gcj02Converter.Coordinates(
                        new BigDecimal("116.431200"), new BigDecimal("39.888300")));
        AmapReverseGeocoder geocoder = new AmapReverseGeocoder(
                builder.build(), properties("test-amap-key"), JsonMapper.builder().build(), converter);
        server.expect(requestTo(containsString("/geocode/regeo")))
                .andExpect(queryParam("location", "116.431200,39.888300"))
                .andExpect(queryParam("extensions", "all"))
                .andExpect(queryParam("roadlevel", "0"))
                .andRespond(withSuccess("""
                        {"status":"1","info":"OK","infocode":"10000","regeocode":{
                          "formatted_address":"北京市东城区夕照寺街16号",
                          "addressComponent":{"province":"北京市","city":[],"district":"东城区",
                            "township":"龙潭街道","adcode":"110101"},
                          "roadinters":[{"distance":"60.4","direction":"东南",
                            "first_name":"龙潭路","second_name":"夕照寺街"}],
                          "pois":[]
                        }}
                        """, MediaType.APPLICATION_JSON));

        ReverseGeocoder.GeocodeResult result = geocoder.resolve(
                new BigDecimal("116.4251234"), new BigDecimal("39.8867886"));

        assertThat(result.status()).isEqualTo("RESOLVED");
        assertThat(result.address()).isEqualTo(
                "北京市东城区夕照寺街16号；东城区龙潭路与夕照寺街交叉口东南60米");
        assertThat(result.formattedAddress()).isEqualTo("北京市东城区夕照寺街16号");
        assertThat(result.adcode()).isEqualTo("110101");
        assertThat(result.city()).isNull();
        assertThat(result.district()).isEqualTo("东城区");
        assertThat(result.amapLongitude()).isEqualByComparingTo("116.431200");
        assertThat(geocoder.resolveGcj02(new BigDecimal("116.4312"),new BigDecimal("39.8883000"))).isEqualTo(result);
        verify(converter).convert(new BigDecimal("116.4251234"), new BigDecimal("39.8867886"));
        server.verify();
    }

    @Test void exactAddressCacheSeparatesTenantsAndAdjacentPointsAndBypassesMissingTenant() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var geocoder = new AmapReverseGeocoder(builder.build(), properties("test-key"), JsonMapper.builder().build());
        var lng = new BigDecimal("116.431200");
        var lat = new BigDecimal("39.888300");
        for (String address : java.util.List.of("原点", "相邻点", "其他租户", "无租户一次", "无租户二次")) {
            server.expect(requestTo(containsString("/geocode/regeo")))
                    .andRespond(withSuccess("""
                            {"status":"1","regeocode":{"formatted_address":"%s"}}
                            """.formatted(address), MediaType.APPLICATION_JSON));
        }
        assertThat(geocoder.resolveGcj02(lng, lat).address()).isEqualTo("原点");
        assertThat(geocoder.resolveGcj02(new BigDecimal("116.431201"), lat).address()).isEqualTo("相邻点");
        TenantContext.setTenantId("tenant-b");
        assertThat(geocoder.resolveGcj02(lng, lat).address()).isEqualTo("其他租户");
        TenantContext.setTenantId("tenant-a");
        assertThat(geocoder.resolveGcj02(lng, lat).address()).isEqualTo("原点");
        TenantContext.clear();
        assertThat(geocoder.resolveGcj02(lng, lat).address()).isEqualTo("无租户一次");
        assertThat(geocoder.resolveGcj02(lng, lat).address()).isEqualTo("无租户二次");
        server.verify();
    }

    @Test
    void doesNotCallAmapWhenWebServiceKeyIsMissing() {
        Wgs84Gcj02Converter converter = mock(Wgs84Gcj02Converter.class);
        AmapReverseGeocoder geocoder = new AmapReverseGeocoder(
                RestClient.builder().build(), properties(""), JsonMapper.builder().build(), converter);

        ReverseGeocoder.GeocodeResult result = geocoder.resolve(
                new BigDecimal("116.4"), new BigDecimal("39.9"));

        assertThat(result.status()).isEqualTo("KEY_MISSING");
        assertThat(result.errorCode()).isEqualTo("AMAP_WEB_KEY_MISSING");
        verifyNoInteractions(converter);
    }

    @Test
    void degradesWithoutBlockingWhenAmapReturnsBusinessError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        Wgs84Gcj02Converter converter = mock(Wgs84Gcj02Converter.class);
        when(converter.convert(new BigDecimal("116.4"), new BigDecimal("39.9")))
                .thenReturn(new Wgs84Gcj02Converter.Coordinates(
                        new BigDecimal("116.406000"), new BigDecimal("39.901000")));
        AmapReverseGeocoder geocoder = new AmapReverseGeocoder(
                builder.build(), properties("test-amap-key"), JsonMapper.builder().build(), converter);
        server.expect(requestTo(containsString("/geocode/regeo")))
                .andRespond(withSuccess("""
                        {"status":"0","info":"INVALID_USER_KEY","infocode":"10001"}
                        """, MediaType.APPLICATION_JSON));

        ReverseGeocoder.GeocodeResult result = geocoder.resolve(
                new BigDecimal("116.4"), new BigDecimal("39.9"));

        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.errorCode()).isEqualTo("AMAP_10001");
        assertThat(geocoder.resolveGcj02(new BigDecimal("116.406"), new BigDecimal("39.901"))).isEqualTo(result);
        server.verify();
    }

    @Test
    void gcj02PunchCoordinatesAreNotConvertedAgainAndCacheKeepsCoordinateSystemsSeparate() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        Wgs84Gcj02Converter converter = mock(Wgs84Gcj02Converter.class);
        var longitude = new BigDecimal("116.431200");
        var latitude = new BigDecimal("39.888300");
        when(converter.convert(longitude, latitude)).thenReturn(new Wgs84Gcj02Converter.Coordinates(new BigDecimal("116.437"), new BigDecimal("39.890")));
        AmapReverseGeocoder geocoder = new AmapReverseGeocoder(builder.build(), properties("test-key"), JsonMapper.builder().build(), converter);
        String response = """
                {"status":"1","regeocode":{"formatted_address":"北京市东城区夕照寺街16号","addressComponent":{}}}
                """;
        server.expect(requestTo(containsString("/geocode/regeo"))).andExpect(queryParam("location", "116.431200,39.888300")).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/geocode/regeo"))).andExpect(queryParam("location", "116.437,39.890")).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        assertThat(geocoder.resolveGcj02(longitude, latitude).status()).isEqualTo("RESOLVED");
        assertThat(geocoder.resolveGcj02(longitude, latitude).formattedAddress()).isEqualTo("北京市东城区夕照寺街16号");
        verifyNoInteractions(converter);
        geocoder.resolve(longitude, latitude);
        verify(converter).convert(longitude, latitude);
        server.verify();
    }

    private static AmapProperties properties(String key) {
        AmapProperties properties = new AmapProperties();
        properties.setWebKey(key);
        properties.setProviderResultCacheEnabled(true);
        properties.setQps(java.util.Map.of("around", 100, "text", 100, "detail", 100, "reverse", 100));
        properties.setConnectTimeout(Duration.ofSeconds(1));
        properties.setReadTimeout(Duration.ofSeconds(1));
        return properties;
    }
}
