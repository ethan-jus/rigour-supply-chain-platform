package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.NearbyModels;

import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import java.util.List;

public interface StorePoiClient {
    NearbyModels.Coordinates convertGps(String tenant, double longitude, double latitude);
    List<Poi> search(String tenant, String keyword, String areaCode);
    // 仅供支持区分地图来源的提报端调用，由 CRM 核验权限并签发入库凭证。
    List<Poi> discover(String tenant, String keyword, String areaCode, Double longitude, Double latitude, Integer radiusMeters);
    List<Poi> afterMiss(String tenant, String keyword, String areaCode, Double longitude, Double latitude, Integer radiusMeters);
    com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation discoverLocation(
            String tenant, double longitude, double latitude, String system);
    default List<Poi> around(String tenant, String keyword, double longitude, double latitude, int radiusMeters) {
        return around(tenant,keyword,longitude,latitude,radiusMeters,1);
    }
    record PoiPage(List<Poi> items, long total) {}
    PoiPage searchPage(String tenant, String keyword, String areaCode, int page);
    List<Poi> around(String tenant, String keyword, double longitude, double latitude, int radiusMeters,int page);
    com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation resolve(String tenant, double longitude, double latitude, String system);
    Poi detail(String tenant, String poiId);
}
