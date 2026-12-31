package com.rigour.integration.infrastructure.tianditu;

import com.rigour.integration.application.port.out.StoreMapBackup;
import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import com.rigour.shared.context.RequestContext;
import com.rigour.shared.context.TenantContext;
import com.rigour.shared.core.math.GpsCoordinates;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 仅在已授权的销售找店请求中使用。凭据限固定 HTTPS 主机，不跟随重定向。 */
@Component
public class TiandituClient implements StoreMapBackup {
    private static final Logger log = LoggerFactory.getLogger(TiandituClient.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    // 短词和热门类别通常有大量匹配，周边接口会优先返回最近的门店。
    private static final Set<String> NEARBY_CATEGORIES = Set.of(
            "台球厅", "台球馆", "自助台球", "台球俱乐部", "桌球厅", "桌球馆", "棋牌室", "斯诺克",
            "中餐馆", "西餐厅", "快餐店", "火锅店", "咖啡店", "便利店", "餐饮服务");
    // 仅处理单独的方位门短词，不改写店名，也不影响“南门涮肉”“东门店”等完整查询。
    private static final Pattern GATE_WORD = Pattern.compile("(?:[东西南北]|[东西][南北])门");
    private static final Pattern GATE_LANDMARK_SUFFIX = Pattern.compile(
            "(?:[东西南北]门(?:[（(]?(?:入口|出口|人行门|车行门))?|公交(?:车)?站|地铁站|出入口|进站口|出站口"
                    + "|停车场|停车库|社区卫生服务(?:中心|站))[）)]?$");
    // 天地图的住宅、广场、景点、行政机构、道路、社区和楼门牌，分类仅用于排除非门店地标。
    private static final Set<String> LANDMARKS = Set.of(
            "120200", "180306", "180400", "190100", "190106", "190107", "230105", "230230", "260115", "260304");
    private final String key;
    private final boolean enabled;
    private final RestClient client;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;
    private final Clock clock;
    private final int qps;
    private final int budget;
    private final Guard searches = new Guard("search");
    private final Guard addresses = new Guard("reverse");
    private record Query(String tenant, String operation, String parameters) {}
    private final Map<Query, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();

    @Autowired
    public TiandituClient(RestClient.Builder builder, ObjectMapper mapper, MeterRegistry meters,
            @Value("${rigour.tianditu.web-key:}") String key, @Value("${rigour.tianditu.enabled:false}") boolean enabled,
            @Value("${rigour.tianditu.qps:3}") int qps, @Value("${rigour.tianditu.daily-budget:10000}") int budget) {
        this(client(builder), mapper, meters, key, enabled, qps, budget, Clock.systemUTC());
    }

    TiandituClient(RestClient client, ObjectMapper mapper, MeterRegistry meters, String key, boolean enabled,
                   int qps, int budget, Clock clock) {
        this.client = client;
        this.mapper = mapper;
        this.meters = meters;
        this.key = key.strip();
        this.enabled = enabled;
        this.qps = qps;
        this.budget = budget;
        this.clock = clock;
        if (enabled && !enabled()) log.warn("天地图未启用，检查服务端凭据和预算配置");
    }

    private static RestClient client(RestClient.Builder builder) {
        var factory = new SimpleClientHttpRequestFactory() {
            @Override protected void prepareConnection(HttpURLConnection c, String method) throws IOException {
                super.prepareConnection(c, method);
                c.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(1200));
        factory.setReadTimeout(Duration.ofMillis(2400));
        return builder.clone().baseUrl("https://api.tianditu.gov.cn").requestFactory(factory).build();
    }

    @Override public boolean enabled() { return enabled && !key.isEmpty() && qps > 0 && budget > 0; }

    @Override public List<Poi> search(String keyword, String areaCode, BigDecimal longitude, BigDecimal latitude, Integer radius) {
        String term = keyword.strip();
        boolean gate = GATE_WORD.matcher(term).matches();
        Map<String,Object> params = new LinkedHashMap<>();
        params.put("keyWord", term);
        params.put("show", 2); // 一次取回区县码，禁止对每个候选再反查地址。
        params.put("level", 12);
        params.put("start", 0);
        int count = 20;
        if (longitude == null) {
            params.put("queryType", 12);
            params.put("specify", "156" + areaCode);
        } else {
            var center = geographic(longitude, latitude);
            // 实测周边接口会漏掉圆内相邻区县的分店。具体店名改用一次视野检索，
            // 先多取同一页的候选，再由 CRM 在授权范围、实际圆形半径内按距离取前 20。
            String bounds = (gate || (term.length() >= 3 && !NEARBY_CATEGORIES.contains(term)))
                    ? searchBounds(center, radius) : null;
            if (bounds != null) {
                params.put("queryType", 2);
                params.put("mapBound", bounds);
                count = 50;
            } else {
                params.put("queryType", 3);
                params.put("pointLonlat", center.longitude().toPlainString() + "," + center.latitude().toPlainString());
                params.put("queryRadius", radius);
            }
        }
        // 北京“南门”的第一批商户曾排在第 97 条以后。仍只取一页，CRM 复核权限和半径后最多展示 20 家。
        if (gate) count = 150;
        params.put("count", count);
        var root = fetch(searches, params);
        var rows = root.path("pois");
        if (root.path("count").asInt(-1) == 0 && (!rows.isArray() || rows.isEmpty())) return List.of();
        if (!rows.isArray()) throw new Unavailable(Failure.INVALID_RESPONSE);
        var result = new ArrayList<Poi>();
        var seen = new HashSet<String>();
        for (var row : rows) {
            if (seen.size() >= count) break;
            var id = text(row,"hotPointID");
            var name = text(row,"name");
            var address = text(row,"address");
            var code = district(row,"countyCode","cityCode");
            var coords = text(row,"lonlat").split(",",-1);
            if (!id.matches("[A-Za-z0-9_-]{1,128}") || name.isEmpty() || name.length() > 200
                    || address.isEmpty() || address.length() > 500 || code == null || coords.length != 2) continue;
            try {
                if (!decimal(coords[0]) || !decimal(coords[1])) continue;
                var lon = new BigDecimal(coords[0]);
                var lat = new BigDecimal(coords[1]);
                if (lon.signum() <= 0 || lat.signum() <= 0) continue;
                var gcj = GpsCoordinates.toGcj02(lon, lat);
                if (!seen.add(id)) continue;
                // 天地图类型码不是高德行业字典编码，不可直接映射为 POI_<typeCode>。
                String category = text(row, "typeCode");
                if (gate && (!name.contains(term) || LANDMARKS.contains(category)
                        || (!name.equals(term) && GATE_LANDMARK_SUFFIX.matcher(name).find()))) continue;
                result.add(new Poi(id, name, address, null, null, code,
                        gcj.longitude(), gcj.latitude(), "TIANDITU", null,
                        longitude != null && category.matches("[0-9]{6}") ? category : null));
            } catch (IllegalArgumentException ignored) { /* 畸形候选不影响其他门店。 */ }
        }
        // 全是出入口属于没有匹配的店，只有整页结构无效才报告上游异常。
        if (seen.isEmpty()) throw new Unavailable(Failure.INVALID_RESPONSE);
        if (gate) result.sort(Comparator.comparingInt(p -> p.name().startsWith(term) ? 0 : 1));
        return List.copyOf(result);
    }

    private static String searchBounds(GpsCoordinates.Coordinates center, int meters) {
        double lng = center.longitude().doubleValue(), lat = center.latitude().doubleValue();
        // 外接矩形给坐标系转换和小数舍入留 1% 余量。最终半径仍以原 GCJ02 中心为准。
        double dy = Math.toDegrees(meters * 1.01 / 6371008.8);
        double edge = Math.abs(lat) + dy;
        if (edge >= 90) return null;
        double dx = dy / Math.cos(Math.toRadians(edge));
        if (Math.abs(lng) + dx >= 180) return null;
        return String.format(Locale.ROOT, "%.6f,%.6f,%.6f,%.6f", lng - dx, lat - dy, lng + dx, lat + dy);
    }

    private static boolean decimal(String value) { return value.matches("[0-9]{1,3}(\\.[0-9]{1,15})?"); }

    @Override public IntakeLocation reverse(BigDecimal longitude, BigDecimal latitude, String system) {
        var point = "GCJ02".equals(system) ? geographic(longitude, latitude)
                : new GpsCoordinates.Coordinates(longitude, latitude);
        var body = fetch(addresses, Map.of("lon", point.longitude(), "lat", point.latitude(), "ver", 1)).path("result");
        var code = district(body.path("addressComponent"), "county_code", "city_code");
        String address = text(body, "formatted_address");
        if (code == null || address.isEmpty() || address.length() > 500) throw new Unavailable(Failure.INVALID_RESPONSE);
        // 只补文字地址，绝不使用上游兴趣点替换提交者选择的原始坐标。
        var gcj = "GCJ02".equals(system) ? new GpsCoordinates.Coordinates(longitude, latitude)
                : GpsCoordinates.toGcj02(longitude, latitude);
        return new IntakeLocation("RESOLVED", address, code, gcj.longitude().doubleValue(), gcj.latitude().doubleValue(), "TIANDITU");
    }

    private static GpsCoordinates.Coordinates geographic(BigDecimal lon, BigDecimal lat) {
        try { return GpsCoordinates.estimateGeographic(lon,lat); }
        catch (IllegalArgumentException invalid) { throw new Unavailable(Failure.INVALID_RESPONSE); }
    }

    private static String text(JsonNode node, String field) { return node.path(field).asText("").strip(); }

    private static String district(JsonNode node, String county, String city) {
        String code = text(node, county);
        if (code.isBlank()) code = text(node, city);
        if (code.matches("156[0-9]{6}")) code = code.substring(3);
        return code.matches("[1-9][0-9]{5}") ? code : null;
    }

    private JsonNode fetch(Guard guard, Map<String,Object> params) {
        if (!enabled()) throw new Unavailable(Failure.UNAVAILABLE);
        var query = new Query(TenantContext.getTenantId(), guard.operation, mapper.writeValueAsString(params));
        // 同租户同条件只合并在途请求，不持久化第三方搜索结果。
        var owner = new CompletableFuture<JsonNode>();
        var flight = query.tenant() == null || query.tenant().isBlank() ? null : pending.putIfAbsent(query, owner);
        if (flight != null) {
            guard.count("joined");
            try { return flight.join(); }
            catch (CompletionException failure) {
                if (failure.getCause() instanceof Unavailable unavailable) throw unavailable;
                throw new Unavailable(Failure.UNAVAILABLE);
            }
        }
        try {
            guard.reserve();
            var result = load(guard, query.parameters());
            owner.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            owner.completeExceptionally(failure);
            throw failure;
        } finally {
            pending.remove(query,owner);
        }
    }

    private JsonNode load(Guard guard, String params) {
        boolean search = guard == searches;
        try {
            var body = client.get().uri(search ? "/v2/search?postStr={params}&type=query&tk={key}"
                            : "/geocoder?postStr={params}&type=geocode&tk={key}", params, key)
                    .retrieve().body(byte[].class);
            if (body == null || body.length > 1_048_576) throw guard.failed(Failure.INVALID_RESPONSE, -1);
            var root = mapper.readTree(body);
            int status = search ? root.path("status").path("infocode").asInt(-1) : root.path("status").asInt(-1);
            if (status != (search ? 1000 : 0))
                throw guard.failed(Failure.UNAVAILABLE, root.path("code").asInt(status));
            guard.succeeded();
            return root;
        } catch (Unavailable error) {
            throw error;
        } catch (RestClientResponseException error) {
            int http = error.getStatusCode().value();
            throw guard.failed(http == 429 ? Failure.LIMIT : http == 401 || http == 403 ? Failure.ACCESS : Failure.UNAVAILABLE, http);
        } catch (RestClientException error) {
            throw guard.failed(Failure.CONNECTION, -1);
        } catch (RuntimeException error) {
            throw guard.failed(Failure.INVALID_RESPONSE, -1);
        }
    }

    /** 关键词和周边共享单实例外发上限。不排队、不定时探测，下一次真实请求才会恢复。 */
    private final class Guard {
        final String operation;
        long day = Long.MIN_VALUE, used, blockedUntil, next, connectionFailureUntil;
        Failure reason = Failure.UNAVAILABLE;
        Guard(String operation) { this.operation = operation; }
        void count(String event) {
            meters.counter("rigour.tianditu.requests", "endpoint",operation, "event",event).increment();
        }
        synchronized void reserve() {
            long now = clock.millis(), current = clock.instant().atZone(ZONE).toLocalDate().toEpochDay();
            if (current != day) { day = current; used = 0; }
            if (now < blockedUntil) { count("blocked"); throw new Unavailable(reason); }
            if (used >= budget || now < next) {
                count(used >= budget ? "budget_blocked" : "rate_blocked");
                throw new Unavailable(Failure.LIMIT);
            }
            used++;
            next = now + Math.ceilDiv(1000, qps);
            count("sent");
        }
        synchronized void succeeded() {
            connectionFailureUntil = 0;
            count("success");
        }
        synchronized Unavailable failed(Failure failure, int code) {
            count("failure");
            long now = clock.millis();
            long seconds = failure == Failure.ACCESS ? 900 : failure == Failure.LIMIT ? 60 : 10;
            // 单次连接抖动只影响当前查店。10 秒内连续两次才暂停，不额外重试，不绕过预算或限速。
            if (this == searches && failure == Failure.CONNECTION && now >= connectionFailureUntil && now >= blockedUntil) {
                connectionFailureUntil = now + 10_000;
                seconds = 0;
            }
            long until = now + seconds * 1000;
            if (seconds > 0 && until > blockedUntil) { blockedUntil = until; reason = failure; }
            log.warn("天地图请求失败 requestId={} endpoint={} reason={} code={} cooldownSeconds={}",
                    RequestContext.getRequestId(), operation, failure, code, seconds);
            return new Unavailable(failure);
        }
    }
}
