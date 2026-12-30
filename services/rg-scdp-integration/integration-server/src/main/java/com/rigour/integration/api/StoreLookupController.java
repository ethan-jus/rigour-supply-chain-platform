package com.rigour.integration.api;

import com.rigour.integration.application.service.StoreLookupService;
import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.RequestValidationException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.*;

/** 仅 CRM 主动查询候选时调用，旧的高德专用接口语义不变。 */
@RestController
@RequestMapping("/internal/v1/integration/store-lookup")
public class StoreLookupController {
    private final StoreLookupService lookup;
    public StoreLookupController(StoreLookupService lookup) { this.lookup = lookup; }

    @GetMapping("/search")
    public ApiResponse<List<Poi>> search(@RequestParam String keyword, @RequestParam(defaultValue="") String areaCode,
            @RequestParam(required=false) BigDecimal longitude, @RequestParam(required=false) BigDecimal latitude,
            @RequestParam(required=false) Integer radius,
            @RequestParam(defaultValue="false") boolean afterMiss) {
        authorize();
        boolean located = longitude != null || latitude != null;
        if (keyword.length() > 200 || !areaCode.isEmpty() && !areaCode.matches("[0-9]{6}")
                || !located && (areaCode.isEmpty() || keyword.isBlank() || radius != null))
            throw new RequestValidationException("门店名称或地区编码无效");
        if (located) {
            validatePoint(longitude, latitude);
            if (radius == null || radius < 100 || radius > 20000)
                throw new RequestValidationException("搜索半径无效");
        }
        return ApiResponse.success(afterMiss
                ? lookup.afterMiss(keyword.strip(), areaCode, longitude, latitude, radius)
                : lookup.search(keyword.strip(), areaCode, longitude, latitude, radius));
    }

    @GetMapping("/location")
    public ApiResponse<IntakeLocation> location(@RequestParam BigDecimal longitude, @RequestParam BigDecimal latitude,
            @RequestParam String system) {
        authorize();
        validatePoint(longitude, latitude);
        if (!Set.of("WGS84", "GCJ02").contains(system)) throw new RequestValidationException("坐标系无效");
        return ApiResponse.success(lookup.reverse(longitude, latitude, system));
    }

    private static void authorize() {
        var caller = AuthorizationContext.requireCurrent();
        if (!"SERVICE".equals(caller.principalScope()) || caller.tenantId() == null)
            throw new AuthorizationDeniedException("integration:store-lookup:read");
        AuthorizationContext.requirePermission("integration:store-lookup:read");
    }

    private static void validatePoint(BigDecimal lng, BigDecimal lat) {
        if (lng == null || lat == null || lng.abs().compareTo(BigDecimal.valueOf(180)) > 0
                || lat.abs().compareTo(BigDecimal.valueOf(90)) > 0 || lng.signum() == 0 && lat.signum() == 0)
            throw new RequestValidationException("经纬度无效");
    }
}
