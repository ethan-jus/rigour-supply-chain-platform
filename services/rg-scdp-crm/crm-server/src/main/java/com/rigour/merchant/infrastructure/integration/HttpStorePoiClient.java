package com.rigour.merchant.infrastructure.integration;

import com.rigour.merchant.api.v1.model.NearbyModels;

import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.merchant.application.port.out.StorePoiClient;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.*;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.math.GpsCoordinates;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.util.UriComponentsBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Integration owns provider credentials; CRM owns store admission and matching. */
@Component
public class HttpStorePoiClient implements StorePoiClient {
    private static final Logger log=LoggerFactory.getLogger(HttpStorePoiClient.class);
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final String base;
    public HttpStorePoiClient(RestClient.Builder builder, TrustedContextSigner signer,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String base) {
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));factory.setReadTimeout(Duration.ofSeconds(8));
        this.client=builder.requestFactory(factory).build();this.signer=signer;this.base=base.replaceAll("/+$","");
    }
    public List<Poi> search(String tenant,String keyword,String areaCode) {
        URI uri=UriComponentsBuilder.fromUriString(base).path("/internal/v1/integration/store-pois")
                .queryParam("keyword",keyword).queryParam("areaCode",areaCode).build().encode().toUri();
        return get(tenant,uri,new ParameterizedTypeReference<ApiResponse<List<Poi>>>(){});
    }
    @Override
    public NearbyModels.Coordinates convertGps(String tenant, double longitude, double latitude) {
        var point = GpsCoordinates.toGcj02(BigDecimal.valueOf(longitude), BigDecimal.valueOf(latitude));
        return new NearbyModels.Coordinates(point.longitude().doubleValue(), point.latitude().doubleValue(), "GCJ02");
    }
    private record ProviderPoi(String poiId,String name,String address,String publicPhone,String typeCode,String adcode,java.math.BigDecimal longitude,java.math.BigDecimal latitude) {}
    private record ProviderPage(List<ProviderPoi> items, long total) {}
    public PoiPage searchPage(String tenant,String keyword,String areaCode,int page) {
        URI uri=UriComponentsBuilder.fromUriString(base).path("/internal/v1/integration/amap/pois")
                .queryParam("keyword",keyword).queryParam("city",areaCode)
                .queryParam("page",page).queryParam("size",20).build().encode().toUri();
        return poiPage(tenant,uri);
    }
    public List<Poi> around(String tenant,String keyword,double longitude,double latitude,int radiusMeters,int page) {
        URI uri=UriComponentsBuilder.fromUriString(base).path("/internal/v1/integration/amap/pois/around")
                .queryParam("keyword",keyword).queryParam("longitude",longitude).queryParam("latitude",latitude)
                .queryParam("radius",radiusMeters).queryParam("page",page).queryParam("size",20).build().encode().toUri();
        return poiPage(tenant,uri).items();
    }
    private PoiPage poiPage(String tenant,URI uri) {
        var result=get(tenant,uri,new ParameterizedTypeReference<ApiResponse<ProviderPage>>(){});
        return new PoiPage(result.items().stream().map(p->new Poi(p.poiId(),p.name(),p.address(),p.publicPhone(),p.typeCode(),p.adcode(),p.longitude(),p.latitude())).toList(), result.total());
    }
    private record ProviderLocation(String status, String formattedAddress, String adcode, Double amapLongitude,
                                    Double amapLatitude, String errorCode) {}
    public IntakeLocation resolve(String tenant,double longitude,double latitude,String system) {
        URI uri=UriComponentsBuilder.fromUriString(base).path("/internal/v1/integration/amap/reverse-geocode"+("GCJ02".equals(system)?"/gcj02":""))
                .queryParam("longitude",longitude).queryParam("latitude",latitude).build().encode().toUri();
        var point=get(tenant,uri,new ParameterizedTypeReference<ApiResponse<ProviderLocation>>(){});
        if ("FAILED".equals(point.status())) checkAvailability(point.errorCode());
        return new IntakeLocation(point.status(),point.formattedAddress(),point.adcode(),point.amapLongitude(),point.amapLatitude());
    }
    // Keep server credentials and arbitrary upstream diagnostic messages out of client responses.
    private static void checkAvailability(String reason) {
        String message = switch (reason == null ? "" : reason) {
            case "AMAP_DAILY_LIMIT" -> "地图查询今日额度已用完，请使用公司名录或手动提报";
            case "AMAP_RATE_LIMIT" -> "地图查询过于频繁，请稍后重试";
            case "AMAP_IP_NOT_ALLOWED" -> "高德拒绝当前服务器 IP（10005），请将集成服务出口公网 IP 加入 Web 服务 Key 的 IP 白名单";
            default -> null;
        };
        if (message != null) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE,message,
                List.of(new ApiErrorDetail("amap",reason,message)));
    }
    public Poi detail(String tenant,String id) {
        return get(tenant,URI.create(base+"/internal/v1/integration/store-pois/"+id),new ParameterizedTypeReference<ApiResponse<Poi>>(){});
    }
    private <T>T get(String tenant,URI uri,ParameterizedTypeReference<ApiResponse<T>> type) {
        try {
            var result=client.get().uri(uri).headers(h->OutboundContextHeaders.service(signer,"GET",uri,
                    "rigour-merchant-crm-service",tenant,"integration:amap:read").forEach(h::set))
                    .retrieve().body(type);
            if(result!=null&&"OK".equals(result.code())&&result.data()!=null)return result.data();
        } catch(RestClientResponseException error) {
            log.warn("门店 POI 服务调用失败 status={}",error.getStatusCode().value());
            ApiResponse<Void> failure=null;
            try {failure=error.getResponseBodyAs(new ParameterizedTypeReference<ApiResponse<Void>>(){});}
            catch(RuntimeException ignored) { /* Never expose arbitrary upstream error bodies. */ }
            if (failure!=null && failure.details()!=null) {
                for (var d:failure.details()) if (d!=null && "amap".equals(d.field())) checkAvailability(d.reason());
            }
        } catch(RestClientException | IllegalStateException error) {
            log.warn("门店 POI 服务连接失败 reason={}",error.getClass().getSimpleName());
        }
        throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE,"高德门店查询暂不可用，请检查集成服务及 Web 服务 Key 配置，或稍后重试",List.of());
    }
}
