package com.rigour.analytics.infrastructure.persistence.repository;

import com.rigour.analytics.application.port.out.RegionalDisplayStore;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRegionalDisplayStore implements RegionalDisplayStore {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate query;

    public JdbcRegionalDisplayStore(DataSource source) {
        db = new JdbcTemplate(source);
        query = new NamedParameterJdbcTemplate(db);
    }

    public Binding resolve(String code, Instant now) {
        var result = db.query("""
                SELECT tenant_id,revoked_at FROM bi_regional_display_device WHERE device_code=?
                """, (rs,i) -> new Binding(rs.getString(1), rs.getTimestamp(2) != null), code);
        if (result.isEmpty()) return null;
        var device = result.getFirst();
        if (!device.revoked()) {
            db.update("""
                    UPDATE bi_regional_display_device SET last_seen=?
                    WHERE tenant_id=? AND device_code=? AND revoked_at IS NULL
                    AND (last_seen IS NULL OR last_seen<?)
                    """, Timestamp.from(now), device.tenant(), code, Timestamp.from(now.minusSeconds(60)));
        }
        return device;
    }

    public List<Device> devices(String tenant) {
        return db.query("""
                SELECT device_code,display_name,last_seen FROM bi_regional_display_device
                WHERE tenant_id=? AND revoked_at IS NULL ORDER BY bound_at DESC
                """, (rs,i) -> new Device(rs.getString(1),rs.getString(2),
                Optional.ofNullable(rs.getTimestamp(3)).map(Timestamp::toInstant).orElse(null)),tenant);
    }

    public boolean bind(String tenant, String actor, String code, String name, Instant now) {
        try {
            return db.update("""
                    INSERT INTO bi_regional_display_device (tenant_id,device_code,display_name,bound_by,bound_at)
                    VALUES (?,?,?,?,?)
                    """, tenant,code,name,actor,Timestamp.from(now)) == 1;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    public boolean disable(String tenant, String actor, String code, Instant now) {
        return db.update("""
                UPDATE bi_regional_display_device SET revoked_at=?,revoked_by=?
                WHERE tenant_id=? AND device_code=? AND revoked_at IS NULL
                """, Timestamp.from(now),actor,tenant,code) == 1;
    }

    public Instant syncedAt(String tenant) {
        return time("""
                SELECT CASE WHEN COUNT(last_success_time)=3 THEN MIN(last_success_time) END
                FROM bi_etl_checkpoint WHERE tenant_id=?
                  AND source_code IN ('ORDER_SALES_ORDER','ORDER_PAYMENT_RECORD','CRM_CUSTOMER')
                """,tenant);
    }

    public Instant firstEvent(String tenant) {
        Instant first = time("""
                SELECT MIN(t) FROM (
                  SELECT MIN(order_date) t FROM bi_sales_order_fact WHERE tenant_id=? AND deleted=0
                    AND order_status_code IN ('SUBMITTED','COMPLETED')
                  UNION ALL SELECT MIN(payment_time) t FROM bi_sales_payment_fact WHERE tenant_id=? AND deleted=0
                ) first_dates
                """,tenant,tenant);
        java.sql.Date day = db.queryForObject("SELECT MIN(business_date) FROM bi_display_contact_daily "
                + "WHERE tenant_id=? AND added_count IS NOT NULL",java.sql.Date.class,tenant);
        if (day == null) return first;
        Instant manual = day.toLocalDate().atStartOfDay(ZONE).toInstant();
        return first == null || manual.isBefore(first) ? manual : first;
    }

    private Instant time(String sql, Object... parameters) {
        Timestamp stamp = db.queryForObject(sql,Timestamp.class,parameters);
        return stamp == null ? null : stamp.toInstant();
    }

    // 沿用业务给定的战区，上海归华南、南京和合肥归华北/东北。无法匹配时不猜测。
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final List<String> AREAS = List.of("西北","华北/东北","华中/西南","华东","华南");
    private static final List<List<String>> CITIES = List.of(
            List.of("西安","乌鲁木齐","兰州"),
            List.of("北京","石家庄","太原","济南","南京","合肥","沈阳","唐山","邯郸"),
            List.of("洛阳","长沙","武汉","重庆","成都"),
            List.of("杭州","金华","湖州","苏州","无锡","宁波"),
            List.of("深圳","珠海/中山","广州","东莞","上海"));
    private static final List<List<String>> ALIASES = List.of(
            List.of(),List.of("华北","东北"),List.of("华中","西南"),List.of(),List.of("珠海","中山","中山/珠海"));

    private record Saved(int revision, String city, Integer count, Instant updatedAt) {}

    public Daily daily(String tenant, LocalDate day) {
        List<Saved> latest = db.query("""
                SELECT revision,city,added_count,updated_at FROM bi_display_contact_daily
                WHERE tenant_id=? AND business_date=? AND revision=(
                  SELECT MAX(revision) FROM bi_display_contact_daily WHERE tenant_id=? AND business_date=?
                )
                """,(rs,n) -> new Saved(rs.getInt(1),rs.getString(2),rs.getObject(3,Integer.class),
                        rs.getTimestamp(4).toInstant()),tenant,day,tenant,day);
        Map<String,Integer> counts = new HashMap<>();
        for (Saved saved : latest) counts.put(saved.city(),saved.count());
        List<City> rows = new ArrayList<>();
        for (int i=0;i<CITIES.size();i++) {
            for (String city : CITIES.get(i)) rows.add(new City(AREAS.get(i),city,counts.get(city)));
        }
        return new Daily(day,latest.isEmpty() ? 0 : latest.getFirst().revision(),
                latest.isEmpty() ? null : latest.getFirst().updatedAt(),rows);
    }

    public boolean save(String tenant, String actor, Submission entry, Instant now) {
        if (entry.counts().keySet().stream().anyMatch(city -> CITIES.stream().noneMatch(group -> group.contains(city))))
            return false;
        if (daily(tenant,entry.day()).revision()!=entry.revision()) return false;
        List<Object> args = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        for (int i=0;i<CITIES.size();i++) {
            for (String city : CITIES.get(i)) {
                rows.add("(?,?,?,?,?,?,?,?)");
                Collections.addAll(args,tenant,entry.day(),entry.revision()+1,i,city,entry.counts().get(city),
                        actor,Timestamp.from(now));
            }
        }
        try {
            // 单条插入，主键同时保证两个编辑者不能覆盖彼此的版本。
            return db.update("INSERT INTO bi_display_contact_daily "
                    + "(tenant_id,business_date,revision,area_no,city,added_count,updated_by,updated_at) VALUES "
                    + String.join(",",rows),args.toArray()) == rows.size();
        } catch (DuplicateKeyException conflict) {
            return false;
        }
    }

    private static String area(String field) {
        var sql = new StringBuilder("CASE ");
        for (int i=0; i<AREAS.size(); i++)
            sql.append("WHEN TRIM(").append(field).append(") IN (:region").append(i).append(") THEN ").append(i).append(" ");
        return sql.append("ELSE -1 END").toString();
    }

    private static final String CONTACTS = """
            SELECT d.area_no,SUM(d.added_count),MAX(d.business_date)
            FROM bi_display_contact_daily d JOIN (
              SELECT business_date,MAX(revision) AS latest FROM bi_display_contact_daily
              WHERE tenant_id=:tenant AND business_date>=:fromDay AND business_date<:untilDay
              GROUP BY business_date
            ) v ON v.business_date=d.business_date AND v.latest=d.revision
            WHERE d.tenant_id=:tenant AND d.added_count IS NOT NULL GROUP BY d.area_no
            """;
    private static final String SALES = """
            SELECT %s display_area,COUNT(DISTINCT d.customer_id),SUM(o.payable_amount),COUNT(*)-COUNT(d.customer_id),COUNT(*)
            FROM bi_sales_order_fact o
            LEFT JOIN bi_customer_dim d ON d.tenant_id=:tenant AND d.customer_id=o.customer_id AND d.deleted=0
            WHERE o.tenant_id=:tenant AND o.deleted=0 AND o.order_status_code IN ('SUBMITTED','COMPLETED')
              AND o.order_date>=:start AND o.order_date<:end
            GROUP BY display_area
            """.formatted(area("o.region_name"));
    private static final String RECEIPTS = """
            SELECT %s display_area,SUM(p.paid_amount),COUNT(*)
            FROM bi_sales_payment_fact p WHERE p.tenant_id=:tenant AND p.deleted=0
              AND p.payment_time>=:start AND p.payment_time<:end
            GROUP BY display_area
            """.formatted(area("p.region_name"));

    public Totals totals(String tenant, Instant start, Instant endExclusive) {
        var args = new MapSqlParameterSource("tenant",tenant)
                .addValue("fromDay",start.atZone(ZONE).toLocalDate())
                .addValue("untilDay",endExclusive.atZone(ZONE).toLocalDate())
                .addValue("start",Timestamp.from(start)).addValue("end",Timestamp.from(endExclusive));
        for (int i=0;i<AREAS.size();i++) {
            args.addValue("region"+i, Stream.of(List.of(AREAS.get(i)),CITIES.get(i),ALIASES.get(i))
                    .flatMap(List::stream)
                    .flatMap(city -> Stream.of(city,city+"市",city+"战区",city+"大区")).toList());
        }
        BigDecimal[][] values = new BigDecimal[4][5];
        for (var row : values) Arrays.fill(row, BigDecimal.ZERO);
        LocalDate[] reported = new LocalDate[5];
        boolean[] incomplete = new boolean[4];
        boolean[] sparse = new boolean[4];
        for (int metric : new int[]{0,1,3}) {
            String sql = metric == 0 ? CONTACTS : metric == 1 ? SALES : RECEIPTS;
            query.query(sql,args,(RowCallbackHandler) rs -> {
                int area = rs.getInt(1);
                if (area < 0) {
                    incomplete[metric] = true;
                    if (metric == 1) incomplete[2] = true;
                    return;
                }
                values[metric][area] = rs.getBigDecimal(2);
                if (metric == 0) {
                    reported[area] = rs.getDate(3).toLocalDate();
                } else if (metric == 1) {
                    values[2][area] = rs.getBigDecimal(3);
                    if (rs.getLong(4)>0) incomplete[1] = true;
                    if (rs.getLong(5)<5) sparse[2] = true;
                } else if (metric == 3 && rs.getLong(3)<5) {
                    sparse[3] = true;
                }
            });
        }
        LocalDate latest = Arrays.stream(reported).filter(Objects::nonNull).max(LocalDate::compareTo).orElse(null);
        incomplete[0] = latest == null || Arrays.stream(reported).anyMatch(day -> !latest.equals(day));
        return new Totals(values,incomplete,sparse,latest);
    }
}
