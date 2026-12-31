package com.rigour.sales.application.service;

import com.rigour.merchant.api.v1.model.PunchStoreReferences;
import com.rigour.merchant.api.v1.model.PunchStoreReferences.Match;
import com.rigour.merchant.api.v1.model.PunchStoreReferences.Point;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView;
import com.rigour.sales.application.port.out.AmapPoiClient;
import com.rigour.sales.application.port.out.AmapPoiException;
import com.rigour.sales.application.port.out.PunchAddressHistory;
import com.rigour.sales.application.port.out.PunchStoreClient;
import com.rigour.sales.application.service.SalesWorkAttendanceService.AuthorizedPunches;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

/** 仅在读取已授权的打卡地址时执行。与签到写入、到店判断、轨迹和录音完全分开。 */
@Service
public class SalesTrackAddressService {
    private static final Logger log = LoggerFactory.getLogger(SalesTrackAddressService.class);
    private final SalesWorkAttendanceService attendance;
    private final AmapPoiClient maps;
    private final PunchStoreClient stores;
    private final PunchAddressHistory history;

    public SalesTrackAddressService(SalesWorkAttendanceService attendance, AmapPoiClient maps,
                                    PunchStoreClient stores, PunchAddressHistory history) {
        this.attendance = attendance;
        this.maps = maps;
        this.stores = stores;
        this.history = history;
    }

    public record PunchAddress(String key, String address, String status, UUID punchId,
                               String source, Integer distanceMeters) {}
    private record Coordinates(BigDecimal longitude, BigDecimal latitude) {}
    private record Resolution(String address, String source, Integer distance) {}

    public List<PunchAddress> ownPunchAddresses(LocalDate date) {
        return addresses(attendance.ownPunches(date), false);
    }

    public List<PunchAddress> managementPunchAddresses(UUID profile, LocalDate date) {
        return addresses(attendance.managementPunches(profile, date), true);
    }

    private List<PunchAddress> addresses(AuthorizedPunches day, boolean management) {
        var punches = day.punches();
        var nearby = nearbyReferences(punches);
        var result = new ArrayList<PunchAddress>();
        var resolved = new HashMap<Coordinates,Resolution>();
        for (int index = 0; index < punches.size(); index++) {
            var punch = punches.get(index);
            String key = management ? punch.punchId().toString() : "punch-" + index;
            if (!located(punch)) {
                result.add(new PunchAddress(key, "", "NO_LOCATION", punch.punchId(), null, null));
                continue;
            }
            // 参照物依赖当前读者权限、精度和打卡时间。绝不写成历史地址，也不在不同事件间复用。
            var match = nearby.get(punch.punchId());
            Resolution address;
            if (match != null) {
                String meters = match.distanceMeters() == 0 ? "不足 1 米" : "约 " + match.distanceMeters() + " 米";
                String caption = match.storeName() + "附近，距门店" + meters + "（门店地址 " + match.storeAddress() + "）";
                address = new Resolution(caption, "STORE_NEARBY", match.distanceMeters());
            } else {
                var point = new Coordinates(punch.longitude().stripTrailingZeros(), punch.latitude().stripTrailingZeros());
                address = resolved.computeIfAbsent(point, ignored -> resolve(day,punch));
            }
            result.add(new PunchAddress(key, address.address(), address.address().isEmpty() ? "UNAVAILABLE" : "RESOLVED",
                    punch.punchId(), address.source(), address.distance()));
        }
        return List.copyOf(result);
    }

    private static boolean located(TrackPunchView punch) {
        return punch.longitude() != null && punch.latitude() != null
                && punch.longitude().abs().compareTo(BigDecimal.valueOf(180)) <= 0
                && punch.latitude().abs().compareTo(BigDecimal.valueOf(90)) <= 0
                && (punch.longitude().signum() != 0 || punch.latitude().signum() != 0);
    }

    private Map<UUID,Match> nearbyReferences(List<TrackPunchView> punches) {
        var result = new HashMap<UUID,Match>();
        var points = punches.stream().filter(SalesTrackAddressService::located)
                .map(p -> new Point(p.punchId(),p.longitude(),p.latitude(),p.accuracyMeters(),p.serverReceivedAt()))
                .filter(Point::eligible).toList();
        int size = PunchStoreReferences.MAX_BATCH;
        for (int i = 0; i < points.size(); i += size) {
            var batch = points.subList(i,Math.min(i+size,points.size()));
            try {
                for (var m : stores.lookup(batch)) {
                    if (m != null && m.storeName() != null && !m.storeName().isBlank()
                            && m.storeAddress() != null && !m.storeAddress().isBlank()
                            && m.distanceMeters() >= 0 && m.distanceMeters() <= PunchStoreReferences.RADIUS_METERS
                            && batch.stream().anyMatch(p -> p.punchId().equals(m.punchId()))) result.put(m.punchId(),m);
                }
            } catch (RestClientException | IllegalStateException unavailable) {
                // 服务发现无可用实例时，负载均衡器可在请求发出前直接抛出 IllegalStateException。
                log.warn("门店参照暂不可用，继续解析实际打卡点，原因 {}",unavailable.getClass().getSimpleName());
                break;
            }
        }
        return result;
    }

    private Resolution resolve(AuthorizedPunches day, TrackPunchView punch) {
        boolean canRemember = punch.punchId() != null && punch.serverReceivedAt() != null;
        if (canRemember) {
            try {
                var prior = history.previous(day.tenant(),day.profile(),punch).filter(s -> !s.isBlank());
                if (prior.isPresent()) return new Resolution(prior.get(),"HISTORY",null);
            } catch (DataAccessException unavailable) {
                log.warn("打卡地址历史暂不可读，原因 {}",unavailable.getClass().getSimpleName());
                canRemember = false;
            }
        }
        try {
            var address = maps.reverseGcj02(punch.longitude(),punch.latitude());
            if (address != null && "RESOLVED".equals(address.status())
                    && address.formattedAddress() != null && !address.formattedAddress().isBlank()) {
                // 老版 Integration 的此接口仅返回高德，不带 provider。其他来源不继承高德留存开关。
                String provider = address.provider() == null ? "AMAP" : address.provider();
                if (!"AMAP".equals(provider) && !"TIANDITU".equals(provider)) return new Resolution("",null,null);
                if (canRemember && "AMAP".equals(provider)) {
                    try {
                        history.remember(day.tenant(),day.profile(),punch,address.formattedAddress());
                    } catch (DataAccessException unavailable) {
                        log.warn("打卡地址历史暂不可写，原因 {}",unavailable.getClass().getSimpleName());
                    }
                }
                return new Resolution(address.formattedAddress(),provider,null);
            }
        } catch (AmapPoiException | IllegalStateException unavailable) {
            // 上游失败不写历史，客户端仍可查看设备坐标和原始精度。
        }
        return new Resolution("",null,null);
    }
}
