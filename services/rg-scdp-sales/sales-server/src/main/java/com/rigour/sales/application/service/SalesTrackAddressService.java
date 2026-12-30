package com.rigour.sales.application.service;

import com.rigour.sales.application.port.out.AmapPoiClient;
import com.rigour.sales.application.port.out.AmapPoiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Addresses are resolved separately so provider latency never blocks the route itself. */
@Service
public class SalesTrackAddressService {
    private final SalesWorkAttendanceService attendance;
    private final AmapPoiClient maps;
    public SalesTrackAddressService(SalesWorkAttendanceService attendance, AmapPoiClient maps) {
        this.attendance = attendance;
        this.maps = maps;
    }
    private record Point(BigDecimal longitude, BigDecimal latitude) {}
    public record PunchAddress(String key, String address, String status) {}
    public List<PunchAddress> ownPunchAddresses(LocalDate date) {
        // Reuse the exact tenant, employee and sensitive-track permission boundary.
        return addresses(attendance.track(date).punches(), false);
    }
    public List<PunchAddress> managementPunchAddresses(java.util.UUID profile, LocalDate date) {
        return addresses(attendance.managementPunches(profile, date), true);
    }
    private List<PunchAddress> addresses(List<com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView> punches, boolean management) {
        var result = new ArrayList<PunchAddress>();
        var resolved = new java.util.HashMap<Point, String>();
        for (int index = 0; index < punches.size(); index++) {
            var punch = punches.get(index);
            String key = management ? punch.punchId().toString() : "punch-" + index;
            if (punch.longitude() == null || punch.latitude() == null) {
                result.add(new PunchAddress(key, "", "NO_LOCATION"));
                continue;
            }
            // 只合并同一次授权读取中的相同位置，避免不同精度表示或上游失败造成重复请求。
            var point = new Point(punch.longitude().stripTrailingZeros(), punch.latitude().stripTrailingZeros());
            String address = resolved.computeIfAbsent(point, ignored -> addressAt(punch.longitude(), punch.latitude()));
            result.add(new PunchAddress(key, address, address.isEmpty() ? "UNAVAILABLE" : "RESOLVED"));
        }
        return List.copyOf(result);
    }

    private String addressAt(BigDecimal longitude, BigDecimal latitude) {
        try {
            var address = maps.reverseGcj02(longitude, latitude);
            if (address != null && "RESOLVED".equals(address.status())
                    && address.formattedAddress() != null && !address.formattedAddress().isBlank()) {
                return address.formattedAddress();
            }
        } catch (AmapPoiException unavailable) {
            // 地址暂不可用时仍展示原始打卡点。
        }
        return "";
    }
}
