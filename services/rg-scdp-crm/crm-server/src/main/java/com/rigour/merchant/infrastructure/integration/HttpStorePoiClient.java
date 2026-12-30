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
    private final RestClient lookup;
    private static final String LOOKUP = "/internal/v1/integration/store-lookup/";
    private final TrustedContextSigner signer;
    private final String base;
    public HttpStorePoiClient(RestClient.Builder builder, TrustedContextSigner signer,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String base) {
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));factory.setReadTimeout(Duration.ofSeconds(8));
        this.client=builder.clone().requestFactory(factory).build();this.signer=signer;this.base=base.replaceAll("/+$","");
        var dual = new SimpleClientHttpRequestFactory();
        dual.setConnectTimeout(Duration.ofSeconds(2));
        dual.setReadTimeout(Duration.ofSeconds(14));
        this.lookup = builder.clone().requestFactory(dual).build();
    }
    @Override public List<Poi> discover(String tenant, String keyword, String areaCode,
                                        Double longitude, Double latitude, Integer radiusMeters) {
        return discover(tenant,keyword,areaCode,longitude,latitude,radiusMeters,false);
    }
    @Override public List<Poi> afterMiss(String tenant, String keyword, String areaCode,
                                         Double longitude, Double latitude, Integer radiusMeters) {
        return discover(tenant,keyword,areaCode,longitude,latitude,radiusMeters,true);
    }
    private List<Poi> discover(String tenant,String keyword,String areaCode,Double longitude,Double latitude,
                               Integer radiusMeters,boolean afterMiss) {
        var uri = UriComponentsBuilder.fromUriString(base).path(LOOKUP + "search")
                .queryParam("keyword","{term}").queryParam("areaCode",areaCode);
        if (afterMiss) uri.queryParam("afterMiss",true);
        if (longitude != null) uri.queryParam("longitude",longitude).queryParam("latitude",latitude).queryParam("radius",radiusMeters);
        return get(tenant,uri.encode().buildAndExpand(keyword).toUri(),new ParameterizedTypeReference<ApiResponse<List<Poi>>>(){});
    }
    @Override public IntakeLocation discoverLocation(String tenant, double longitude, double latitude, String system) {
        var uri = UriComponentsBuilder.fromUriString(base).path(LOOKUP + "location")
                .queryParam("longitude",longitude).queryParam("latitude",latitude).queryParam("system",system).build().encode().toUri();
        return get(tenant,uri,new ParameterizedTypeReference<ApiResponse<IntakeLocation>>(){});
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
        if (result.items() == null || result.items().stream().anyMatch(java.util.Objects::isNull))
            throw unavailable("AMAP_RESPONSE_INVALID");
        return new PoiPage(result.items().stream().map(p->new Poi(p.poiId(),p.name(),p.address(),p.publicPhone(),p.typeCode(),p.adcode(),p.longitude(),p.latitude())).toList(), result.total());
    }
    private record ProviderLocation(String status, String formattedAddress, String adcode, Double amapLongitude,
                                    Double amapLatitude, String errorCode) {}
    public IntakeLocation resolve(String tenant,double longitude,double latitude,String system) {
        URI uri=UriComponentsBuilder.fromUriString(base).path("/internal/v1/integration/amap/reverse-geocode"+("GCJ02".equals(system)?"/gcj02":""))
                .queryParam("longitude",longitude).queryParam("latitude",latitude).build().encode().toUri();
        var point=get(tenant,uri,new ParameterizedTypeReference<ApiResponse<ProviderLocation>>(){});
        if (!"RESOLVED".equals(point.status())) throw unavailable(point.errorCode());
        return new IntakeLocation(point.status(),point.formattedAddress(),point.adcode(),point.amapLongitude(),point.amapLatitude());
    }
    // Keep server credentials and arbitrary upstream diagnostic messages out of client responses.
    private static BusinessException unavailable(String upstream) {
        return unavailable(upstream,null);
    }
    private static BusinessException unavailable(String upstream, String backup) {
        String reason = switch (upstream == null ? "" : upstream) {
            case "AMAP_NO_MATCH", "AMAP_DAILY_LIMIT", "AMAP_RATE_LIMIT", "AMAP_BUDGET_LIMIT", "AMAP_IP_NOT_ALLOWED",
                    "AMAP_WEB_KEY_MISSING", "AMAP_DISABLED", "AMAP_RESPONSE_INVALID", "AMAP_CONNECTION_FAILED",
                    "AMAP_ADDRESS_EMPTY", "AMAP_INTEGRATION_UNAVAILABLE" -> upstream;
            case "AMAP_10026" -> "AMAP_ACCOUNT_BLOCKED";
            case "AMAP_40000" -> "AMAP_BALANCE_EXHAUSTED";
            case "AMAP_10041", "AMAP_40002" -> "AMAP_SERVICE_EXPIRED";
            case "AMAP_10001", "AMAP_10002", "AMAP_10006", "AMAP_10007", "AMAP_10008", "AMAP_10009",
                 "AMAP_10010", "AMAP_10012", "AMAP_10013", "AMAP_HTTP_401", "AMAP_HTTP_403" -> "AMAP_ACCESS_DENIED";
            default -> "AMAP_UNAVAILABLE";
        };
        String message = switch (reason) {
            case "AMAP_NO_MATCH" -> "高德未找到匹配门店";
            case "AMAP_DAILY_LIMIT" -> "地图查询受限，可查公司门店或手动提报";
            case "AMAP_BUDGET_LIMIT" -> "地图查询已达系统预算，可手动提报";
            case "AMAP_RATE_LIMIT" -> "地图查询繁忙，可稍后重试或手动提报";
            case "AMAP_IP_NOT_ALLOWED" -> "地图服务访问受限（10005），可手动提报";
            case "AMAP_ACCESS_DENIED", "AMAP_ACCOUNT_BLOCKED", "AMAP_SERVICE_EXPIRED", "AMAP_BALANCE_EXHAUSTED",
                    "AMAP_WEB_KEY_MISSING", "AMAP_DISABLED" -> "地图查询已暂停，可查公司门店或手动提报";
            default -> "地图暂不可用，可查公司门店或手动提报";
        };
        if (backup != null) {
            String code = switch (backup) {
                case "TIANDITU_LIMIT","TIANDITU_ACCESS","TIANDITU_INVALID_RESPONSE","TIANDITU_CONNECTION" -> backup;
                default -> "TIANDITU_UNAVAILABLE";
            };
            String hint = "AMAP_NO_MATCH".equals(reason) ? "高德未找到匹配门店，天地图暂不可用，可手动提报"
                    : "两家地图均暂不可用，可查公司门店或手动提报";
            log.warn("门店地图不可用 requestId={} reason={} backup={}", RequestContext.getRequestId(), reason, code);
            return new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, hint, List.of(
                    new ApiErrorDetail("amap", reason, message), new ApiErrorDetail("tianditu",code,hint)));
        }
        log.warn("门店地图不可用 requestId={} reason={}", RequestContext.getRequestId(), reason);
        return new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, message,
                List.of(new ApiErrorDetail("amap", reason, message)));
    }
    public Poi detail(String tenant,String id) {
        return get(tenant,URI.create(base+"/internal/v1/integration/store-pois/"+id),new ParameterizedTypeReference<ApiResponse<Poi>>(){});
    }
    private <T>T get(String tenant,URI uri,ParameterizedTypeReference<ApiResponse<T>> type) {
        try {
            boolean dual=uri.getPath().startsWith(URI.create(base + LOOKUP).getPath());
            var result=(dual?lookup:client).get().uri(uri).headers(h->OutboundContextHeaders.service(signer,"GET",uri,
                    "rigour-merchant-crm-service",tenant,dual?"integration:store-lookup:read":"integration:amap:read").forEach(h::set))
                    .retrieve().body(type);
            if(result!=null&&"OK".equals(result.code())&&result.data()!=null)return result.data();
        } catch(RestClientResponseException error) {
            log.warn("门店地图集成调用失败 requestId={} status={}", RequestContext.getRequestId(), error.getStatusCode().value());
            ApiResponse<Void> failure=null;
            try {failure=error.getResponseBodyAs(new ParameterizedTypeReference<ApiResponse<Void>>(){});}
            catch(RuntimeException ignored) { /* Never expose arbitrary upstream error bodies. */ }
            if (failure!=null && failure.details()!=null) {
                String primary=null, backup=null;
                for (var d:failure.details()) {
                    if (d!=null && "amap".equals(d.field())) primary=d.reason();
                    if (d!=null && "tianditu".equals(d.field())) backup=d.reason();
                }
                if (primary!=null) throw unavailable(primary,backup);
            }
        } catch(RestClientException | IllegalStateException error) {
            log.warn("门店 POI 服务连接失败 reason={}",error.getClass().getSimpleName());
        }
        throw unavailable("AMAP_INTEGRATION_UNAVAILABLE");
    }
}
