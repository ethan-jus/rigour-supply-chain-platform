package com.rigour.integration.application.service;

import com.rigour.integration.application.port.out.AmapPoiClient;
import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.integration.application.port.out.ReverseGeocoder;
import com.rigour.integration.application.port.out.StoreMapBackup;
import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.core.api.ApiErrorDetail;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class StoreLookupService {
    private static final Logger log = LoggerFactory.getLogger(StoreLookupService.class);
    private static final Set<String> RECOVERABLE = Set.of(
            "AMAP_DAILY_LIMIT", "AMAP_BUDGET_LIMIT", "AMAP_RATE_LIMIT", "AMAP_DISABLED", "AMAP_WEB_KEY_MISSING",
            "AMAP_IP_NOT_ALLOWED", "AMAP_10001", "AMAP_10002", "AMAP_10006", "AMAP_10007", "AMAP_10008",
            "AMAP_10009", "AMAP_10010", "AMAP_10012", "AMAP_10013", "AMAP_10016", "AMAP_10017",
            "AMAP_10026", "AMAP_10041", "AMAP_40000", "AMAP_40002", "AMAP_HTTP_401", "AMAP_HTTP_403",
            "AMAP_CONNECTION_FAILED", "AMAP_RESPONSE_INVALID", "AMAP_UNAVAILABLE");
    private final AmapPoiClient primary;
    private final ReverseGeocoder addresses;
    private final StoreMapBackup backup;

    public StoreLookupService(AmapPoiClient primary, ReverseGeocoder addresses, StoreMapBackup backup) {
        this.primary = primary;
        this.addresses = addresses;
        this.backup = backup;
    }

    public List<Poi> search(String keyword, String areaCode, BigDecimal longitude, BigDecimal latitude, Integer radius) {
        boolean around = longitude != null;
        try {
            var page = around ? primary.searchAround(keyword, longitude, latitude, radius, 1, 20)
                    : primary.searchText(keyword, areaCode, 1, 20);
            // 非空但不在区县/半径内、或店名无关的候选，由 CRM 过滤后单独补查一次。
            if (page.items().isEmpty()) return afterMiss(keyword, areaCode, longitude, latitude, radius);
            return page.items().stream().map(p -> new Poi(p.poiId(), p.name(), p.address(), p.publicPhone(),
                    p.typeCode(), p.adcode(), p.longitude(), p.latitude())).toList();
        } catch (AmapPoiException failed) {
            return fallback(around ? "around" : "text", failed.reason(), !keyword.isBlank(),
                    () -> backup.search(keyword, areaCode, longitude, latitude, radius));
        }
    }

    public List<Poi> afterMiss(String keyword, String areaCode, BigDecimal longitude, BigDecimal latitude, Integer radius) {
        if (keyword.isBlank() || !backup.enabled()) return List.of();
        return fallback(longitude == null ? "text" : "around", "AMAP_NO_MATCH", true,
                () -> backup.search(keyword, areaCode, longitude, latitude, radius));
    }

    public IntakeLocation reverse(BigDecimal longitude, BigDecimal latitude, String system) {
        var point = "GCJ02".equals(system) ? addresses.resolveGcj02(longitude, latitude) : addresses.resolve(longitude, latitude);
        if ("RESOLVED".equals(point.status()) && point.amapLongitude() != null && point.amapLatitude() != null)
            return new IntakeLocation(point.status(), point.formattedAddress(), point.adcode(),
                    point.amapLongitude().doubleValue(), point.amapLatitude().doubleValue());
        return fallback("reverse", point.errorCode(), true, () -> backup.reverse(longitude, latitude, system));
    }

    private <T> T fallback(String operation, String reason, boolean allowed, Supplier<T> request) {
        String code = reason != null && reason.matches("AMAP_[A-Z0-9_]{1,40}") ? reason : "AMAP_UNAVAILABLE";
        String message = "地图服务暂不可用，可手动提报";
        var primaryFailure = new ApiErrorDetail("amap", code, message);
        if (!allowed || !backup.enabled() || "reverse".equals(operation)
                && !(RECOVERABLE.contains(code) || code.matches("AMAP_HTTP_5[0-9]{2}")))
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, message, List.of(primaryFailure));
        try {
            var result = request.get();
            log.info("门店地图切换成功 requestId={} endpoint={} primary={} provider=TIANDITU",
                    RequestContext.getRequestId(), operation, code);
            return result;
        } catch (StoreMapBackup.Unavailable failure) {
            log.warn("门店地图均不可用 requestId={} endpoint={} primary={} backup={}",
                    RequestContext.getRequestId(), operation, code, failure.failure);
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, message, List.of(primaryFailure,
                    new ApiErrorDetail("tianditu", "TIANDITU_" + failure.failure, message)));
        }
    }
}
