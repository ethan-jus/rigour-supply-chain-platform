package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.PunchStoreReferences.*;

import com.rigour.merchant.application.port.out.StorePoolStore;
import com.rigour.merchant.application.port.out.StorePoolStore.AddressCandidate;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.math.GpsCoordinates;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class StorePunchReferenceService {
    private final StorePoolService pools;
    private final StorePoolStore stores;

    public StorePunchReferenceService(StorePoolService pools, StorePoolStore stores) {
        this.pools = pools;
        this.stores = stores;
    }

    public List<Match> lookup(List<Point> points) {
        var caller = AuthorizationContext.requireCurrent();
        var permissions = caller.permissions();
        if (!"TENANT".equals(caller.principalScope()) || !(permissions.contains("sales:track:own:read")
                || permissions.contains("sales:location:sensitive:read"))) throw new AuthorizationDeniedException("track");
        if (points == null || points.isEmpty() || points.size() > MAX_BATCH
                || points.stream().anyMatch(p -> p == null || !p.eligible())) {
            throw new RequestValidationException("打卡参照点无效");
        }
        // 用实际读者的权限逐视图求并集，不借用被查看员工或服务账号的权限。
        var scopes = new LinkedHashMap<String,StoreScope>();
        for (String view : List.of("PUBLIC", "MINE", "TEAM", "ALL")) {
            String action = StorePoolService.action(view);
            if (!permissions.contains(action)) continue;
            var scope = pools.scope(action);
            if (!caller.tenantId().toString().equals(scope.access().tenantId())
                    || !caller.userId().toString().equals(scope.access().userId())
                    || !action.equals(scope.access().action())) throw new AuthorizationDeniedException("store-user");
            if ("TEAM".equals(view) && !scope.access().permissions().contains("crm:pool:private-read")) continue;
            scopes.put(view, scope);
        }
        if (scopes.isEmpty()) return List.of();
        var result = new ArrayList<Match>();
        for (var point : points) {
            var match = nearest(point, stores.punchCandidates(scopes, point));
            if (match != null) result.add(match);
        }
        return List.copyOf(result);
    }

    static Match nearest(Point p, List<AddressCandidate> candidates) {
        if (!p.eligible()) return null;
        double first = Double.POSITIVE_INFINITY, second = Double.POSITIVE_INFINITY;
        AddressCandidate nearest = null;
        for (var c : candidates) {
            double longitude = c.longitude().doubleValue(), latitude = c.latitude().doubleValue();
            if ("WGS84".equals(c.system())) {
                var gcj = GpsCoordinates.toGcj02(c.longitude(), c.latitude());
                longitude = gcj.longitude().doubleValue();
                latitude = gcj.latitude().doubleValue();
            } else if (!"GCJ02".equals(c.system())) continue;
            double distance = StorePoolService.distance(p.longitude().doubleValue(),p.latitude().doubleValue(),longitude,latitude);
            if (distance < first) {
                second = first;
                first = distance;
                nearest = c;
            } else if (distance < second) second = distance;
        }
        if (nearest == null || first > RADIUS_METERS || second-first <= Math.max(10, p.accuracyMeters().doubleValue()))
            return null;
        return new Match(p.punchId(),nearest.name().strip(),nearest.address().strip(),(int)Math.round(first));
    }
}
