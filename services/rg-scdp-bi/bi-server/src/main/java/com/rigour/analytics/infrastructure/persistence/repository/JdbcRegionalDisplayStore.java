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
        return first;
    }

    private Instant time(String sql, Object... parameters) {
        Timestamp stamp = db.queryForObject(sql,Timestamp.class,parameters);
        return stamp == null ? null : stamp.toInstant();
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    public Plan plan(String tenant) {
        var plans = db.query("SELECT definition FROM bi_regional_groups WHERE tenant_id=? ORDER BY revision DESC LIMIT 1",
                (rs,n) -> JSON.readValue(rs.getString(1),Plan.class), tenant);
        return plans.isEmpty() ? Plan.empty() : plans.getFirst();
    }

    public boolean save(String tenant, String actor, Plan plan, Instant now) {
        if (plan(tenant).revision()!=plan.revision()) return false;
        var next = new Plan(plan.revision()+1,plan.groups(),plan.assignments());
        try {
            return db.update("INSERT INTO bi_regional_groups (tenant_id,revision,definition,edited_by,edited_at) VALUES (?,?,?,?,?)",
                    tenant,next.revision(),JSON.writeValueAsString(next),actor,Timestamp.from(now)) == 1;
        } catch (DuplicateKeyException conflict) {
            return false;
        }
    }

    public List<Department> departments(String tenant) {
        return db.query("SELECT department_id,city_name,department_path FROM bi_sales_contact_city_dim WHERE tenant_id=? ORDER BY region_code",
                (r,n) -> new Department(r.getString(1), r.getString(2),
                        Arrays.stream(JSON.readValue(r.getString(3),Long[].class)).map(Object::toString).toList()),tenant);
    }

    public List<Staff> staff(String tenant) {
        return db.query("""
                SELECT e.id,e.employee_code,e.employee_name,c.department_id,e.city_name
                FROM bi_source_hr_hr_employee e
                JOIN bi_sales_contact_city_dim c ON c.tenant_id=e.tenant_id AND c.department_id=e.department_id
                WHERE e.tenant_id=? AND e.employment_status='ACTIVE'
                  AND (e.entry_date IS NULL OR e.entry_date<=UTC_TIMESTAMP(6))
                  AND (e.leave_date IS NULL OR e.leave_date>UTC_TIMESTAMP(6))
                ORDER BY e.id
                """,(r,n)->new Staff(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),tenant);
    }

    private static String area(String field) {
        var sql = new StringBuilder("CASE ");
        for (int i=0; i<5; i++)
            sql.append("WHEN TRIM(").append(field).append(") IN (:region").append(i).append(") THEN ").append(i).append(" ");
        return sql.append("ELSE -1 END").toString();
    }

    // 同一订货编码在所选窗口只归首笔有效订单所在区，金额仍逐笔归原区。
    private static final String SALES = """
            SELECT display_area, SUM(CASE WHEN store_code IS NOT NULL AND seq=1 THEN 1 ELSE 0 END),
                   SUM(payable_amount), COUNT(*)-COUNT(store_code), COUNT(*)
            FROM (
                SELECT %s display_area, NULLIF(TRIM(o.customer_code),'') store_code, o.payable_amount,
                       ROW_NUMBER() OVER (PARTITION BY o.tenant_id,TRIM(o.customer_code)
                                          ORDER BY o.order_date,o.order_id) seq
                FROM bi_sales_order_fact o
                WHERE o.tenant_id=:tenant AND o.deleted=0 AND o.order_status_code IN ('SUBMITTED','COMPLETED')
                  AND o.order_date>=:start AND o.order_date<:end
            ) orders_in_period
            GROUP BY display_area
            """.formatted(area("o.region_name"));
    private static final String RECEIPTS = """
            SELECT %s display_area,SUM(p.paid_amount),COUNT(*)
            FROM bi_sales_payment_fact p WHERE p.tenant_id=:tenant AND p.deleted=0
              AND p.payment_time>=:start AND p.payment_time<:end
            GROUP BY display_area
            """.formatted(area("p.region_name"));

    public Totals totals(String tenant, Instant start, Instant endExclusive, List<Set<String>> regions) {
        var args = new MapSqlParameterSource("tenant",tenant)
                .addValue("start",Timestamp.from(start)).addValue("end",Timestamp.from(endExclusive));
        for (int i=0;i<5;i++) {
            args.addValue("region"+i, regions.get(i).stream()
                    .flatMap(city -> Stream.of(city,city+"市",city+"战区",city+"大区")).toList());
        }
        BigDecimal[][] values = new BigDecimal[4][5];
        for (var row : values) Arrays.fill(row, BigDecimal.ZERO);
        boolean[] incomplete = new boolean[4];
        boolean[] sparse = new boolean[4];
        for (int metric : new int[]{1,3}) {
            String sql = metric == 1 ? SALES : RECEIPTS;
            query.query(sql,args,(RowCallbackHandler) rs -> {
                int area = rs.getInt(1);
                if (area < 0) {
                    incomplete[metric] = true;
                    if (metric == 1) incomplete[2] = true;
                    return;
                }
                values[metric][area] = rs.getBigDecimal(2);
                if (metric == 1) {
                    values[2][area] = rs.getBigDecimal(3);
                    if (rs.getLong(4)>0) incomplete[1] = true;
                    if (rs.getLong(5)<5) sparse[2] = true;
                } else if (metric == 3 && rs.getLong(3)<5) {
                    sparse[3] = true;
                }
            });
        }
        return new Totals(values,incomplete,sparse);
    }
}
