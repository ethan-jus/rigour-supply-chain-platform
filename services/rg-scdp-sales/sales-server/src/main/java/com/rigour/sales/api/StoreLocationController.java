package com.rigour.sales.api;

import com.rigour.sales.application.port.out.AmapPoiClient;
import com.rigour.sales.application.port.out.AmapPoiException;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.core.api.*;
import com.rigour.shared.core.exception.*;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
public class StoreLocationController {
    private final AmapPoiClient maps;
    public StoreLocationController(AmapPoiClient maps){this.maps=maps;}
    public record Location(BigDecimal longitude,BigDecimal latitude,String coordinateSystem) {}
    @PostMapping("/api/v1/sales/work/location/normalize")
    public ApiResponse<AmapPoiClient.Coordinates> normalize(@RequestBody Location c){
        var caller=AuthorizationContext.current().orElseThrow(()->new RequestValidationException("缺少登录上下文"));
        // 转换已在销售服务内完成，租户校验不能依赖外发请求的签名逻辑。
        if (!"TENANT".equals(caller.principalScope()) || caller.tenantId() == null || caller.userId() == null)
            throw new BusinessException(ErrorCode.FORBIDDEN, "需要租户销售用户", List.of());
        if(!caller.permissions().contains("sales:location:write")) AuthorizationContext.requirePermission("sales:visit:own:write");
        if(c==null||c.longitude()==null||c.latitude()==null||c.longitude().abs().compareTo(BigDecimal.valueOf(180))>0
                ||c.latitude().abs().compareTo(BigDecimal.valueOf(90))>0)
            throw new RequestValidationException("设备坐标无效");
        if("GCJ02".equals(c.coordinateSystem()))return ApiResponse.success(new AmapPoiClient.Coordinates(c.longitude(),c.latitude(),"GCJ02"));
        if(!"WGS84".equals(c.coordinateSystem()))throw new RequestValidationException("设备坐标系无效");
        try{return ApiResponse.success(maps.convertGps(c.longitude(),c.latitude()));}
        catch(AmapPoiException e){throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE,e.getMessage(),List.of());}
    }
}
