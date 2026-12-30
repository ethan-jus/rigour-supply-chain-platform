package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;

/** 只适配旧工作台的传输格式。准入、权限、查重和来源核验仍走正式地图接口。 */
final class LegacyStoreIntake {
    // 高德真实 ID 只允许字母数字，保留前缀不会与历史 ID 冲突。
    private static final String PREFIX = "map:v1:";
    private LegacyStoreIntake() {}

    static ResponseEntity<ApiResponse<IntakeResult>> discover(StorePoolService service, IntakeQuery query) {
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        try {
            var result = service.discover(query, true, true);
            var rows = result.items().stream().map(LegacyStoreIntake::candidate).toList();
            return response.body(ApiResponse.success(new IntakeResult(rows, result.coordinateSystem())));
        } catch (BusinessException error) {
            // 旧端遇到 503 会锁住手动新增。仅降级明确的地图故障，权限、数据库和签发错误仍正常上报。
            if (error.getErrorCode() != ErrorCode.SERVICE_UNAVAILABLE || error.getDetails().isEmpty()
                    || !error.getDetails().stream().allMatch(d -> "amap".equals(d.field()) || "tianditu".equals(d.field()))) {
                throw error;
            }
            return response.header("X-Store-Map-Status", "unavailable")
                    .body(ApiResponse.success(new IntakeResult(List.of(), "GCJ02")));
        }
    }

    private static IntakeCandidate candidate(IntakeCandidate row) {
        var poi = row.poi();
        // 旧端点击加入公海时只会原样回传 poi.id。仅 NEW 能携带签发后的准入回执。
        String id;
        if ("NEW".equals(row.state()) && poi.ticket() != null && !poi.ticket().isBlank()) {
            id = PREFIX + poi.ticket();
        } else if ("TIANDITU".equals(poi.provider())) {
            id = PREFIX + "ref:" + poi.id();
        } else {
            return row;
        }
        var wire = new Poi(id, poi.name(), poi.address(), poi.publicPhone(), poi.typeCode(), poi.areaCode(),
                poi.longitude(), poi.latitude(), poi.provider());
        return new IntakeCandidate(wire, row.state(), row.storeId(), row.distanceMeters(), row.ownership(), row.creationSource());
    }

    static MapAdmission admission(AmapAdmission cmd) {
        if (!"AMAP".equals(cmd.provider()) || cmd.poiId() == null || !cmd.poiId().startsWith(PREFIX)) return null;
        return new MapAdmission(cmd.requestId(), cmd.poiId().substring(PREFIX.length()));
    }

    // 旧端也把手工编辑的候选 ID 放进 amapPoiId。编辑后的内容只能人工审核，不能当作已核验 POI。
    static LeadCommand manual(LeadCommand c) {
        if (c == null || c.locationPending() || c.amapPoiId() == null || !c.amapPoiId().startsWith(PREFIX)) return c;
        return new LeadCommand(c.requestId(), c.name(), c.address(), c.areaCode(), c.longitude(), c.latitude(),
                c.publicPhone(), c.storeTypeCode(), c.coordinateSystem(), null);
    }

    static Resubmit manual(Resubmit c) {
        if (c == null) return null;
        var proposal = manual(c.proposal());
        return proposal == c.proposal() ? c : new Resubmit(c.revision(), proposal);
    }
}
