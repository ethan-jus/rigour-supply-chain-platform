package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.application.service.LeadMapCheck;
import com.rigour.merchant.application.service.StoreSearchTerm;
import com.rigour.merchant.api.v1.model.NearbyModels;
import com.rigour.merchant.api.v1.model.PunchStoreReferences;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.api.v1.model.StorePoolPolicyModels;
import com.rigour.merchant.application.port.out.StorePoolStore;
import com.rigour.merchant.application.port.out.StorefrontRecognition;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.application.service.StorefrontPhoto;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcStorePoolStore implements StorePoolStore {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.rigour.shared.cache.QueryCache queryCache = com.rigour.shared.cache.QueryCache.disabled();

    private static final String FROM=" FROM crm_store_summary q JOIN crm_store_master s ON s.tenant_id=q.tenant_id AND s.id=q.store_id LEFT JOIN crm_store_ownership current_o ON current_o.tenant_id=q.tenant_id AND current_o.id=q.current_ownership_id ";
    private String activity(StoreScope scope) {
        var policy=currentPolicy(scope.access().tenantId());
        if(policy==null)return "'UNKNOWN'";
        int days=policy.activityDays();
        return "CASE WHEN q.last_order_at IS NOT NULL AND DATE_ADD(q.last_order_at,INTERVAL "+days+" DAY)>UTC_TIMESTAMP(6) THEN 'ACTIVE' WHEN q.last_order_at IS NOT NULL AND q.cooperation_status='COOPERATED' AND q.order_history_complete_to>=UTC_TIMESTAMP(6) THEN 'DORMANT' ELSE 'UNKNOWN' END";
    }
    private final JdbcTemplate jdbc;
    public JdbcStorePoolStore(JdbcTemplate jdbc) {this.jdbc=jdbc;}
    private record Filter(String sql,List<Object> args) {}

    private Filter filter(StoreScope scope,Query query,boolean cursor) {
        return filter(scope,query,cursor,Set.of());
    }
    private Filter filter(StoreScope scope,Query query,boolean cursor,Set<String> typeCodes) {
        var p=StoreScopeSql.compile(scope); var args=new ArrayList<Object>();
        args.add(scope.access().tenantId());args.add(scope.catalog().version());args.addAll(p.args());
        StringBuilder sql=new StringBuilder("q.tenant_id=? AND q.admin_area_version=? AND (").append(p.sql()).append(')');
        // Only the management view includes inactive archives; customer operations remain active-only.
        if("ALL".equals(query.view()) && (Set.of("crm:store:library-read","crm:store:manage","crm:lead:create","crm:lead:review").contains(scope.access().action())
                || "crm:store:history-read".equals(scope.access().action()) && "DELETED".equals(query.recordStatus()))) {
                condition(sql,args,"q.record_status",query.recordStatus());
                if(query.recordStatus()==null || query.recordStatus().isBlank())sql.append(" AND q.record_status<>'DELETED'");
        } else sql.append(" AND q.record_status='ACTIVE'");
        switch(query.view()) {
            case "PUBLIC" -> sql.append(" AND q.pool_type='PUBLIC' AND q.business_status IN ('UNKNOWN','OPEN')");
            case "MINE" -> {sql.append(" AND q.pool_type='PRIVATE' AND q.owner_employee_id=?");args.add(scope.access().employeeId());}
            case "TEAM" -> sql.append(" AND q.pool_type='PRIVATE'");
            case "COOPERATED" -> sql.append(" AND q.cooperation_status='COOPERATED'");
            default -> {}
        }
        condition(sql,args,"q.geo_region_code",query.region());condition(sql,args,"q.province_code",query.province());
        condition(sql,args,"q.city_code",query.city());condition(sql,args,"q.county_code",query.county());
        condition(sql,args,"q.cooperation_status",query.cooperation());condition(sql,args,"q.customer_tier",query.tier());
        if(query.activity()!=null&&!query.activity().isBlank())condition(sql,args,activity(scope),query.activity());condition(sql,args,"q.potential_level",query.potential());
        condition(sql,args,"q.business_status",query.businessStatus());
        if("COVERAGE".equals(query.view()))sql.append(" AND q.business_status<>'CLOSED'");
        condition(sql,args,"q.pool_type",query.pool());condition(sql,args,"q.phase",query.phase());
        if("VISITED_NO_ORDER".equals(query.followup())) {
            sql.append(" AND q.pool_type='PRIVATE' AND q.last_visit_at IS NOT NULL AND q.cooperation_status='NEVER' AND q.first_cooperated_at IS NULL AND q.last_order_at IS NULL AND q.order_history_complete_to>=q.last_visit_at AND q.order_synced_at IS NOT NULL");
        }
        if(query.protection()!=null&&!query.protection().isBlank()) {
            sql.append(" AND q.pool_type='PRIVATE'");
            switch(query.protection()) {
                case "DUE_SOON" -> {sql.append(" AND current_o.hold_reason IS NULL AND q.deadline_at>UTC_TIMESTAMP(6) AND q.deadline_at<=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL ? HOUR)");args.add(requiredPolicy(scope.access().tenantId()).dueSoonHours());}
                case "OVERDUE" -> sql.append(" AND current_o.hold_reason IS NULL AND q.deadline_at<=UTC_TIMESTAMP(6)");
                case "HELD" -> sql.append(" AND current_o.hold_reason IS NOT NULL");
                default -> throw new IllegalArgumentException("Unknown protection filter");
            }
        }
        if("__UNCLASSIFIED__".equals(query.storeType()))sql.append(" AND (s.store_type_code IS NULL OR s.store_type_code='')");
        else if(!typeCodes.isEmpty()) {
            sql.append(" AND s.store_type_code IN (").append(String.join(",",Collections.nCopies(typeCodes.size(),"?"))).append(')');
            args.addAll(typeCodes);
        }
        if(query.keyword()!=null&&!query.keyword().isBlank()) {
            if ("TEAM".equals(query.view()) && query.keyword().startsWith("工号:")) {
                sql.append(" AND q.owner_employee_code=?");args.add(query.keyword().substring(3).strip());
            } else if ("PUBLIC".equals(query.view())) {
                sql.append(" AND ").append(publicNameMatch(query.keyword().strip(),args));
            } else {
                sql.append(" AND (LOCATE(?,s.name)>0 OR LOCATE(?,s.address)>0)");args.add(query.keyword().strip());args.add(query.keyword().strip());
            }
        }
        if(cursor&&query.cursor()!=null&&!query.cursor().isBlank()){sql.append(" AND q.store_id<?");args.add(query.cursor());}
        return new Filter(sql.toString(),args);
    }
    private static void condition(StringBuilder sql,List<Object> args,String field,String value) {
        if(value!=null&&!value.isBlank()){sql.append(" AND ").append(field).append("=?");args.add(value);}
    }
    private static Query all() {return new Query("ALL",null,null,null,null,null,null,null,null,null,null,20);}
    // 历史导入没有写 creation_source。只认首次建档事件中的高德文件批次，不根据当前 POI 猜测。
    private static final String ORIGIN = """
            CASE WHEN s.creation_source='UNKNOWN' AND EXISTS (
                SELECT 1 FROM crm_store_event e
                WHERE e.tenant_id=s.tenant_id AND e.store_id=s.id AND e.object_id=s.id
                  AND e.object_type='STORE' AND e.event_type='FILE_IMPORTED' AND e.event_seq=1
                  AND e.actor_user_id=s.created_by
                  AND (JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.sourceBatch')) REGEXP '^AMAP_(FILE|RECHECK)_[0-9a-f]+$'
                    OR (JSON_LENGTH(e.after_data,'$.sourceBatches')=1
                        AND JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.sourceBatches[0]')) REGEXP '^AMAP_(FILE|RECHECK)_[0-9a-f]+$'))
            ) THEN 'AMAP' ELSE s.creation_source END
            """;

    private String select(StoreScope scope) {
        // Employee IDs originate exclusively in IAM, but remain bound in queries below.
        return "SELECT s.*,"+ORIGIN+" AS display_source,current_o.revision AS live_revision,q.current_ownership_id,current_o.hold_reason,current_o.hold_until,q.valid_visit_count,(SELECT COUNT(*) FROM crm_visit cv WHERE cv.tenant_id=s.tenant_id AND cv.store_id=s.id AND cv.submitted_at IS NOT NULL AND COALESCE(cv.review_source,'')<>'CANCELLED') total_visit_count,(SELECT MAX(cv.visited_at) FROM crm_visit cv WHERE cv.tenant_id=s.tenant_id AND cv.store_id=s.id AND cv.submitted_at IS NOT NULL AND COALESCE(cv.review_source,'')<>'CANCELLED') latest_visit_at,q.pool_type,q.owner_employee_id,q.owner_employee_code,q.cooperation_status,q.customer_tier,q.tier_unrated_reason,"
                + activity(scope)+" AS effective_activity,q.phase,q.deadline_at,q.last_visit_at,q.last_order_at,q.first_cooperated_at,q.geo_region_code,q.province_code,q.city_code,q.county_code,q.revision AS summary_revision,"
                // Only the current ownership's submitted visits affect the sales-facing receipt.
                + "(SELECT v.visited_at FROM crm_visit v WHERE v.tenant_id=q.tenant_id AND v.ownership_id=q.current_ownership_id AND v.submitted_at IS NOT NULL ORDER BY v.visited_at DESC,v.id DESC LIMIT 1) AS last_submitted_visit_at,"
                + "(SELECT "+StoreVisitDisplaySql.STATE+" FROM crm_visit v WHERE v.tenant_id=q.tenant_id AND v.ownership_id=q.current_ownership_id AND v.submitted_at IS NOT NULL ORDER BY v.visited_at DESC,v.id DESC LIMIT 1) AS last_submitted_visit_status,"
                + "(SELECT MAX(o.cooldown_until) FROM crm_store_ownership o WHERE o.tenant_id=q.tenant_id AND o.store_id=q.store_id AND o.owner_employee_id=?) AS cooldown_until,"
                + "(SELECT CONVERT(i.external_id USING utf8mb4) FROM crm_store_identity i WHERE i.tenant_id=q.tenant_id AND i.store_id=q.store_id AND i.provider_code='AMAP' AND i.status_code='ACTIVE' ORDER BY i.verified_at DESC,i.id DESC LIMIT 1) AS primary_poi"+FROM;
    }
    @Override
    @Transactional(readOnly=true)
    public List<String> listOwnerCodes(StoreScope scope,Query query,Set<String> typeCodes) {
        var f=filter(scope,query,false,typeCodes);
        return jdbc.queryForList("SELECT DISTINCT q.owner_employee_code"+FROM+" WHERE "+f.sql()
                +" AND q.pool_type='PRIVATE' AND q.owner_employee_code IS NOT NULL",String.class,f.args().toArray());
    }

    @Override
    @Transactional(readOnly=true)
    public Page list(StoreScope scope,Query query,Set<String> typeCodes,Map<String,String> ownerNames) {
        if ("MINE".equals(query.view())) return loadList(scope,query,typeCodes);
        return queryCache.read(scope.access().tenantId(), "list", java.util.Arrays.asList(scope.access(), scope.catalog().version(), scope.departmentMembers(), query, new java.util.TreeSet<>(typeCodes),ownerNames), 10,
                new tools.jackson.core.type.TypeReference<>() {}, () -> query.sortBy()==null ? loadList(scope,query,typeCodes) : sortedList(scope,query,typeCodes,ownerNames));
    }

    @Override
    public long count(StoreScope scope,Query query,Set<String> typeCodes) {
        var totalFilter=filter(scope,query,false,typeCodes);
        if ("MINE".equals(query.view())) return countRows(totalFilter);
        return queryCache.read(scope.access().tenantId(), "store-count", mapKey(scope,totalFilter,"count"), 10,
                new tools.jackson.core.type.TypeReference<Long>() {}, () -> countRows(totalFilter));
    }

    private long countRows(Filter filter) {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*)"+FROM+" WHERE "+filter.sql(),Long.class,filter.args().toArray()));
    }
    private Page sortedList(StoreScope scope,Query query,Set<String> types,Map<String,String> ownerNames) {
        var f=filter(scope,query,false,types);
        var args=new ArrayList<Object>();
        // Select the page of IDs first so attachment, ownership and visit lookups only run for the displayed stores.
        String labels="";
        String key=switch(query.sortBy()) {
            case "createdAt" -> "s.created_at";
            case "updatedAt" -> "s.updated_at";
            case "name" -> "s.name COLLATE utf8mb4_zh_0900_as_cs";
            case "province","city","county","ownerName" -> {
                var entries=new ArrayList<List<String>>();
                String source;
                if("ownerName".equals(query.sortBy())) {
                    source="q.owner_employee_code";
                    ownerNames.forEach((code,name)->{if(name!=null) entries.add(List.of(code,name));});
                } else {
                    String level=switch(query.sortBy()){case "province"->"PROVINCE";case "city"->"PREFECTURE";default->"COUNTY";};
                    source="q."+query.sortBy()+"_code";
                    scope.catalog().nodes().stream().filter(n->level.equals(n.level()) ||
                            ("city".equals(query.sortBy()) && "PROVINCE".equals(n.level())))
                            .forEach(n->entries.add(List.of(n.code(),n.name())));
                }
                labels=" LEFT JOIN JSON_TABLE(?, '$[*]' COLUMNS(code VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci PATH '$[0]', label VARCHAR(255) CHARACTER SET utf8mb4 PATH '$[1]')) labels ON labels.code="+source;
                args.add(new tools.jackson.databind.ObjectMapper().writeValueAsString(entries));
                yield "labels.label COLLATE utf8mb4_zh_0900_as_cs";
            }
            default -> throw new IllegalArgumentException("门店排序字段无效");
        };
        String direction="asc".equals(query.sortDirection())?" ASC":" DESC";
        String keys="WITH sort_keys AS (SELECT q.store_id,"+key+" AS sort_value"+FROM+labels+" WHERE "+f.sql()+") ";
        args.addAll(f.args());
        args.add(scope.access().employeeId());
        String after="";
        if(query.cursor()!=null && !query.cursor().isBlank()) {
            String comparison="asc".equals(query.sortDirection())?">":"<";
            after=" JOIN sort_keys anchor ON anchor.store_id=CAST(? AS UNSIGNED) WHERE (k.sort_value "+comparison+" anchor.sort_value"
                    +" OR (k.sort_value IS NULL AND anchor.sort_value IS NOT NULL)"
                    +" OR ((k.sort_value <=> anchor.sort_value) AND k.store_id<anchor.store_id))";
            args.add(query.cursor());
        }
        String page="SELECT k.store_id,k.sort_value FROM sort_keys k"+after
                +" ORDER BY k.sort_value IS NULL,k.sort_value"+direction+",k.store_id DESC LIMIT ?";
        args.add(query.size()+1);args.add(scope.access().tenantId());
        var rows=jdbc.query(keys+select(scope)+" JOIN ("+page+") pg ON pg.store_id=q.store_id WHERE q.tenant_id=?"
                +" ORDER BY pg.sort_value IS NULL,pg.sort_value"+direction+",pg.store_id DESC",(rs,n)->row(scope,rs),args.toArray());
        boolean more=rows.size()>query.size();
        var items=more?rows.subList(0,query.size()):rows;
        return new Page(count(scope,query,types),List.copyOf(items),more?items.getLast().id():null);
    }

    private Page loadList(StoreScope scope,Query query,Set<String> typeCodes) {
        long total=count(scope,query,typeCodes);
        var f=filter(scope,query,true,typeCodes);var args=new ArrayList<Object>();args.add(scope.access().employeeId());args.addAll(f.args());args.add(query.size()+1);
        var rows=jdbc.query(select(scope)+" WHERE "+f.sql()+" ORDER BY q.store_id DESC LIMIT ?",(rs,n)->row(scope,rs),args.toArray());
        boolean more=rows.size()>query.size();var items=more?rows.subList(0,query.size()):rows;
        return new Page(total,List.copyOf(items),more?items.getLast().id():null);
    }
    @Override
    @Transactional(readOnly = true)
    public FollowupEvidencePage followupEvidence(StoreScope scope, Query query, String ownerCode,
            java.time.LocalDate from, java.time.LocalDate through) {
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        var bounds = new ArrayList<Object>();
        bounds.add(Timestamp.from(from.atStartOfDay(zone).toInstant()));
        bounds.add(Timestamp.from(through.plusDays(1).atStartOfDay(zone).toInstant()));
        var visible = filter(scope, query, true);
        bounds.addAll(visible.args());
        String ownerFilter = "";
        if (ownerCode != null) {
            ownerFilter = " AND q.owner_employee_code=?";
            bounds.add(ownerCode);
        }
        bounds.add(query.size() + 1);
        var rows = jdbc.query("""
                WITH period AS (
                    SELECT CAST(? AS DATETIME(6)) start_at, CAST(? AS DATETIME(6)) end_at
                ), visible AS (
                    SELECT q.tenant_id,q.store_id,s.name,s.created_at,q.city_code,q.province_code,
                        q.owner_employee_code,q.owner_employee_id,s.historical_cooperation_confirmed,
                        q.first_cooperated_at,q.last_order_at,q.order_history_complete_from,q.order_history_complete_to
                """ + FROM + " WHERE " + visible.sql() + ownerFilter + """
                    AND q.pool_type='PRIVATE' AND q.business_status<>'CLOSED'
                ), evidence AS (
                    SELECT b.*,p.end_at,
                        (SELECT MAX(v.visited_at) FROM crm_visit v WHERE v.tenant_id=b.tenant_id
                            AND v.store_id=b.store_id AND v.status_code='EFFECTIVE'
                            AND v.visited_at>=p.start_at AND v.visited_at<p.end_at) visit_at,
                        (SELECT f.order_id FROM crm_store_order_fact f WHERE f.tenant_id=b.tenant_id
                            AND f.store_id=b.store_id AND f.valid_order=1 AND f.effective_at<p.end_at
                            ORDER BY f.effective_at DESC,f.order_id DESC LIMIT 1) order_id,
                        (SELECT policy.activity_days FROM crm_pool_policy policy WHERE policy.tenant_id=b.tenant_id
                            AND policy.status_code='PUBLISHED' AND policy.effective_from<p.end_at
                            ORDER BY policy.effective_from DESC,policy.id DESC LIMIT 1) activity_days
                    FROM visible b CROSS JOIN period p WHERE b.created_at<p.end_at
                ), dated AS (
                    SELECT e.*,COALESCE(f.effective_at,IF(e.last_order_at<e.end_at,e.last_order_at,NULL)) order_at
                    FROM evidence e LEFT JOIN crm_store_order_fact f
                      ON f.tenant_id=e.tenant_id AND f.order_id=e.order_id
                ), classified AS (
                    SELECT d.*,CASE
                        WHEN d.order_at IS NOT NULL
                             AND d.order_at<=DATE_SUB(d.end_at, INTERVAL d.activity_days DAY)
                             AND (d.last_order_at IS NULL OR d.last_order_at<d.end_at
                                  OR d.order_history_complete_to>=d.end_at)
                            THEN 'REORDER'
                        WHEN d.visit_at IS NOT NULL AND d.order_at IS NULL
                             AND NOT d.historical_cooperation_confirmed
                             AND (d.first_cooperated_at IS NULL OR d.first_cooperated_at>=d.end_at)
                             AND d.order_history_complete_from<=d.created_at AND d.order_history_complete_to>=d.end_at
                            THEN 'VISITED_NO_ORDER'
                        WHEN d.visit_at IS NOT NULL AND d.order_at IS NULL
                            THEN 'VERIFICATION'
                    END reason FROM dated d
                )
                SELECT * FROM classified WHERE reason IS NOT NULL ORDER BY store_id DESC LIMIT ?
                """, (r,n) -> {
            var nodes = scope.nodes();
            var city = nodes.get(r.getString("city_code"));
            if (city == null) city = nodes.get(r.getString("province_code"));
            String code = r.getString("owner_employee_code");
            String owner = Objects.equals(scope.access().employeeId(), r.getString("owner_employee_id"))
                    ? scope.access().employeeName() : null;
            return new FollowupEvidence(r.getString("store_id"), r.getString("name"),
                    city == null ? null : city.name(), code, owner, r.getString("reason"),
                    instant(r,"visit_at"), instant(r,"order_at"), r.getString("order_id"));
        }, bounds.toArray());
        boolean more = rows.size() > query.size();
        var items = more ? rows.subList(0, query.size()) : rows;
        return new FollowupEvidencePage(List.copyOf(items), more ? items.getLast().storeId() : null);
    }
    @Override
    @Transactional(readOnly=true)
    public NearbyModels.Page<Row> nearby(StoreScope scope,Query query,Set<String> typeCodes,NearbyModels.Origin origin,String cursor) {
        if ("MINE".equals(query.view())) return loadNearby(scope,query,typeCodes,origin,cursor);
        return queryCache.read(scope.access().tenantId(),"nearby-list",Arrays.asList(scope.access(),scope.catalog().version(),scope.departmentMembers(),query,new TreeSet<>(typeCodes),origin,cursor),10,
                new tools.jackson.core.type.TypeReference<>(){},()->loadNearby(scope,query,typeCodes,origin,cursor));
    }
    private NearbyModels.Page<Row> loadNearby(StoreScope scope,Query query,Set<String> typeCodes,NearbyModels.Origin origin,String cursor) {
        long total=count(scope,query,typeCodes);
        if(total==0)return new NearbyModels.Page<>(0,List.of(),null,origin);
        var f=filter(scope,query,false,typeCodes);
        var nearby=NearbyStoreQuery.search(jdbc,FROM,f.sql(),f.args(),origin,cursor,query.size(),total);
        if(nearby.hits().isEmpty())return new NearbyModels.Page<>(total,List.of(),null,origin);
        var args=new ArrayList<Object>();args.add(scope.access().employeeId());args.addAll(f.args());nearby.hits().forEach(h->args.add(h.id()));
        var rows=jdbc.query(select(scope)+" WHERE "+f.sql()+" AND s.id IN ("+String.join(",",Collections.nCopies(nearby.hits().size(),"?"))+")",(rs,n)->row(scope,rs),args.toArray());
        var byId=new HashMap<String,Row>();rows.forEach(r->byId.put(r.id(),r));
        var items=nearby.hits().stream().filter(h->byId.containsKey(h.id())).map(h->new NearbyModels.Item<>(byId.get(h.id()),h.meters(),h.longitude(),h.latitude(),h.coordinateSystem())).toList();
        return new NearbyModels.Page<>(total,items,nearby.nextCursor(),origin);
    }
    @Override
    public List<AddressCandidate> punchCandidates(Map<String,StoreScope> scopes, PunchStoreReferences.Point point) {
        if (scopes.isEmpty() || !point.eligible()) return List.of();
        var visibility = new StringJoiner(" OR ");
        var args = new ArrayList<Object>();
        double x = point.longitude().doubleValue(), y = point.latitude().doubleValue();
        // 只取索引窗口内的候选，WGS84 原点预留转换余量，最终按同一坐标系精算。
        double dx = 0.001 / Math.max(0.000001, Math.cos(Math.toRadians(Math.min(90, Math.abs(y) + 0.001))));
        args.addAll(List.of(scopes.values().iterator().next().access().tenantId(), Timestamp.from(point.receivedAt()),
                x-dx,x+dx,y-0.001,y+0.001,x-dx-0.02,x+dx+0.02,y-0.021,y+0.021));
        scopes.forEach((view,scope)->{
            var visible = filter(scope,new Query(view,null,null,null,null,null,null,null,null,null,null,1),false);
            String active = ("MINE".equals(view) || "TEAM".equals(view)) ? """
                    AND EXISTS (SELECT 1 FROM crm_store_ownership o WHERE o.tenant_id=q.tenant_id
                        AND o.id=q.current_ownership_id AND o.store_id=q.store_id AND o.ended_at IS NULL
                        AND o.started_at<=UTC_TIMESTAMP(6) AND (o.hold_reason IS NOT NULL OR
                         (o.deadline_at>UTC_TIMESTAMP(6) AND q.deadline_at>UTC_TIMESTAMP(6))))
                    """ : "";
            visibility.add("(" + visible.sql() + " " + active + ")");
            args.addAll(visible.args());
        });
        var candidates = jdbc.query("""
                SELECT s.name,s.address,s.longitude,s.latitude,s.coordinate_system
                FROM crm_store_master s FORCE INDEX(ix_store_map_coordinates)
                STRAIGHT_JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                WHERE s.tenant_id=? AND s.created_at<=?
                  AND ((s.coordinate_system='GCJ02' AND s.longitude BETWEEN ? AND ? AND s.latitude BETWEEN ? AND ?)
                    OR (s.coordinate_system='WGS84' AND s.longitude BETWEEN ? AND ? AND s.latitude BETWEEN ? AND ?))
                  AND s.record_status='ACTIVE' AND q.record_status='ACTIVE'
                  AND s.business_status IN ('OPEN','UNKNOWN') AND q.business_status IN ('OPEN','UNKNOWN')
                  AND TRIM(s.name)<>'' AND TRIM(s.address)<>'' AND (s.longitude<>0 OR s.latitude<>0)
                  AND (""" + visibility + ") LIMIT 257",
                (rs,n)->new AddressCandidate(rs.getString(1),rs.getString(2),rs.getBigDecimal(3),rs.getBigDecimal(4),rs.getString(5)),
                args.toArray());
        // 候选被截断时不能无依据地选一家。
        return candidates.size() > 256 ? List.of() : candidates;
    }

    private static final String LOCATED="s.longitude BETWEEN -180 AND 180 AND s.latitude BETWEEN -90 AND 90 AND s.coordinate_system IN ('GCJ02','WGS84')";
    private record MapStats(long total,long located,MapBounds bounds) {}

    @Override
    @Transactional(readOnly=true)
    public MapResult map(StoreScope scope,Query query,Set<String> typeCodes,MapWindow window) {
        var f=filter(scope,query,false,typeCodes);
        var stats=mapStats(scope,f);
        double zoom=window.zoom()==null?4:window.zoom();
        String level=zoom<7?"PROVINCE":zoom<10?"PREFECTURE":zoom<13?"COUNTY":"STORE";
        if(stats.located()==0)return new MapResult(stats.total(),0,0,null,List.of(),level);
        if(!"STORE".equals(level))return administrativeMap(scope,f,stats,window,level);
        return streetMap(scope, f, stats, window);
    }
    private MapResult administrativeMap(StoreScope scope,Filter filter,MapStats stats,MapWindow window,String level) {
        var data=queryCache.read(scope.access().tenantId(), "map-area-"+level, mapKey(scope,filter,level), 30,
                new tools.jackson.core.type.TypeReference<MapResult>() {},
                () -> loadAdministrativeMap(scope,filter,stats,window,level));
        var points=data.points().stream().filter(p -> intersects(p.bounds(),window)).toList();
        return new MapResult(data.total(),data.located(),points.stream().mapToLong(MapPoint::count).sum(),data.bounds(),points,level);
    }
    private MapResult loadAdministrativeMap(StoreScope scope,Filter filter,MapStats stats,MapWindow window,String level) {
        // 先按完整授权/筛选范围汇总，再裁剪区域；不能用视野先裁剪门店而改变同一区域的数字。
        String area=switch(level) {
            case "PROVINCE" -> "q.province_code";
            case "PREFECTURE" -> "COALESCE(q.city_code,q.county_code,q.admin_area_code)";
            default -> "COALESCE(q.county_code,q.city_code,q.admin_area_code)";
        };
        String sql="SELECT "+area+" AS area_code,COUNT(*) AS amount,"
                +"SUM(q.pool_type='PRIVATE') AS private_count,SUM(q.cooperation_status='COOPERATED') AS cooperated_count,"
                +"AVG(CASE WHEN "+LOCATED+" AND s.coordinate_system='GCJ02' THEN s.longitude END) AS gcj_lng,"
                +"AVG(CASE WHEN "+LOCATED+" AND s.coordinate_system='GCJ02' THEN s.latitude END) AS gcj_lat,"
                +"AVG(CASE WHEN "+LOCATED+" AND s.coordinate_system='WGS84' THEN s.longitude END) AS gps_lng,"
                +"AVG(CASE WHEN "+LOCATED+" AND s.coordinate_system='WGS84' THEN s.latitude END) AS gps_lat,"
                +"MIN(CASE WHEN "+LOCATED+" THEN s.longitude END) AS west,MAX(CASE WHEN "+LOCATED+" THEN s.longitude END) AS east,"
                +"MIN(CASE WHEN "+LOCATED+" THEN s.latitude END) AS south,MAX(CASE WHEN "+LOCATED+" THEN s.latitude END) AS north"
                +FROM+" WHERE "+filter.sql()+" GROUP BY area_code HAVING west IS NOT NULL ORDER BY area_code";
        var points=jdbc.query(sql,(rs,n)->{
            String code=rs.getString("area_code");var node=scope.nodes().get(code);
            boolean gcj=rs.getObject("gcj_lng")!=null;
            // 标记采用本区门店分布中心；不同坐标系不混算，也不冒充行政驻地。
            return new MapPoint("AREA:"+code,null,node==null?code:node.name(),
                    rs.getDouble(gcj?"gcj_lng":"gps_lng"),rs.getDouble(gcj?"gcj_lat":"gps_lat"),gcj?"GCJ02":"WGS84",
                    rs.getLong("amount"),rs.getLong("private_count"),rs.getLong("cooperated_count"),
                    new MapBounds(rs.getDouble("west"),rs.getDouble("south"),rs.getDouble("east"),rs.getDouble("north")),
                    code,node==null?level:node.level());
        },filter.args().toArray());
        return new MapResult(stats.total(),stats.located(),points.stream().mapToLong(MapPoint::count).sum(),stats.bounds(),points,level);
    }
    private static Filter mapFilter(Filter base,MapWindow window,String coordinateSystem) {
        var args=new ArrayList<>(base.args());var sql=new StringBuilder(base.sql()).append(" AND ").append(LOCATED);
        if(coordinateSystem!=null)condition(sql,args,"s.coordinate_system",coordinateSystem);
        if(window.west()!=null) {
            // 浏览器视野为 GCJ02；GPS 数据在边界额外取 0.02 度，转换后由地图裁剪，避免遗漏边缘门店。
            // 点击聚合查看成员时传入原始坐标系及精确边界，不扩展范围。
            String margin=coordinateSystem==null?"CASE WHEN s.coordinate_system='WGS84' THEN 0.02 ELSE 0 END":"0";
            sql.append(" AND s.longitude BETWEEN ?-"+margin+" AND ?+"+margin+" AND s.latitude BETWEEN ?-"+margin+" AND ?+"+margin);
            args.add(window.west());args.add(window.east());args.add(window.south());args.add(window.north());
        }
        return new Filter(sql.toString(),args);
    }
    @Override
    @Transactional(readOnly=true)
    public Page mapStores(StoreScope scope,Query query,Set<String> typeCodes,MapWindow window,String coordinateSystem) {
        return queryCache.read(scope.access().tenantId(), "map-stores", Arrays.asList(
                scope.access(), scope.catalog().version(), scope.departmentMembers(), query,
                new TreeSet<>(typeCodes), window, coordinateSystem), 10,
                new tools.jackson.core.type.TypeReference<>() {},
                () -> loadMapStores(scope,query,typeCodes,window,coordinateSystem));
    }
    private Page loadMapStores(StoreScope scope,Query query,Set<String> typeCodes,MapWindow window,String coordinateSystem) {
        var totalFilter=mapFilter(filter(scope,query,false,typeCodes),window,coordinateSystem);
        long total=queryCache.read(scope.access().tenantId(), "store-count", mapKey(scope,totalFilter,"count"), 10,
                new tools.jackson.core.type.TypeReference<Long>() {}, () -> Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*)"+FROM+" WHERE "+totalFilter.sql(),Long.class,totalFilter.args().toArray())));
        var f=mapFilter(filter(scope,query,true,typeCodes),window,coordinateSystem);
        var args=new ArrayList<Object>();args.add(scope.access().employeeId());args.addAll(f.args());args.add(query.size()+1);
        var rows=jdbc.query(select(scope)+" WHERE "+f.sql()+" ORDER BY q.store_id DESC LIMIT ?",(rs,n)->row(scope,rs),args.toArray());
        boolean more=rows.size()>query.size();var items=more?rows.subList(0,query.size()):rows;
        return new Page(total,List.copyOf(items),more?items.getLast().id():null);
    }
    @Override
    @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public Snapshot snapshot(String id,String view,List<StoreScope> scopes) {
        var scope=scopes.getFirst();
        var args=new ArrayList<Object>();
        args.add(scope.access().tenantId());args.add(id);args.add(scope.catalog().version());
        var sql=new StringBuilder("""
                SELECT q.store_id,s.revision,q.revision,q.current_ownership_id,current_o.revision,
                       s.admin_area_version,q.geo_region_code,current_o.started_at,current_o.department_id_at_start,
                       q.owner_employee_id,s.admin_area_code,q.pool_type,s.record_status
                """).append(FROM).append("""
                WHERE q.tenant_id=? AND q.store_id=? AND q.admin_area_version=?
                  AND s.admin_area_version=q.admin_area_version AND s.admin_area_code=q.admin_area_code
                  AND s.record_status=q.record_status AND
                  ((q.current_ownership_id IS NULL AND q.owner_employee_id IS NULL AND q.pool_type='PUBLIC')
                    OR (current_o.store_id=q.store_id AND current_o.ended_at IS NULL AND q.pool_type='PRIVATE'
                        AND current_o.owner_employee_id=q.owner_employee_id AND current_o.revision=q.ownership_revision))
                """);
        if(!"ALL".equals(view))sql.append(" AND q.record_status='ACTIVE'");
        sql.append(switch(view){
            case "PUBLIC" -> " AND q.pool_type='PUBLIC' AND q.business_status IN ('UNKNOWN','OPEN')";
            case "MINE" -> {args.add(scope.access().employeeId());yield " AND q.pool_type='PRIVATE' AND q.owner_employee_id=?";}
            case "TEAM" -> " AND q.pool_type='PRIVATE'";
            case "COOPERATED" -> " AND q.cooperation_status='COOPERATED'";
            case "ALL" -> "";
            default -> throw new AuthorizationDeniedException("store-not-visible");
        });
        for(var authority:scopes){
            var condition=StoreScopeSql.compile(authority);
            sql.append(" AND (").append(condition.sql()).append(")");
            args.addAll(condition.args());
        }
        return jdbc.query(sql.toString(),(rs,n)->new Snapshot(rs.getString(1),rs.getString(2),rs.getString(3),
                rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),instant(rs,"started_at"),
                rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12),rs.getString(13)),args.toArray())
                .stream().findFirst().orElseThrow(()->new AuthorizationDeniedException("store-not-visible"));
    }
    @Override
    public Row detail(StoreScope scope,String id) {
        String view=switch(scope.access().action()){case "crm:pool:public-read"->"PUBLIC";case "crm:pool:private-read"->"MINE";case "crm:pool:team-read"->"TEAM";case "crm:store:cooperation-read"->"COOPERATED";default->"ALL";};
        if(Set.of("crm:store:library-read","crm:store:history-read").contains(scope.access().action()))return archiveDetail(scope,id);
        return scopedDetail(scope,id,new Query(view,null,null,null,null,null,null,null,null,null,null,20));
    }
    private Row scopedDetail(StoreScope scope,String id,Query q) {
        var f=filter(scope,q,false);var args=new ArrayList<Object>();args.add(scope.access().employeeId());args.addAll(f.args());args.add(id);
        var rows=jdbc.query(select(scope)+" WHERE "+f.sql()+" AND q.store_id=?",(rs,n)->row(scope,rs),args.toArray());
        if(rows.isEmpty())throw new AuthorizationDeniedException("store-not-visible");return rows.getFirst();
    }
    private static String claimBlocked(StoreScope scope, ResultSet rs, Instant cooldown) throws SQLException {
        if (!"ACTIVE".equals(rs.getString("record_status"))) return "门店档案非正常状态，不能认领";
        if (Set.of("TEMP_CLOSED","CLOSED").contains(rs.getString("business_status"))) return "门店已停业或暂停营业，不能认领";
        if (!"PUBLIC".equals(rs.getString("pool_type"))) return "门店已被认领";
        if (scope.access().employeeId() == null) return "账号尚未关联有效员工";
        if (cooldown != null && cooldown.isAfter(Instant.now())) return "本人冷却中";
        if (rs.getBigDecimal("longitude") == null || rs.getBigDecimal("latitude") == null
                || "PENDING_COUNTY".equals(rs.getString("area_resolution"))) return "门店资料待完善";
        return null;
    }
    private static PublicCard publicCard(StoreScope scope, ResultSet rs) throws SQLException {
        var nodes = scope.nodes();
        var province = nodes.get(Objects.toString(rs.getString("province_code"), ""));
        var city = nodes.get(Objects.toString(rs.getString("city_code"), ""));
        var county = nodes.get(Objects.toString(rs.getString("county_code"), ""));
        var cooldown = instant(rs, "cooldown_until");
        return new PublicCard(rs.getLong("summary_revision"), rs.getString("business_status"), cooldown,
                claimBlocked(scope, rs, cooldown), province == null ? null : province.name(),
                city == null ? null : city.name(), county == null ? null : county.name());
    }
    private Row row(StoreScope scope,ResultSet rs)throws SQLException {
        var card = publicCard(scope, rs);
        String ownerId=rs.getString("owner_employee_id");
        String ownerName=Objects.equals(ownerId,scope.access().employeeId())?scope.access().employeeName():rs.getString("owner_employee_code");
        return new Row(rs.getString("id"),rs.getString("name"),rs.getString("address"),rs.getString("public_phone"),rs.getString("store_type_code"),rs.getString("primary_poi"),instant(rs,"created_at"),rs.getString("created_by"),instant(rs,"updated_at"),rs.getString("updated_by"),rs.getString("admin_area_code"),
                card.provinceName(),card.cityName(),card.countyName(),
                rs.getString("geo_region_code"),rs.getBigDecimal("longitude"),rs.getBigDecimal("latitude"),rs.getString("coordinate_system"),rs.getString("record_status"),rs.getString("pool_type"),ownerId,ownerName,
                rs.getString("cooperation_status"),rs.getString("customer_tier"),rs.getString("tier_unrated_reason"),rs.getString("effective_activity"),rs.getString("potential_level"),
                instant(rs,"last_visit_at"),instant(rs,"last_order_at"),rs.getString("phase"),instant(rs,"deadline_at"),card.cooldownUntil(),card.claimBlockedReason(),card.revision(),rs.getString("current_ownership_id"),rs.getString("hold_reason"),instant(rs,"hold_until"),rs.getObject("valid_visit_count")==null?null:rs.getLong("valid_visit_count"),card.businessStatus(),rs.getString("business_status_reason"),instant(rs,"first_cooperated_at"),instant(rs,"last_submitted_visit_at"),rs.getString("last_submitted_visit_status"),rs.getLong("total_visit_count"),instant(rs,"latest_visit_at"),
                rs.getString("revision"),rs.getString("summary_revision"),rs.getString("live_revision"),scope.access().version(),rs.getString("display_source"));
    }
    private static Instant instant(ResultSet rs,String name)throws SQLException {Timestamp t=rs.getTimestamp(name);return t==null?null:t.toInstant();}
    private void lock(StoreScope scope,String id) {
        var rows=jdbc.queryForList("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",Long.class,scope.access().tenantId(),id);
        if(rows.isEmpty())throw new AuthorizationDeniedException("store-not-visible");
    }
    private StorePoolPolicyModels.Policy requiredPolicy(String tenant) {
        var policy=currentPolicy(tenant);
        if(policy==null)throw new StateConflictException("客户保护规则尚未配置，请联系管理员发布规则");
        return policy;
    }
    @Override public StorePoolPolicyModels.Policy currentPolicy(String tenant) {
        // The applicable version is checked live; only immutable version content is cached.
        var ids=jdbc.queryForList("SELECT id FROM crm_pool_policy WHERE tenant_id=? AND status_code='PUBLISHED' AND effective_from<=UTC_TIMESTAMP(6) ORDER BY effective_from DESC,id DESC LIMIT 1",String.class,tenant);
        if(ids.isEmpty())return null;
        return queryCache.read(tenant,"pool-policy",ids.getFirst(),3600,new tools.jackson.core.type.TypeReference<>(){},
                ()->jdbc.queryForObject("SELECT * FROM crm_pool_policy WHERE tenant_id=? AND id=?",this::policyRow,tenant,ids.getFirst()));
    }
    private StorePoolPolicyModels.Policy policyRow(ResultSet r,int n)throws SQLException {
        return new StorePoolPolicyModels.Policy(r.getString("id"),r.getInt("policy_version"),r.getInt("first_visit_hours"),r.getInt("followup_days"),r.getInt("cooperating_days"),r.getInt("return_cooldown_hours"),r.getInt("activity_days"),r.getInt("due_soon_hours"),r.getString("description"),instant(r,"published_at"),r.getString("published_by"));
    }
    @Override public List<StorePoolPolicyModels.Policy> policyHistory(String tenant) {
        return jdbc.query("SELECT * FROM crm_pool_policy WHERE tenant_id=? AND status_code='PUBLISHED' ORDER BY policy_version DESC LIMIT 100",this::policyRow,tenant);
    }
    @Override
    @Transactional
    public void claim(StoreScope scope,String id,Claim command) {
        queryCache.changed(scope.access().tenantId());
        lock(scope,id);
        var previous=jdbc.queryForList("SELECT store_id,owner_employee_id FROM crm_store_ownership WHERE tenant_id=? AND request_id=?",scope.access().tenantId(),command.requestId());
        if(!previous.isEmpty()) {
            var p=previous.getFirst();if(id.equals(p.get("store_id").toString())&&scope.access().employeeId().equals(p.get("owner_employee_id").toString()))return;
            throw new StateConflictException("请求标识已被其他认领使用");
        }
        var current=detail(scope,id);
        if(current.revision()!=command.revision())throw new StateConflictException("门店状态已变化，请刷新后重试");
        if(current.claimBlockedReason()!=null)throw new StateConflictException(current.claimBlockedReason());
        var policy=requiredPolicy(scope.access().tenantId());long ownership=IdWorker.getId();Instant now=Instant.now();
        Instant deadline=now.plusSeconds(policy.firstVisitHours()*3600L);
        jdbc.update("INSERT INTO crm_store_ownership(id,tenant_id,store_id,owner_employee_id,department_id_at_start,acquire_type,started_at,policy_id,phase,deadline_at,request_id,created_at,updated_at,created_by,updated_by) VALUES(?,?,?,?,?,'CLAIM',?,?,'FIRST_VISIT',?,?,?,?,?,?)",
                ownership,scope.access().tenantId(),id,scope.access().employeeId(),scope.access().departmentId(),Timestamp.from(now),policy.id(),Timestamp.from(deadline),command.requestId(),Timestamp.from(now),Timestamp.from(now),scope.access().userId(),scope.access().userId());
        jdbc.update("UPDATE crm_store_summary SET current_ownership_id=?,owner_employee_id=?,owner_employee_code=?,ownership_revision=1,phase='FIRST_VISIT',deadline_at=?,revision=revision+1,updated_at=? WHERE tenant_id=? AND store_id=?",
                ownership,scope.access().employeeId(),scope.access().employeeCode(),Timestamp.from(deadline),Timestamp.from(now),scope.access().tenantId(),id);
        event(scope,id,ownership,"OWNERSHIP",ownership,"CLAIMED",command.requestId(),null);
    }
    @Override
    @Transactional
    public void release(StoreScope scope,String id,Release command) {
        queryCache.changed(scope.access().tenantId());
        lock(scope,id);var current=detail(scope,id);
        if(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_event WHERE tenant_id=? AND request_id=? AND event_type='RELEASED' AND store_id=? AND actor_user_id=?",Integer.class,scope.access().tenantId(),command.requestId(),id,scope.access().userId())>0)return;
        if(current.revision()!=command.revision())throw new StateConflictException("门店状态已变化，请刷新后重试");
        boolean handover="crm:pool:team-read".equals(scope.access().action()) && scope.access().permissions().contains("crm:store:manage");
        if(handover && jdbc.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND ownership_id=? AND status_code='IN_PROGRESS' AND checked_out_at IS NULL",
                Integer.class,scope.access().tenantId(),current.currentOwnershipId())>0)
            throw new StateConflictException("销售正在拜访，结束后再交接");
        if(!handover && !Objects.equals(current.ownerEmployeeId(),scope.access().employeeId()))throw new AuthorizationDeniedException("store-current-owner");
        var rows=jdbc.queryForList("SELECT o.id,p.return_cooldown_hours FROM crm_store_ownership o JOIN crm_pool_policy p ON p.tenant_id=o.tenant_id AND p.id=o.policy_id WHERE o.tenant_id=? AND o.store_id=? AND o.ended_at IS NULL FOR UPDATE",scope.access().tenantId(),id);
        if(rows.size()!=1)throw new StateConflictException("当前归属已变化");
        var o=rows.getFirst();long ownership=((Number)o.get("id")).longValue();Instant now=Instant.now();
        jdbc.update("UPDATE crm_store_ownership SET ended_at=?,end_reason=?,cooldown_until=?,updated_at=?,updated_by=?,revision=revision+1 WHERE tenant_id=? AND id=?",
                Timestamp.from(now),handover?"TEAM_HANDOVER":"VOLUNTARY_RETURN",Timestamp.from(now.plusSeconds(((Number)o.get("return_cooldown_hours")).longValue()*3600)),Timestamp.from(now),scope.access().userId(),scope.access().tenantId(),ownership);
        jdbc.update("UPDATE crm_store_summary SET current_ownership_id=NULL,owner_employee_id=NULL,owner_employee_code=NULL,ownership_revision=NULL,phase=NULL,deadline_at=NULL,revision=revision+1,updated_at=? WHERE tenant_id=? AND store_id=?",Timestamp.from(now),scope.access().tenantId(),id);
        event(scope,id,ownership,"OWNERSHIP",ownership,"RELEASED",command.requestId(),command.reason());
    }
    @Override
    public List<Ownership> ownerships(StoreScope scope,String id) {
        detail(scope,id);
        return jdbc.query("SELECT id,owner_employee_id,acquire_type,phase,started_at,ended_at,end_reason,deadline_at FROM crm_store_ownership WHERE tenant_id=? AND store_id=? ORDER BY started_at DESC,id DESC LIMIT 100",
                (rs,n)->new Ownership(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),instant(rs,"started_at"),instant(rs,"ended_at"),rs.getString(7),instant(rs,"deadline_at")),scope.access().tenantId(),id);
    }
    @Override
    @Transactional(readOnly=true)
    public LeadPage leads(StoreScope scope,boolean review,int page,int size,String keyword,String status) {
        var codes=scope.catalog().nodes().stream().filter(n->review ? scope.permitsReviewArea(n.code()) : scope.permitsArea(n.code())).map(n->n.code()).toList();
        if(codes.isEmpty())return new LeadPage(0,List.of(),page,size);
        var args=new ArrayList<Object>();args.add(scope.access().tenantId());args.add(scope.catalog().version());args.addAll(codes);
        var where=new StringBuilder("tenant_id=? AND proposed_admin_area_version=? AND proposed_admin_area_code IN (")
                .append(String.join(",",Collections.nCopies(codes.size(),"?"))).append(')');
        if(review) reviewFilter(scope,"",where,args);
        else {where.append(" AND created_by=?");args.add(scope.access().userId());}
        condition(where,args,"status_code",review?"PENDING_REVIEW":status);
        if(keyword!=null&&!keyword.isBlank()) {
            String pattern="%"+keyword.strip().replace("!","!!").replace("%","!%").replace("_","!_")+"%";
            where.append(" AND (proposed_name LIKE ? ESCAPE '!' OR proposed_address LIKE ? ESCAPE '!')");
            args.add(pattern);args.add(pattern);
        }
        long total=Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE "+where,Long.class,args.toArray()));
        args.add(size);args.add(((long)page-1)*size);
        var items=jdbc.query("SELECT * FROM crm_store_lead WHERE "+where+(review ? " ORDER BY submitted_at,id" : " ORDER BY submitted_at DESC,id DESC")+" LIMIT ? OFFSET ?",(rs,n)->lead(rs),args.toArray());
        return new LeadPage(total,List.copyOf(items),page,size);
    }
    private static void reviewFilter(StoreScope scope, String prefix, StringBuilder where, List<Object> args) {
        var allowed = new ArrayList<String>();
        var access = scope.access();
        for (var grant : access.grants()) {
            if ("ALL".equals(grant.ownerScope())) {
                if (grant.national()) allowed.add("1=1");
                else {
                    var areas = scope.catalog().nodes().stream().filter(n -> scope.inside(n.code(),grant.areas())).map(n -> n.code()).toList();
                    if (!areas.isEmpty()) {
                        allowed.add(prefix+"proposed_admin_area_code IN ("+String.join(",",Collections.nCopies(areas.size(),"?"))+")");
                        args.addAll(areas);
                    }
                }
            } else if ("DEPARTMENT".equals(grant.ownerScope()) && !grant.departmentIds().isEmpty()) {
                allowed.add(prefix+"submitter_department_id IN ("+String.join(",",Collections.nCopies(grant.departmentIds().size(),"?"))+")");
                args.addAll(grant.departmentIds());
            }
        }
        where.append(" AND (").append(allowed.isEmpty() ? "1=0" : String.join(" OR ",allowed)).append(")");
        where.append(" AND ").append(prefix).append("created_by<>?"); args.add(access.userId());
        if (access.employeeId()!=null) {
            where.append(" AND (").append(prefix).append("submitter_employee_id IS NULL OR ").append(prefix).append("submitter_employee_id<>?)");
            args.add(access.employeeId());
        }
    }

    private Lead reviewerLead(StoreScope scope,String id) {
        var args = new ArrayList<Object>(List.of(scope.access().tenantId(),id,scope.catalog().version()));
        var where = new StringBuilder("tenant_id=? AND id=? AND proposed_admin_area_version=?");
        reviewFilter(scope,"",where,args);
        var rows = jdbc.query("SELECT * FROM crm_store_lead WHERE "+where,(rs,n)->lead(rs),args.toArray());
        if (rows.isEmpty() || !scope.permitsReviewArea(rows.getFirst().areaCode())) throw new AuthorizationDeniedException("lead-review-scope");
        return rows.getFirst();
    }
    private static final String ADMISSION = """
            CASE WHEN e.event_type<>'APPROVED' OR e.store_id IS NULL THEN NULL
                 WHEN e.actor_user_id='STORE_AUTO_REVIEW' THEN 'CREATED'
                 WHEN JSON_EXTRACT(e.after_data,'$.command.approve')=TRUE THEN
                   CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.command.existingStoreId'))=CAST(e.store_id AS CHAR) THEN 'LINKED'
                        WHEN COALESCE(JSON_TYPE(JSON_EXTRACT(e.after_data,'$.command.existingStoreId')),'NULL')='NULL' THEN 'CREATED'
                        ELSE 'UNKNOWN' END
                 ELSE 'UNKNOWN' END
            """;
    @Override @Transactional(readOnly=true)
    public ReviewHistory reviewHistory(StoreScope scope,ReviewFilter filter) {
        var areas=scope.catalog().nodes().stream().filter(n->scope.permitsReviewArea(n.code())).map(n->n.code()).toList();
        if(areas.isEmpty())return new ReviewHistory(0,List.of(),List.of(),List.of());
        var args=new ArrayList<Object>();
        args.add(scope.access().tenantId());args.add(scope.catalog().version());args.addAll(areas);
        var where=new StringBuilder("""
                FROM crm_store_lead l JOIN crm_store_event e ON e.tenant_id=l.tenant_id AND e.object_type='LEAD' AND e.object_id=l.id
                WHERE e.event_type IN ('APPROVED','REJECTED','APPROVAL_REVOKED') AND l.tenant_id=?
                AND l.proposed_admin_area_version=? AND l.proposed_admin_area_code IN (
                """).append(String.join(",",Collections.nCopies(areas.size(),"?"))).append(')');
        reviewFilter(scope,"l.",where,args);
        var people=jdbc.queryForList("SELECT DISTINCT l.created_by,e.actor_user_id "+where,args.toArray());
        var submitters=new TreeSet<String>();var reviewers=new TreeSet<String>();
        for(var row:people){submitters.add((String)row.get("created_by"));reviewers.add((String)row.get("actor_user_id"));}
        condition(where,args,"l.created_by",filter.submitter());
        condition(where,args,"e.actor_user_id",filter.reviewer());
        condition(where,args,"e.event_type",filter.status());
        if(filter.keyword()!=null && !filter.keyword().isBlank()){
            where.append(" AND (LOCATE(?,l.proposed_name)>0 OR LOCATE(?,l.proposed_address)>0)");
            args.add(filter.keyword().strip());args.add(filter.keyword().strip());
        }
        var zone=java.time.ZoneId.of("Asia/Shanghai");
        if(filter.from()!=null){where.append(" AND e.occurred_at>=?");args.add(Timestamp.from(filter.from().atStartOfDay(zone).toInstant()));}
        if(filter.through()!=null){where.append(" AND e.occurred_at<?");args.add(Timestamp.from(filter.through().plusDays(1).atStartOfDay(zone).toInstant()));}
        long total=jdbc.queryForObject("SELECT COUNT(*) "+where,Long.class,args.toArray());
        args.add(filter.size());args.add((long)(filter.page()-1)*filter.size());
        String select="""
                SELECT l.*,e.id AS event_id,e.event_type,e.actor_user_id,e.occurred_at,e.reason,e.store_id,
                (l.status_code='APPROVED' AND e.event_type='APPROVED' AND l.result_store_id=e.store_id
                    AND NOT EXISTS(SELECT 1 FROM crm_store_event later WHERE later.tenant_id=l.tenant_id
                    AND later.object_type='LEAD' AND later.object_id=l.id AND (later.occurred_at,later.id)>(e.occurred_at,e.id))) current_approval,
                """;
        var rows=jdbc.query(select+ADMISSION+" AS admission "+where+" ORDER BY e.occurred_at DESC,e.id DESC LIMIT ? OFFSET ?",
                (rs,n)->new ReviewEntry(rs.getString("event_id"),rs.getString("event_type"),rs.getString("actor_user_id"),
                        instant(rs,"occurred_at"),rs.getString("reason"),rs.getString("admission"),rs.getString("store_id"),
                        rs.getBoolean("current_approval"),lead(rs)),args.toArray());
        return new ReviewHistory(total,rows,List.copyOf(submitters),List.copyOf(reviewers));
    }
    @Override @Transactional(readOnly=true)
    public List<Event> leadEvents(StoreScope scope,String id) {
        var row=visibleLead(scope,id);
        if(!"crm:lead:review".equals(scope.access().action()) && !scope.access().userId().equals(row.submitterUserId()))
            throw new AuthorizationDeniedException("lead-owner");
        return jdbc.query("""
                SELECT * FROM crm_store_event WHERE tenant_id=? AND object_type='LEAD' AND object_id=?
                ORDER BY occurred_at,id
                """,(rs,n)->new Event(rs.getString("id"),rs.getString("event_type"),rs.getString("actor_user_id"),
                instant(rs,"occurred_at"),null,null,rs.getString("reason")),scope.access().tenantId(),id);
    }
    private Lead visibleLead(StoreScope scope,String id) {
        if ("crm:lead:review".equals(scope.access().action())) return reviewerLead(scope,id);
        var rows=jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=? AND proposed_admin_area_version=?",
                (rs,n)->lead(rs),scope.access().tenantId(),id,scope.catalog().version());
        if(rows.isEmpty() || !scope.permitsArea(rows.getFirst().areaCode()))throw new AuthorizationDeniedException("lead-area");
        return rows.getFirst();
    }
    private Lead lead(ResultSet rs)throws SQLException {
        return new Lead(rs.getString("id"),rs.getString("proposed_name"),rs.getString("proposed_address"),rs.getString("proposed_admin_area_code"),rs.getBigDecimal("proposed_longitude"),rs.getBigDecimal("proposed_latitude"),rs.getString("status_code"),instant(rs,"submitted_at"),instant(rs,"reviewed_at"),rs.getString("review_reason"),rs.getString("result_store_id"),rs.getLong("revision"),rs.getString("proposed_public_phone"),rs.getString("proposed_store_type_code"),rs.getString("proposed_coordinate_system"),rs.getString("created_by"),rs.getString("reviewer_user_id"),rs.getString("storefront_photo_request_id") != null,null,null,rs.getBoolean("location_pending"));
    }
    @Override public boolean mapCheckRedundant(StoreScope scope,LeadCommand c,String leadId) {
        String tenant=scope.access().tenantId(), actor=scope.access().userId();
        // 只提示本人的已处理请求或待核验原单，不返回任何资料，也不取代持锁后的幂等校验。
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_store_event
                    WHERE tenant_id=? AND request_id=? AND event_seq=1 AND actor_user_id=? AND object_type='LEAD')
                    OR EXISTS(SELECT 1 FROM crm_store_lead
                    WHERE tenant_id=? AND id=? AND created_by=? AND location_pending=TRUE)
                """,Boolean.class,tenant,c.requestId(),actor,tenant,leadId,actor));
    }

    @Override @Transactional
    public Lead submit(StoreScope scope,LeadCommand c, StorefrontPhoto photo, StorefrontRecognition.Result sign, LeadMapCheck map) {
        admissionLock(scope);
        var prior=jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND request_id=?",(rs,n)->lead(rs),scope.access().tenantId(),c.requestId());
        if(!prior.isEmpty()) {
            int owned=jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE tenant_id=? AND request_id=? AND created_by=? AND proposed_name=? AND proposed_address=? AND proposed_admin_area_code=? AND proposed_longitude=ROUND(?,7) AND proposed_latitude=ROUND(?,7) AND proposed_public_phone<=>? AND proposed_store_type_code<=>? AND proposed_coordinate_system=?",Integer.class,scope.access().tenantId(),c.requestId(),scope.access().userId(),c.name().strip(),c.address().strip(),c.areaCode(),c.longitude(),c.latitude(),c.publicPhone(),c.storeTypeCode(),c.coordinateSystem());
            if(owned!=1 || prior.getFirst().locationPending()!=c.locationPending())throw new StateConflictException("请求标识已用于其他提报");
            String originalPoi = jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(after_data,'$.selectedPoi')) FROM crm_store_event WHERE tenant_id=? AND request_id=? AND event_type='SUBMITTED'",String.class,scope.access().tenantId(),c.requestId());
            if (!Objects.equals(originalPoi,c.amapPoiId())) throw new StateConflictException("同一请求的地图门店已变化");
            verifyPhotoReplay(scope,prior.getFirst().id(),c.requestId(),photo);
            return prior.getFirst();
        }
        validateSign(sign, photo != null, requiresHumanReview(c,map));
        pendingDuplicate(scope,c.areaCode(),c.name(),c.address(),null);
        long id=IdWorker.getId();Instant now=Instant.now();
        jdbc.update("INSERT INTO crm_store_lead(id,tenant_id,request_type,proposed_name,proposed_address,proposed_admin_area_code,proposed_admin_area_version,proposed_longitude,proposed_latitude,proposed_coordinate_system,proposed_public_phone,proposed_store_type_code,submitter_employee_id,status_code,submitted_at,request_id,created_at,updated_at,created_by,updated_by) VALUES(?,?,'CREATE_STORE',?,?,?,?,?,?,?,?,?,?,'PENDING_REVIEW',?,?,?,?,?,?)",
                id,scope.access().tenantId(),c.name().strip(),c.address().strip(),c.areaCode(),scope.catalog().version(),c.longitude(),c.latitude(),c.coordinateSystem(),c.publicPhone(),c.storeTypeCode(),scope.access().employeeId(),Timestamp.from(now),c.requestId(),Timestamp.from(now),Timestamp.from(now),scope.access().userId(),scope.access().userId());
        jdbc.update("UPDATE crm_store_lead SET submitter_department_id=?, location_pending=? WHERE tenant_id=? AND id=?",
                scope.access().departmentId(), c.locationPending(), scope.access().tenantId(), id);
        savePhoto(scope,Long.toString(id),c.requestId(),photo);
        event(scope,null,null,"LEAD",id,"SUBMITTED",c.requestId(),null);
        if (c.amapPoiId()!=null) jdbc.update("UPDATE crm_store_event SET after_data=JSON_OBJECT('selectedPoi',?) WHERE tenant_id=? AND request_id=? AND event_type='SUBMITTED'",c.amapPoiId(),scope.access().tenantId(),c.requestId());
        assessLead(scope,Long.toString(id),c,sign,map,false);
        return jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=?",(rs,n)->lead(rs),scope.access().tenantId(),id).getFirst();
    }
    private static boolean requiresHumanReview(LeadCommand command, LeadMapCheck map) {
        return command.locationPending() || (command.amapPoiId()==null && map.conflict() && map.match()==null);
    }
    private static void validateSign(StorefrontRecognition.Result sign, boolean hasPhoto, boolean manual) {
        if (!hasPhoto)
            throw new com.rigour.shared.core.exception.RequestValidationException(StorefrontRecognition.Result.missingPhoto().reason());
        if (sign == null || sign.decision() == null)
            throw new com.rigour.shared.core.exception.RequestValidationException("未取得门头识别结果，请保留照片后重试");
        if (sign.decision() == StorefrontRecognition.Decision.INVALID_NAME || (!manual && sign.decision() == StorefrontRecognition.Decision.UNAVAILABLE))
            throw new com.rigour.shared.core.exception.RequestValidationException(sign.reason());
    }

    private static final String AUTOMATIC_REVIEWER = "STORE_AUTO_REVIEW";

    // The caller already holds the tenant admission lock. OCR happens before this transaction.
    private void assessLead(StoreScope scope, String id, LeadCommand c, StorefrontRecognition.Result sign, LeadMapCheck map, boolean corrected) {
        String tenant = scope.access().tenantId();
        String reason;
        String state = "PENDING_REVIEW";
        String reviewer = AUTOMATIC_REVIEWER;
        Long result = null;
        Long duplicateId = null;
        var poi = map.match();
        var matches = jdbc.queryForList("""
                SELECT s.id,s.admin_area_code,s.record_status,s.business_status,q.pool_type,q.owner_employee_id,
                    EXISTS(SELECT 1 FROM crm_store_identity i WHERE i.store_id=s.id AND i.tenant_id=s.tenant_id
                        AND i.provider_code='AMAP' AND i.identity_scope='CN' AND i.external_id=? AND i.status_code<>'ACTIVE') retired
                FROM crm_store_master s LEFT JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                WHERE s.tenant_id=? AND (s.dedup_key=
                """ + KEY + """
                 OR s.id IN (SELECT store_id FROM crm_store_identity WHERE tenant_id=? AND provider_code='AMAP'
                    AND identity_scope='CN' AND external_id=?)) LIMIT 2
                """, poi==null?null:poi.id(),tenant,c.areaCode(),c.name(),c.address(),tenant,poi==null?null:poi.id());
        boolean mismatch = sign.decision() == StorefrontRecognition.Decision.MISMATCH;
        if (c.locationPending()) {
            reason = "手动提报，请人工核验地区、详细地址和坐标";
            if (!matches.isEmpty() || possibleDuplicate(scope,c)) reason += "，有疑似重复门店";
            if (sign.decision() != StorefrontRecognition.Decision.MATCH) reason += "，请复核门头";
        } else if (matches.size() == 1 && ((Number)matches.getFirst().get("retired")).intValue()==0 && !map.conflict() && !mismatch) {
            var row = matches.getFirst();
            state = "REJECTED";
            reason = scope.permitsArea((String)row.get("admin_area_code")) ? duplicateGuidance(scope,row)
                    : "该门店已经存在，当前不可作业";
            duplicateId = ((Number)row.get("id")).longValue();
        } else if (!matches.isEmpty() || possibleDuplicate(scope,c)) {
            reason = "名录中有疑似重复档案，请人工核对名称、地址及位置";
        } else if (map.conflict() || mismatch) {
            reason = mismatch ? sign.reason() + "，请人工核对门头和门店" : map.reason();
        } else if (sign.decision() != StorefrontRecognition.Decision.MATCH &&
                !(corrected && poi != null && poi.id().equals(c.amapPoiId()))) {
            reason = sign.reason() + (corrected ? "，补证后仍未核实，已转人工" : "，请原单补拍或选择地图上的准确门店");
            if (!corrected) { state = "REJECTED"; reviewer = Lead.SIGN_CHECKER; }
        } else if (poi == null || !LeadMapCheck.detailedAddress(c.address(),c.name())) {
            reason = (poi==null ? map.reason() : "详细门牌或分店信息不足")
                    + (corrected ? "，补证后仍未核实，已转人工" : "，请原单确认地图门店或补充详细门牌");
            if (!corrected) { state = "REJECTED"; reviewer = Lead.SIGN_CHECKER; }
        } else {
            result = createStore(scope,proposal(c),AUTOMATIC_REVIEWER,"MANUAL");
            bindPoi(scope,Long.toString(result),poi.id());
            state = "APPROVED";
            reason = "自动核验v2：" + map.reason() + (sign.decision() == StorefrontRecognition.Decision.MATCH
                    ? "，门头相符" : "，原单补证选点已复核") + "，名录查重通过，已进入公海";
        }
        if ("PENDING_REVIEW".equals(state)) {
            jdbc.update("UPDATE crm_store_lead SET review_reason=? WHERE tenant_id=? AND id=?", reason,tenant,id);
            return;
        }
        jdbc.update("""
                UPDATE crm_store_lead SET status_code=?,review_reason=?,reviewed_at=UTC_TIMESTAMP(6),
                reviewer_user_id=?,updated_by=?,updated_at=UTC_TIMESTAMP(6),revision=revision+1,result_store_id=?,duplicate_store_id=?
                WHERE tenant_id=? AND id=?
                """,state,reason,reviewer,reviewer,result,duplicateId,tenant,id);
        long eventId=IdWorker.getId();
        jdbc.update("""
                INSERT INTO crm_store_event(id,tenant_id,store_id,object_type,object_id,event_type,actor_user_id,
                occurred_at,request_id,event_seq,reason) VALUES(?,?,?,'LEAD',?,?,?,UTC_TIMESTAMP(6),?,1,?)
                """,eventId,tenant,result,id,state,reviewer,UUID.randomUUID().toString(),reason);
        if (result!=null) jdbc.update("""
                UPDATE crm_store_event SET after_data=JSON_OBJECT('rule','AMAP_SIGN_V2','poiId',?,
                    'poiName',?,'poiAddress',?,'poiArea',?,'poiLongitude',?,'poiLatitude',?,'signDecision',?) WHERE tenant_id=? AND id=?
                """,poi.id(),poi.name(),poi.address(),poi.areaCode(),poi.longitude(),poi.latitude(),sign.decision().name(),tenant,eventId);
        queryCache.changed(tenant);
    }

    private static final java.util.regex.Pattern NON_BRANCH_TAG = java.util.regex.Pattern.compile(
            "(?:24小时|24h|全天|自助|无人|棋牌|台球|桌球|斯诺克|暂停|停业|歇业|闭店|营业|装修|新装|筹备|试营|开业|升级|搬迁|迁址|原名|优惠|团购|特惠)");
    private static final java.util.regex.Pattern FLOOR_ONLY_TAG = java.util.regex.Pattern.compile(
            "^(?:负?[0-9一二三四五六七八九十]+(?:楼|层|f|室|号|铺|栋|幢|座|单元)|b[0-9]+)+$");
    private static final java.util.regex.Pattern DISTINCT_BRANCH_SUFFIX = java.util.regex.Pattern.compile(
            ".+(?:分店|旗舰店|直营店|总店|广场|中心|大厦|商场|百货|mall|天地|店|城|街|路|区|园|厦|村|镇|港|湾|荟|里|汇|府)$");
    private static final java.util.regex.Pattern TRAILING_FLOOR_OR_UNIT = java.util.regex.Pattern.compile(
            "(?:负?[0-9一二三四五六七八九十]+(?:楼|层|f)|b[0-9]+|[0-9a-z-]+(?:室|号铺|铺|号房|房|单元))+$");

    private boolean possibleDuplicate(StoreScope scope, LeadCommand c) {
        // 先按同精确地址或同括号前缀查出本区活跃候选，再在 Java 侧精确区分真分店与经营/楼层补充。
        var candidates = jdbc.queryForList("""
                SELECT name, address FROM crm_store_master
                WHERE tenant_id=? AND record_status NOT IN ('MERGED','DELETED') AND admin_area_code=? AND (
                    REGEXP_REPLACE(address,'[[:space:]　]','')=REGEXP_REPLACE(?,'[[:space:]　]','')
                    OR (REGEXP_REPLACE(LOWER(SUBSTRING_INDEX(REPLACE(name,'（','('),'(',1)),'[[:space:]　]','')<>''
                        AND REGEXP_REPLACE(LOWER(SUBSTRING_INDEX(REPLACE(name,'（','('),'(',1)),'[[:space:]　]','')
                          =REGEXP_REPLACE(LOWER(SUBSTRING_INDEX(REPLACE(?,'（','('),'(',1)),'[[:space:]　]',''))
                )
                """, scope.access().tenantId(), c.areaCode(), c.address(), c.name());
        for (var row : candidates) {
            if (isPossibleDuplicate(Objects.toString(row.get("name"), ""), Objects.toString(row.get("address"), ""),
                    c.name(), c.address())) {
                return true;
            }
        }
        return false;
    }

    static boolean isPossibleDuplicate(String existingName, String existingAddress,
                                       String candidateName, String candidateAddress) {
        String nameA = LeadMapCheck.normalized(existingName);
        String nameB = LeadMapCheck.normalized(candidateName);
        String addrA = LeadMapCheck.normalized(existingAddress);
        String addrB = LeadMapCheck.normalized(candidateAddress);
        if (!addrA.isEmpty() && addrA.equals(addrB)) return true;
        if (!nameA.isEmpty() && nameA.equals(nameB)) return true;
        String baseA = baseStoreName(nameA);
        String baseB = baseStoreName(nameB);
        if (baseA.isEmpty() || !baseA.equals(baseB)) return false;
        String tagA = trailingBracketTag(nameA);
        String tagB = trailingBracketTag(nameB);
        // 仅当双方均带明确不同的分店/地标括号，且剥离楼层/室号后的街道门牌确实不同，才视为不同分店放行。
        if (!isDistinctBranchTag(tagA) || !isDistinctBranchTag(tagB) || tagA.equals(tagB)) return true;
        String baseAddrA = stripFloorOrUnit(addrA);
        String baseAddrB = stripFloorOrUnit(addrB);
        if (baseAddrA.isEmpty() || baseAddrB.isEmpty()) return true;
        if (baseAddrA.equals(baseAddrB) || baseAddrA.startsWith(baseAddrB) || baseAddrB.startsWith(baseAddrA)) return true;
        return false;
    }

    private static String baseStoreName(String normalizedName) {
        int idx = normalizedName.indexOf('(');
        return idx < 0 ? normalizedName : normalizedName.substring(0, idx);
    }

    private static String trailingBracketTag(String normalizedName) {
        int open = normalizedName.indexOf('(');
        int close = normalizedName.indexOf(')', open + 1);
        if (open < 0 || close <= open + 1 || close != normalizedName.length() - 1) return "";
        return normalizedName.substring(open + 1, close);
    }

    private static boolean isDistinctBranchTag(String tag) {
        if (tag.length() < 2 || tag.length() > 20) return false;
        if (Set.of("新店", "老店", "本店", "分店").contains(tag)) return false;
        if (NON_BRANCH_TAG.matcher(tag).find() || FLOOR_ONLY_TAG.matcher(tag).matches()) return false;
        return DISTINCT_BRANCH_SUFFIX.matcher(tag).matches();
    }

    private static String stripFloorOrUnit(String normalizedAddress) {
        if (normalizedAddress.isEmpty()) return "";
        String stripped = TRAILING_FLOOR_OR_UNIT.matcher(normalizedAddress).replaceFirst("");
        return stripped.isEmpty() ? normalizedAddress : stripped;
    }

    @Override public String duplicateStoreForSubmitter(StoreScope scope,String leadId) {
        return jdbc.queryForList("SELECT duplicate_store_id FROM crm_store_lead WHERE tenant_id=? AND id=? AND created_by=? AND duplicate_store_id IS NOT NULL",
                String.class,scope.access().tenantId(),leadId,scope.access().userId()).stream().findFirst().orElse(null);
    }

    @Override public String visibleDuplicateOwnerCode(StoreScope scope,String leadId) {
        if (!Set.of("crm:pool:team-read","crm:store:library-read").contains(scope.access().action())) return null;
        var allowed = StoreScopeSql.compile(scope);
        var args = new ArrayList<Object>(List.of(scope.access().tenantId(),leadId,scope.access().userId(),scope.catalog().version()));
        args.addAll(allowed.args());
        return jdbc.query("""
                SELECT q.owner_employee_code FROM crm_store_lead l JOIN crm_store_summary q
                  ON q.tenant_id=l.tenant_id AND q.store_id=l.duplicate_store_id
                WHERE l.tenant_id=? AND l.id=? AND l.created_by=? AND q.admin_area_version=?
                  AND q.record_status='ACTIVE' AND q.pool_type='PRIVATE' AND q.owner_employee_code IS NOT NULL AND
                """ + allowed.sql(), (rs,n)->rs.getString(1),args.toArray()).stream().findFirst().orElse(null);
    }

    private String duplicateGuidance(StoreScope scope, Map<String,Object> row) {
        String prefix = "该门店已经存在。";
        if (!"ACTIVE".equals(row.get("record_status")) || !Set.of("UNKNOWN","OPEN").contains(String.valueOf(row.get("business_status"))))
            return prefix + "原档案当前不可作业，请联系管理员核实。";
        if ("PRIVATE".equals(row.get("pool_type")))
            return prefix + (Objects.equals(scope.access().employeeId(),Objects.toString(row.get("owner_employee_id"),""))
                    ? "已在你的私海，请从我的客户进入原门店。" : "该门店已由其他业务员认领，当前不可作业。");
        if ("PUBLIC".equals(row.get("pool_type")) && scope.access().permissions().contains("crm:pool:public-read"))
            return prefix + "请到公海查看原门店，符合认领条件后即可认领。";
        return prefix + "请联系有权限的管理员核对原档案。";
    }

    private void savePhoto(StoreScope scope, String id, String request, StorefrontPhoto photo) {
        if (photo == null) return; // A correction without a new photo keeps the existing one.
        String tenant = scope.access().tenantId();
        jdbc.update("INSERT INTO crm_store_lead_photo(tenant_id,lead_id,request_id,media_type,content) VALUES(?,?,?,?,?)",
                tenant, id, request, photo.mediaType(), photo.bytes());
        jdbc.update("UPDATE crm_store_lead SET storefront_photo_request_id=? WHERE tenant_id=? AND id=?", request, tenant, id);
    }

    private void verifyPhotoReplay(StoreScope scope, String id, String request, StorefrontPhoto photo) {
        var stored = jdbc.query("SELECT content FROM crm_store_lead_photo WHERE tenant_id=? AND lead_id=? AND request_id=?",
                (rs,n) -> rs.getBytes(1), scope.access().tenantId(), id, request);
        if (stored.isEmpty() ? photo != null : photo == null || !Arrays.equals(stored.getFirst(), photo.bytes()))
            throw new StateConflictException("同一提报请求的门头照片已变化");
    }

    @Override @Transactional(readOnly=true)
    public StorefrontPhoto storefrontPhoto(StoreScope scope, String id) {
        String tenant = scope.access().tenantId();
        var lead = visibleLead(scope,id);
        if (!"crm:lead:review".equals(scope.access().action()) && !scope.access().userId().equals(lead.submitterUserId()))
            throw new AuthorizationDeniedException("lead-not-visible");
        return jdbc.query("""
                SELECT p.media_type,p.content FROM crm_store_lead l JOIN crm_store_lead_photo p
                  ON p.tenant_id=l.tenant_id AND p.lead_id=l.id AND p.request_id=l.storefront_photo_request_id
                WHERE l.tenant_id=? AND l.id=?
                """, (rs,n) -> new StorefrontPhoto(rs.getString(1),rs.getBytes(2)), tenant,id)
                .stream().findFirst().orElse(null);
    }

    // All admissions and identity edits acquire the same tenant lock before reading duplicates.
    // Existing duplicates are retained for later verification, never silently merged by migration.
    private void admissionLock(StoreScope scope) {
        // A write first avoids a stale REPEATABLE_READ snapshot after waiting for this lock.
        // Keep this guard separate from ownership policy/FK locks to avoid reverse lock order
        // with concurrent claim, return and closure operations holding a store row lock.
        jdbc.update("INSERT INTO crm_store_admission_guard(tenant_id) VALUES(?) ON DUPLICATE KEY UPDATE tenant_id=tenant_id",scope.access().tenantId());
    }
    private static final String KEY="UNHEX(SHA2(CONCAT_WS('|',?,REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(?,'（','('),'）',')'))), '[[:space:]　]', ''),REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(?,'（','('),'）',')'))), '[[:space:]　]', '')),256))";
    private void duplicate(StoreScope scope,String name,String address,String area,String excludeId) {
        int count=jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=? AND dedup_key="+KEY+" AND (? IS NULL OR id<>?)",Integer.class,scope.access().tenantId(),area,name,address,excludeId,excludeId);
        if(count>0)throw new StateConflictException("商家库中已存在该门店（含私海、停业和归档记录），请使用原档案或联系管理员核验");
    }
    private static final String SUSPECTED_SQL="SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=? AND admin_area_code=? AND record_status NOT IN ('MERGED','DELETED') AND REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(name,'（','('),'）',')'))), '[[:space:]　]', '')=REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(?,'（','('),'）',')'))), '[[:space:]　]', '')";
    private boolean suspected(StoreScope scope,String name,String area) {
        return jdbc.queryForObject(SUSPECTED_SQL,Integer.class,scope.access().tenantId(),area,name)>0;
    }
    private void pendingDuplicate(StoreScope scope,String area,String name,String address,String excludeId) {
        int count=jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_lead WHERE tenant_id=? AND status_code='PENDING_REVIEW' AND proposed_admin_area_code=? AND REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(proposed_name,'（','('),'）',')'))), '[[:space:]　]', '')=REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(?,'（','('),'）',')'))), '[[:space:]　]', '') AND REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(proposed_address,'（','('),'）',')'))), '[[:space:]　]', '')=REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(?,'（','('),'）',')'))), '[[:space:]　]', '') AND (? IS NULL OR id<>?)",Integer.class,scope.access().tenantId(),area,name,address,excludeId,excludeId);
        if(count>0)throw new StateConflictException("该门店已有待审核提报，请等待审核或联系管理员");
    }
    @Override @Transactional(readOnly=true)
    public List<SearchMatch> similarStores(StoreScope scope, String areaCode, List<String> names) {
        if (names.isEmpty() || !scope.permitsArea(areaCode)
                || !scope.access().permissions().contains("crm:pool:public-read")) return List.of();
        var args=new ArrayList<Object>();
        Collections.addAll(args,scope.access().tenantId(),scope.catalog().version(),areaCode);
        var clauses=new StringJoiner(" OR ","(",")");
        for (String name : names) {
            clauses.add("LOCATE(?,REGEXP_REPLACE(s.name,'[[:space:]　·•]',''))>0");
            args.add(name);
        }
        // 只查所选区县、可见、可认领的公海档案。地址、其他人的私海和待审核线索不参与名称匹配。
        return jdbc.query("""
                SELECT s.id,s.name,s.address,%s AS creation_source
                FROM crm_store_master s JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                WHERE s.tenant_id=? AND s.admin_area_version=? AND s.admin_area_code=?
                  AND s.record_status='ACTIVE' AND s.business_status IN ('OPEN','UNKNOWN') AND q.pool_type='PUBLIC'
                  AND %s ORDER BY s.name,s.address,s.id
                """.formatted(ORIGIN,clauses),(rs,n)->new SearchMatch(rs.getString("name"),rs.getString("address"),
                        areaCode,"PUBLIC",rs.getString("id"),null,null,null,rs.getString("creation_source")),args.toArray());
    }

    @Override public List<StoreMatch> lookup(StoreScope scope,String keyword,String areaCode) {
        var f=filter(scope,all(),false);var args=new ArrayList<Object>();args.add(scope.access().employeeId());args.addAll(f.args());
        var codes=scope.catalog().nodes().stream().filter(n->scope.permitsArea(n.code())&&scope.ancestry(n.code()).stream().anyMatch(a->areaCode.equals(a.code()))).map(n->n.code()).toList();
        if(codes.isEmpty())return List.of();args.addAll(codes);
        String match=publicNameMatch(keyword,args);
        // Intake permission must not become a private-customer browsing permission.
        String ownerLimit="";
        if("crm:lead:create".equals(scope.access().action())) {
            ownerLimit=" AND (q.pool_type='PUBLIC' OR q.owner_employee_id=?)";args.add(scope.access().employeeId());
        }
        Collections.addAll(args,keyword,keyword);
        return jdbc.query(select(scope)+" WHERE "+f.sql()+" AND q.admin_area_code IN ("+String.join(",",Collections.nCopies(codes.size(),"?"))+") AND "+match+ownerLimit+" ORDER BY (s.name=?) DESC,(LOCATE(?,s.name)>0) DESC,q.store_id DESC LIMIT 20",(rs,n)->{
            var r=row(scope,rs);
            return new StoreMatch(r.id(),r.name(),r.address(),r.areaCode(),r.provinceName(),r.cityName(),r.countyName(),r.recordStatus(),r.businessStatus(),r.poolType(),r.creationSource());
        },args.toArray());
    }
    @Override @Transactional(readOnly=true)
    public List<SearchMatch> companySearch(StoreScope scope, String keyword, String areaCode, int page, boolean recent) {
        var codes = scope.catalog().nodes().stream().filter(n -> scope.permitsArea(n.code()))
                .filter(n -> areaCode.isEmpty() || scope.ancestry(n.code()).stream().anyMatch(a -> areaCode.equals(a.code())))
                .map(n -> n.code()).toList();
        if (codes.isEmpty()) return List.of();
        String areas = String.join(",", Collections.nCopies(codes.size(), "?"));
        var args = new ArrayList<Object>();
        String tenant = scope.access().tenantId();
        Collections.addAll(args, tenant, scope.access().employeeId());
        Collections.addAll(args, tenant, scope.catalog().version()); args.addAll(codes);
        String nameMatch = publicNameMatch(keyword,args);
        Collections.addAll(args, tenant, scope.catalog().version()); args.addAll(codes);
        String pendingMatch=directoryMatch(keyword,"l.proposed_name","l.proposed_address",false,args);
        Collections.addAll(args, keyword, keyword, (page - 1L) * 20);
        // Include held accounts even without an AMAP identity. Held stores expose an ownership summary without granting detail access.
        String sql = """
                SELECT m.*, (SELECT MAX(c.cooldown_until) FROM crm_store_ownership c
                    WHERE c.tenant_id=? AND c.store_id=m.id AND c.owner_employee_id=? AND m.pool_type='PUBLIC') cooldown_until FROM (
                  SELECT s.id,s.name,s.address,s.admin_area_code area,q.pool_type,q.owner_employee_id,
                    s.record_status,s.business_status,q.owner_employee_code,o.deadline_at,o.hold_reason,
                    (SELECT MIN(i.external_id) FROM crm_store_identity i WHERE i.tenant_id=s.tenant_id AND i.store_id=s.id
                      AND i.provider_code='AMAP' AND i.identity_scope='CN' AND i.status_code='ACTIVE') poi,
                    CASE WHEN q.pool_type='PUBLIC' THEN (SELECT MAX(prev.ended_at) FROM crm_store_ownership prev
                      WHERE prev.tenant_id=s.tenant_id AND prev.store_id=s.id) END released_at,%s AS creation_source,
                    s.longitude,s.latitude,s.coordinate_system,s.area_resolution,q.revision summary_revision,
                    q.province_code,q.city_code,q.county_code
                  FROM crm_store_master s LEFT JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                  LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.id=q.current_ownership_id AND o.store_id=q.store_id AND o.ended_at IS NULL
                  WHERE s.tenant_id=? AND s.admin_area_version=? AND s.admin_area_code IN (%s)
                    AND s.record_status NOT IN ('MERGED','DELETED') AND %s
                  UNION ALL
                  SELECT l.id,l.proposed_name,l.proposed_address,l.proposed_admin_area_code,'PENDING',NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,'MANUAL',
                    NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL
                  FROM crm_store_lead l WHERE l.tenant_id=? AND l.proposed_admin_area_version=? AND l.proposed_admin_area_code IN (%s)
                    AND l.status_code='PENDING_REVIEW' AND %s
                ) m %s ORDER BY (m.name=?) DESC,(LOCATE(?,m.name)>0) DESC,m.released_at DESC,m.name,m.address,m.pool_type,m.id LIMIT 20 OFFSET ?
                """.formatted(ORIGIN, areas, nameMatch, areas, pendingMatch, recent ? "WHERE m.pool_type='PUBLIC' AND m.released_at>=UTC_TIMESTAMP(6)-INTERVAL 7 DAY AND m.record_status='ACTIVE' AND m.business_status IN ('OPEN','UNKNOWN')" : "");
        var access = scope.access();
        return jdbc.query(sql,(rs,n) -> {
            String pool = rs.getString("pool_type");
            String state = "UNAVAILABLE";
            if ("PENDING".equals(pool)) state = "PENDING";
            else if ("ACTIVE".equals(rs.getString("record_status"))) {
                if ("PRIVATE".equals(pool)) {
                    String holder = rs.getString("owner_employee_id");
                    if (holder != null && !holder.equals(access.employeeId())) state = "HELD";
                    else if (holder != null && access.permissions().contains("crm:pool:private-read")) state = "MINE";
                } else if ("PUBLIC".equals(pool) && access.permissions().contains("crm:pool:public-read")
                        && Set.of("OPEN","UNKNOWN").contains(Objects.toString(rs.getString("business_status"),""))) state = "PUBLIC";
            }
            String id = Set.of("PUBLIC","MINE").contains(state) ? rs.getString("id") : null;
            Location location = null;
            if (id != null) {
                var lng = rs.getBigDecimal("longitude");
                var lat = rs.getBigDecimal("latitude");
                var system = rs.getString("coordinate_system");
                if (lng != null && lat != null && Math.abs(lng.doubleValue()) <= 180 && Math.abs(lat.doubleValue()) <= 90
                        && (lng.signum() != 0 || lat.signum() != 0) && ("GCJ02".equals(system) || "WGS84".equals(system))) {
                    location = new Location(rs.getString("area"), lng, lat, system);
                }
            }
            var card = "PUBLIC".equals(state) ? publicCard(scope, rs) : null;
            return new SearchMatch(rs.getString("name"),rs.getString("address"),rs.getString("area"),state,id,rs.getString("poi"),
                    "HELD".equals(state) ? new PrivateOwnership(rs.getString("owner_employee_code"),null,instant(rs,"deadline_at"),rs.getString("hold_reason")) : null, "PUBLIC".equals(state)?instant(rs,"released_at"):null,rs.getString("creation_source"),location, card);
        },args.toArray());
    }

    // 同一路址在不同地图中可能带省、市、区前缀。保留门牌、楼层和分店词，按原有去重索引逐项精确查找。
    private static String mapKeys(StoreScope scope, Poi poi, List<Object> args) {
        var path=scope.ancestry(poi.areaCode()).reversed().stream()
                .filter(n -> Set.of("PROVINCE","PREFECTURE","COUNTY").contains(n.level()))
                .map(n -> n.name()).distinct().limit(3).toList();
        var street=LeadMapCheck.normalized(poi.address());
        for (String name : path) {
            var prefix=LeadMapCheck.normalized(name);
            if (!prefix.isEmpty() && street.startsWith(prefix) && street.length()>prefix.length())
                street=street.substring(prefix.length());
        }
        var variants=new LinkedHashSet<String>();
        variants.add(street);
        for (var name : path.reversed()) {
            for (String suffix : List.copyOf(variants)) variants.add(name + suffix);
        }
        variants.add(poi.address());
        for (String address : variants) Collections.addAll(args,poi.areaCode(),poi.name(),address);
        return " IN ("+String.join(",",Collections.nCopies(variants.size(),KEY))+")";
    }
    @Override public List<IntakeCandidate> intakeCandidates(StoreScope scope,List<Poi> pois) {
        if(pois.isEmpty())return List.of();
        var selects=new ArrayList<String>();var args=new ArrayList<Object>();
        String tenant=scope.access().tenantId();
        // 地图准入只按已核实的外部身份及完整门店信息查重，不因同名分店或同楼门店进入人工审核。
        for(int index=0;index<pois.size();index++) {
            var poi=pois.get(index);
            Collections.addAll(args,index,poi.provider(),poi.id());
            args.add(tenant);
            String keys=mapKeys(scope,poi,args);
            Collections.addAll(args,tenant,poi.provider(),poi.id(),tenant);
            selects.add("""
                    SELECT ? candidate_index,s.id,s.admin_area_code,s.admin_area_version,s.record_status,s.business_status,%s AS creation_source,
                           q.pool_type,q.owner_employee_id,q.owner_employee_code,
                           TIMESTAMPDIFF(SECOND,'1970-01-01',o.deadline_at) deadline_seconds,o.hold_reason,
                           EXISTS(SELECT 1 FROM crm_store_identity i WHERE i.tenant_id=s.tenant_id AND i.store_id=s.id
                              AND i.provider_code=? AND i.identity_scope='CN' AND i.external_id=? AND i.status_code<>'ACTIVE') retired
                    FROM (SELECT 1) input LEFT JOIN (
                        SELECT id FROM crm_store_master WHERE tenant_id=? AND dedup_key%s
                        UNION SELECT store_id id FROM crm_store_identity WHERE tenant_id=? AND provider_code=?
                            AND identity_scope='CN' AND external_id=?
                    ) matched ON 1=1
                    LEFT JOIN crm_store_master s ON s.id=matched.id AND s.tenant_id=?
                    LEFT JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                    LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.id=q.current_ownership_id
                        AND o.store_id=q.store_id AND o.ended_at IS NULL
                    """.formatted(ORIGIN,keys));
        }
        var rows=jdbc.queryForList(String.join(" UNION ALL ",selects),args.toArray());
        var result=new ArrayList<IntakeCandidate>();
        for(int index=0;index<pois.size();index++) {
            final int current=index;
            var matches=rows.stream().filter(r->((Number)r.get("candidate_index")).intValue()==current).toList();
            var row=matches.getFirst();String state="NEW";String id=null;
            if(row.get("id")!=null) {
                state="UNAVAILABLE";
                if(matches.size()==1 && ((Number)row.get("retired")).intValue()==0 && "ACTIVE".equals(row.get("record_status"))
                        && scope.catalog().version().equals(row.get("admin_area_version"))
                        && Set.of("UNKNOWN","OPEN").contains(String.valueOf(row.get("business_status"))) && scope.permitsArea((String)row.get("admin_area_code"))) {
                    if("PUBLIC".equals(row.get("pool_type"))&&scope.access().permissions().contains("crm:pool:public-read"))state="PUBLIC";
                    else if("PRIVATE".equals(row.get("pool_type"))&&scope.access().employeeId()!=null
                            &&scope.access().employeeId().equals(Objects.toString(row.get("owner_employee_id"),null))
                            &&scope.access().permissions().contains("crm:pool:private-read"))state="MINE";
                    else if("PRIVATE".equals(row.get("pool_type")) && row.get("owner_employee_id")!=null
                            && !Objects.equals(scope.access().employeeId(),row.get("owner_employee_id").toString()))state="HELD";
                    if("MINE".equals(state)||"PUBLIC".equals(state))id=row.get("id").toString();
                }
            }
            PrivateOwnership ownership=null;
            if ("HELD".equals(state)) {
                var seconds=(Number)row.get("deadline_seconds");
                ownership=new PrivateOwnership((String)row.get("owner_employee_code"),null,
                        seconds==null ? null : Instant.ofEpochSecond(seconds.longValue()),(String)row.get("hold_reason"));
            }
            result.add(new IntakeCandidate(pois.get(index),state,id,null,ownership,
                    id == null ? null : (String)row.get("creation_source")));
        }
        return result;
    }
    @Override public Lead lead(StoreScope scope,String id) {
        var rows=jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=? AND created_by=? AND proposed_admin_area_version=?",(rs,n)->lead(rs),scope.access().tenantId(),id,scope.access().userId(),scope.catalog().version());
        if(rows.isEmpty()||!scope.permitsArea(rows.getFirst().areaCode()))throw new AuthorizationDeniedException("lead-owner");
        return rows.getFirst();
    }
    @Override @Transactional(readOnly=true)
    public java.util.Optional<Admission> findAdmittedByRequest(StoreScope scope, AmapAdmission c) {
        String tenant = scope.access().tenantId();
        var previous = jdbc.queryForList("""
                SELECT e.store_id,e.actor_user_id,e.event_type,JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.poiId')) poi,
                       s.name,s.admin_area_code,s.admin_area_version,s.record_status
                FROM crm_store_event e JOIN crm_store_master s ON s.tenant_id=e.tenant_id AND s.id=e.store_id
                WHERE e.tenant_id=? AND e.request_id=? AND e.event_type IN ('AMAP_ADMITTED','TIANDITU_ADMITTED')
                """, tenant, c.requestId());
        if (previous.isEmpty()) return java.util.Optional.empty();
        var prior = previous.getFirst();
        if (!scope.access().userId().equals(prior.get("actor_user_id")) || !c.poiId().equals(prior.get("poi"))
                || !(c.provider()+"_ADMITTED").equals(prior.get("event_type"))) {
            throw new StateConflictException("请求标识已用于其他新增");
        }
        String areaCode = Objects.toString(prior.get("admin_area_code"), "");
        String areaVersion = Objects.toString(prior.get("admin_area_version"), "");
        if (!scope.catalog().version().equals(areaVersion) || !scope.permitsArea(areaCode)) {
            throw new AuthorizationDeniedException("admit-replay-area");
        }
        if (!"ACTIVE".equals(Objects.toString(prior.get("record_status"), ""))) {
            throw new StateConflictException("原门店档案状态已变化，当前不可复用");
        }
        return java.util.Optional.of(new Admission(prior.get("store_id").toString(), Objects.toString(prior.get("name"), "")));
    }
    @Override @Transactional public Admission admitCandidate(StoreScope scope,AmapAdmission c,Poi poi,String typeCode) {
        if (!Set.of("AMAP","TIANDITU").contains(c.provider()) || !c.provider().equals(poi.provider())
                || !c.poiId().equals(poi.id()))
            throw new StateConflictException("地图来源或门店信息已变更，请重新搜索");
        queryCache.changed(scope.access().tenantId());
        admissionLock(scope);
        var previous=findAdmittedByRequest(scope,c);
        if (previous.isPresent()) return previous.get();
        String tenant=scope.access().tenantId(), provider=poi.provider();
        if(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_identity WHERE tenant_id=? AND provider_code=? AND identity_scope='CN' AND external_id=?",Integer.class,tenant,provider,poi.id())>0)
            throw new StateConflictException("该地图 POI 已在商家库中，请重新搜索并使用原档案");
        var args=new ArrayList<Object>();
        args.add(tenant);
        String keys=mapKeys(scope,poi,args);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=? AND dedup_key"+keys,Integer.class,args.toArray())>0)
            throw new StateConflictException("该门店已在公司名录中，请重新搜索并使用原档案");
        var c1=new LeadCommand(c.requestId(),poi.name(),poi.address(),poi.areaCode(),poi.longitude(),poi.latitude(),poi.publicPhone(),typeCode,"GCJ02");
        // 待审提报不阻断已核实的地图门店。审核员后续仍须查重，避免重复新建。
        long id=createStore(scope,proposal(c1),scope.access().userId(),provider);
        bindPoi(scope,Long.toString(id),poi.id(),provider);
        String reason=("AMAP".equals(provider)?"高德地图":"天地图")+"搜索结果，地区权限及商家库查重通过，直接进入公海";
        event(scope,Long.toString(id),null,"STORE",id,provider+"_ADMITTED",c.requestId(),reason);
        jdbc.update("UPDATE crm_store_event SET after_data=JSON_OBJECT('poiId',?,'source',?) WHERE tenant_id=? AND request_id=? AND event_seq=1",
                poi.id(),provider+"_API",tenant,c.requestId());
        return new Admission(Long.toString(id),poi.name());
    }
    private Map<String,Object> proposal(LeadCommand c) {
        var data=new HashMap<String,Object>();data.put("proposed_name",c.name().strip());data.put("proposed_address",c.address().strip());data.put("proposed_admin_area_code",c.areaCode());
        data.put("proposed_longitude",c.longitude());data.put("proposed_latitude",c.latitude());data.put("proposed_coordinate_system",c.coordinateSystem());data.put("proposed_public_phone",c.publicPhone());data.put("proposed_store_type_code",c.storeTypeCode());return data;
    }
    @Override @Transactional public Lead resubmit(StoreScope scope,String id,Resubmit command, StorefrontPhoto photo, boolean removePhoto, StorefrontRecognition.Result sign, LeadMapCheck map) {
        admissionLock(scope);var c=command.proposal();
        var rows=jdbc.queryForList("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=? FOR UPDATE",scope.access().tenantId(),id);
        if(rows.isEmpty()||!scope.access().userId().equals(rows.getFirst().get("created_by")))throw new AuthorizationDeniedException("lead-owner");
        var old=rows.getFirst();
        if(!scope.permitsArea((String)old.get("proposed_admin_area_code")))throw new AuthorizationDeniedException("lead-area");
        Object submitted = removePhoto ? Map.of("revision", command.revision(), "proposal", c, "removeStorefrontPhoto", true) : command;
        if(replayed(scope,c.requestId(),"RESUBMITTED","LEAD",id,submitted)) {
            verifyPhotoReplay(scope,id,c.requestId(),photo);
            return jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=?",(rs,n)->lead(rs),scope.access().tenantId(),id).getFirst();
        }
        if(!"REJECTED".equals(old.get("status_code"))||((Number)old.get("revision")).longValue()!=command.revision())throw new StateConflictException("只有已退回的提报可以修改重提，请刷新");
        validateSign(sign, !removePhoto && (photo != null || old.get("storefront_photo_request_id") != null), requiresHumanReview(c,map));
        // 已进入地点人工核验流程的退回单，旧端即便丢弃标记，重提也不得变成自动建店。
        if (!c.locationPending() && jdbc.queryForObject(
                "SELECT location_pending FROM crm_store_lead WHERE tenant_id=? AND id=?",
                Boolean.class,scope.access().tenantId(),id)) {
            c = new LeadCommand(c.requestId(),c.name(),c.address(),c.areaCode(),c.longitude(),c.latitude(),
                    c.publicPhone(),c.storeTypeCode(),c.coordinateSystem(),null,true);
        }
        pendingDuplicate(scope,c.areaCode(),c.name(),c.address(),id);
        jdbc.update("UPDATE crm_store_lead SET location_pending=?,proposed_name=?,proposed_address=?,proposed_admin_area_code=?,proposed_admin_area_version=?,proposed_longitude=?,proposed_latitude=?,proposed_coordinate_system=?,proposed_public_phone=?,proposed_store_type_code=?,status_code='PENDING_REVIEW',submitted_at=UTC_TIMESTAMP(6),reviewed_at=NULL,reviewer_user_id=NULL,review_reason=NULL,duplicate_store_id=NULL,revision=revision+1,updated_at=UTC_TIMESTAMP(6),updated_by=? WHERE tenant_id=? AND id=?",c.locationPending(),c.name().strip(),c.address().strip(),c.areaCode(),scope.catalog().version(),c.longitude(),c.latitude(),c.coordinateSystem(),c.publicPhone(),c.storeTypeCode(),scope.access().userId(),scope.access().tenantId(),id);
        savePhoto(scope,id,c.requestId(),photo);
        event(scope,null,null,"LEAD",Long.parseLong(id),"RESUBMITTED",c.requestId(),"修改退回资料重新提报");
        rememberCommand(scope,c.requestId(),submitted);
        assessLead(scope,id,c,sign,map,true);
        return jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=?",(rs,n)->lead(rs),scope.access().tenantId(),id).getFirst();
    }
    @Override @Transactional
    public Lead requestStorefrontReview(StoreScope scope, String id, StorefrontReviewRequest command) {
        admissionLock(scope);
        Lead row = lead(scope, id);
        String eventType = "SIGN_REVIEW_REQUESTED";
        if (replayed(scope, command.requestId(), eventType, "LEAD", id, command)) return row;
        if (!row.isStorefrontReviewAvailable() || row.revision() != command.revision())
            throw new StateConflictException("这笔提报当前不能申请门头人工审核，请刷新");
        duplicate(scope,row.name(),row.address(),row.areaCode(),null);
        pendingDuplicate(scope,row.areaCode(),row.name(),row.address(),id);
        String reason = "销售申请门头人工审核。自动核验结果：" + row.reviewReason();
        jdbc.update("""
                UPDATE crm_store_lead SET status_code='PENDING_REVIEW',review_reason=?,reviewed_at=NULL,
                    reviewer_user_id=NULL,revision=revision+1,updated_at=UTC_TIMESTAMP(6),updated_by=?
                WHERE tenant_id=? AND id=?
                """, reason, scope.access().userId(), scope.access().tenantId(), id);
        event(scope,null,null,"LEAD",Long.parseLong(id),eventType,command.requestId(),reason);
        rememberCommand(scope,command.requestId(),command);
        return lead(scope, id);
    }

    @Override
    @Transactional
    public Lead review(StoreScope scope,String id,Review command) {
        queryCache.changed(scope.access().tenantId());
        admissionLock(scope);
        var rows=jdbc.queryForList("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=? FOR UPDATE",scope.access().tenantId(),id);
        if(rows.isEmpty())throw new AuthorizationDeniedException("lead-not-visible");var data=rows.getFirst();String area=(String)data.get("proposed_admin_area_code");
        reviewerLead(scope,id);
        if(replayed(scope,command.requestId(),command.approve()?"APPROVED":"REJECTED","LEAD",id,command))return jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=?",(rs,n)->lead(rs),scope.access().tenantId(),id).getFirst();
        if(!"PENDING_REVIEW".equals(data.get("status_code"))||((Number)data.get("revision")).longValue()!=command.revision())throw new StateConflictException("提报已被处理，请刷新");
        Long storeId=null;
        if(command.approve()) {
            if(command.existingStoreId()!=null) {
                // Only a visible, live company archive can be selected; history is never merged here.
                var existing=detail(scope,command.existingStoreId());
                if("MERGED".equals(existing.recordStatus()))throw new StateConflictException("请选择合并后的有效门店档案");
                storeId=Long.parseLong(existing.id());
            } else {
                duplicate(scope,(String)data.get("proposed_name"),(String)data.get("proposed_address"),area,null);
                if(!command.distinctConfirmed()&&suspected(scope,(String)data.get("proposed_name"),area))
                    throw new StateConflictException("存在疑似重复门店，请关联已有档案，或核验确为不同门店后确认");
                storeId=createStore(scope,data,scope.access().userId(),"MANUAL");
            }
        }
        jdbc.update("UPDATE crm_store_lead SET status_code=?,reviewed_at=UTC_TIMESTAMP(6),reviewer_user_id=?,review_reason=?,result_store_id=?,revision=revision+1,updated_at=UTC_TIMESTAMP(6),updated_by=? WHERE tenant_id=? AND id=?",
                command.approve()?"APPROVED":"REJECTED",scope.access().userId(),command.reason(),storeId,scope.access().userId(),scope.access().tenantId(),id);
        event(scope,storeId==null?null:storeId.toString(),null,"LEAD",Long.parseLong(id),command.approve()?"APPROVED":"REJECTED",command.requestId(),command.reason());
        rememberCommand(scope,command.requestId(),command);
        return jdbc.query("SELECT * FROM crm_store_lead WHERE tenant_id=? AND id=?",(rs,n)->lead(rs),scope.access().tenantId(),id).getFirst();
    }
    @Override @Transactional
    public void revokeReview(StoreScope scope,String id,String eventId,Correction c) {
        String tenant=scope.access().tenantId();
        admissionLock(scope);
        // Lock before the first snapshot read so a concurrent claim committed while waiting is visible.
        var ids=jdbc.queryForList("SELECT result_store_id FROM crm_store_lead WHERE tenant_id=? AND id=? FOR UPDATE",String.class,tenant,id);
        if(!ids.isEmpty() && ids.getFirst()!=null)lock(scope,ids.getFirst());
        var lead=visibleLead(scope,id);
        var payload=Map.of("eventId",eventId,"correction",c);
        if(replayed(scope,c.requestId(),"APPROVAL_REVOKED","LEAD",id,payload))return;
        if(!"APPROVED".equals(lead.status()) || lead.resultStoreId()==null || lead.revision()!=c.revision())
            throw new StateConflictException("提报已变化，请刷新后重新核对");
        var latest=jdbc.queryForList("SELECT e.id,e.store_id,"+ADMISSION+"""
                 AS admission FROM crm_store_event e WHERE tenant_id=? AND object_type='LEAD' AND object_id=?
                 ORDER BY occurred_at DESC,id DESC LIMIT 1
                """,tenant,id);
        if(latest.isEmpty() || !eventId.equals(String.valueOf(latest.getFirst().get("id")))
                || !lead.resultStoreId().equals(String.valueOf(latest.getFirst().get("store_id"))))
            throw new StateConflictException("所选记录已不是当前通过决定");
        String kind=Objects.toString(latest.getFirst().get("admission"),"UNKNOWN");
        if("CREATED".equals(kind)){
            Row row=archiveDetail(scope,lead.resultStoreId());
            if(!"DELETED".equals(row.recordStatus())){
                ensureUnused(scope,row,id);
                setArchiveState(scope,row,false,c.reason());
                // Undo only the unchanged identity that this specific approval created.
                jdbc.update("""
                        DELETE i FROM crm_store_identity i JOIN crm_store_event e ON e.tenant_id=i.tenant_id AND e.store_id=i.store_id
                        WHERE e.tenant_id=? AND e.id=? AND e.actor_user_id=? AND e.event_type='APPROVED'
                          AND JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.rule'))='AMAP_SIGN_V2'
                          AND i.provider_code='AMAP' AND i.identity_scope='CN' AND i.revision=1
                          AND i.external_id=JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.poiId'))
                        """,tenant,eventId,AUTOMATIC_REVIEWER);
            }
        } else if(!"LINKED".equals(kind))throw new StateConflictException("原记录缺少入库方式，请联系管理员核对");
        pendingDuplicate(scope,lead.areaCode(),lead.name(),lead.address(),id);
        jdbc.update("""
                UPDATE crm_store_lead SET status_code='PENDING_REVIEW',reviewer_user_id=NULL,reviewed_at=NULL,
                review_reason=?,result_store_id=NULL,revision=revision+1,updated_by=?,updated_at=UTC_TIMESTAMP(6)
                WHERE tenant_id=? AND id=?
                ""","撤销通过："+c.reason(),scope.access().userId(),tenant,id);
        event(scope,lead.resultStoreId(),null,"LEAD",Long.parseLong(id),"APPROVAL_REVOKED",c.requestId(),c.reason());
        rememberCommand(scope,c.requestId(),payload);
        queryCache.changed(tenant);
    }
    private Row archiveDetail(StoreScope scope,String id) {
        String status=jdbc.queryForList("SELECT record_status FROM crm_store_master WHERE tenant_id=? AND id=?",
                String.class,scope.access().tenantId(),id).stream().findFirst().orElseThrow(()->new AuthorizationDeniedException("store-not-visible"));
        return scopedDetail(scope,id,new Query("ALL",null,null,null,null,null,null,null,null,null,null,20,null,null,status,null,null));
    }
    @Override @Transactional(readOnly=true)
    public StoreImpact storeImpact(StoreScope scope,String id) {
        return impact(scope,archiveDetail(scope,id),null,false);
    }
    private StoreImpact impact(StoreScope scope,Row row,String originatingLead,boolean removing) {
        var uses=new ArrayList<String>();
        String tenant=scope.access().tenantId(),id=row.id();
        for(var entry:List.of(Map.entry("crm_store_ownership","客户归属"),Map.entry("crm_visit","拜访"),
                Map.entry("crm_store_order_fact","订单"),Map.entry("crm_store_order_request","订单受理"),
                Map.entry("crm_store_contact","门店联系人"),Map.entry("crm_store_business_progress","业务进展"))){
            long count=jdbc.queryForObject("SELECT COUNT(*) FROM "+entry.getKey()+" WHERE tenant_id=? AND store_id=?",Long.class,tenant,id);
            if(count>0)uses.add(entry.getValue()+" "+count+" 条");
        }
        // 尚无成交的账号仍会接收后续订单。删除或撤销提报时在门店锁内重读最新关系。
        if(!jdbc.queryForList("SELECT 1 FROM crm_source_store_link WHERE tenant_id=? AND store_id=?"
                +" AND status='ACTIVE' LIMIT 1"+(removing?" FOR SHARE":""),Integer.class,tenant,id).isEmpty())
            uses.add("已关联订货宝客户");
        boolean historical=Boolean.TRUE.equals(jdbc.queryForObject("SELECT historical_cooperation_confirmed FROM crm_store_master WHERE tenant_id=? AND id=?",
                Boolean.class,tenant,id));
        if(historical || row.lastOrderAt()!=null || row.firstCooperatedAt()!=null || "COOPERATED".equals(row.cooperationStatus()))
            uses.add("有成交或合作记录");
        if(row.lastVisitAt()!=null || row.validVisitCount()!=null && row.validVisitCount()>0)uses.add("有历史拜访统计");
        String referenceSql="SELECT COUNT(*) FROM crm_store_lead l WHERE l.tenant_id=? AND l.result_store_id=? AND ";
        int references;
        if(originatingLead!=null){
            references=jdbc.queryForObject(referenceSql+"l.id<>?",Integer.class,tenant,id,originatingLead);
        } else {
            // A store's own creation is expected. A different proposal linked to it is a dependency.
            String latestApproval="""
                     FROM crm_store_event e WHERE e.tenant_id=l.tenant_id AND e.object_type='LEAD'
                     AND e.object_id=l.id AND e.store_id=l.result_store_id AND e.event_type='APPROVED'
                     ORDER BY e.occurred_at DESC,e.id DESC LIMIT 1
                    """;
            references=jdbc.queryForObject(referenceSql+"COALESCE((SELECT "+ADMISSION+latestApproval+"),'UNKNOWN')<>'CREATED'",
                    Integer.class,tenant,id);
        }
        if(references>0)uses.add("关联提报 "+references+" 笔");
        int merged=jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_master WHERE tenant_id=? AND merged_into_store_id=?",Integer.class,tenant,id);
        if(merged>0)uses.add("已有门店合并至此");
        return new StoreImpact(List.copyOf(uses));
    }
    private void ensureUnused(StoreScope scope,Row row,String originatingLead) {
        if(!"ACTIVE".equals(row.recordStatus()))throw new StateConflictException("仅正常档案可以删除，请核对当前状态");
        var uses=impact(scope,row,originatingLead,true).business();
        if(!uses.isEmpty())throw new StateConflictException("需要管理员核对关联业务："+String.join("、",uses));
    }
    @Override @Transactional
    public void archive(StoreScope scope,String id,boolean restore,Correction c) {
        admissionLock(scope);lock(scope,id);
        var row=archiveDetail(scope,id);
        String action=restore?"STORE_RESTORED":"STORE_DELETED";
        if(replayed(scope,c.requestId(),action,"STORE",id,c))return;
        if(c.revision()!=row.revision())throw new StateConflictException("档案已变化，请刷新后重试");
        if(restore){
            if(!"DELETED".equals(row.recordStatus()))throw new StateConflictException("仅已删除的档案可以恢复");
            duplicate(scope,row.name(),row.address(),row.areaCode(),id);
        } else ensureUnused(scope,row,null);
        setArchiveState(scope,row,restore,c.reason());
        event(scope,id,null,"STORE",Long.parseLong(id),action,c.requestId(),c.reason());
        rememberCommand(scope,c.requestId(),c);
        queryCache.changed(scope.access().tenantId());
    }
    private void setArchiveState(StoreScope scope,Row row,boolean restore,String reason) {
        String state=restore?"ACTIVE":"DELETED";
        jdbc.update("""
                UPDATE crm_store_master SET record_status=?,status_reason=?,dedup_key=NULL,revision=revision+1,
                updated_by=?,updated_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND id=?
                """,state,reason,scope.access().userId(),scope.access().tenantId(),row.id());
        jdbc.update("UPDATE crm_store_summary SET record_status=?,revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND store_id=?",
                state,scope.access().tenantId(),row.id());
        if(restore)refreshDedupKey(scope,row.id());
    }
    private long createStore(StoreScope scope,Map<String,Object> data,String actor,String source) {
        long id=IdWorker.getId();String area=(String)data.get("proposed_admin_area_code");var chain=scope.ancestry(area);
        var province=chain.stream().filter(n->"PROVINCE".equals(n.level())).findFirst().orElseThrow();
        var city=chain.stream().filter(n->"PREFECTURE".equals(n.level())).findFirst().orElse(null);
        boolean county="COUNTY".equals(chain.getFirst().level());
        String cityCode=city!=null?city.code():Set.of("110000","120000","310000","500000").contains(province.code())?province.code():null;
        String resolution=county?"COUNTY":"LEGAL_CITY_LEAF";
        jdbc.update("INSERT INTO crm_store_master(id,tenant_id,name,address,public_phone,store_type_code,admin_area_code,admin_area_version,area_resolution,longitude,latitude,coordinate_system,creation_source,created_at,updated_at,created_by,updated_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),?,?)",
                id,scope.access().tenantId(),data.get("proposed_name"),data.get("proposed_address"),data.get("proposed_public_phone"),data.get("proposed_store_type_code"),area,scope.catalog().version(),resolution,data.get("proposed_longitude"),data.get("proposed_latitude"),Objects.toString(data.get("proposed_coordinate_system"),"GCJ02"),source,actor,actor);
        jdbc.update("INSERT INTO crm_store_summary(tenant_id,store_id,updated_at,record_status,admin_area_code,admin_area_version,area_resolution,geo_region_code,province_code,city_code,county_code,tier_unrated_reason) VALUES(?,?,UTC_TIMESTAMP(6),'ACTIVE',?,?,?,?,?,?,?,'DATA_INCOMPLETE')",
                scope.access().tenantId(),id,area,scope.catalog().version(),resolution,province.regionCode(),province.code(),cityCode,county?area:null);
        refreshDedupKey(scope,Long.toString(id));
        return id;
    }
    private void event(StoreScope scope,String storeId,Long ownership,String type,long object,String event,String request,String reason) {
        try {
            jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,actor_user_id,actor_employee_id,occurred_at,request_id,event_seq,reason) VALUES(?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),?,1,?)",
                    IdWorker.getId(),scope.access().tenantId(),storeId,ownership,type,object,event,scope.access().userId(),scope.access().employeeId(),request,reason);
        } catch(DuplicateKeyException error) {throw new StateConflictException("请求标识已用于其他操作，请刷新后重试");}
    }
    @Override
    @Transactional
    public StorePoolPolicyModels.Policy publishPolicy(StoreScope scope,StorePoolPolicyModels.Publish c) {
        if(!"crm:store:manage".equals(scope.access().action()))throw new AuthorizationDeniedException("crm:store:manage");
        admissionLock(scope);String tenant=scope.access().tenantId();
        var replay=jdbc.query("SELECT * FROM crm_pool_policy WHERE tenant_id=? AND request_id=?",this::policyRow,tenant,c.requestId());
        if(!replay.isEmpty()) {
            var p=replay.getFirst();
            if(p.version()!=c.expectedVersion()+1 || p.firstVisitHours()!=c.firstVisitHours() || p.followupDays()!=c.followupDays()
                    || p.cooperatingDays()!=c.cooperatingDays() || p.returnCooldownHours()!=c.returnCooldownHours()
                    || p.activityDays()!=c.activityDays() || p.dueSoonHours()!=c.dueSoonHours() || !Objects.equals(p.description(),c.description()))
                throw new StateConflictException("请求标识已用于其他规则发布");
            return p;
        }
        var latest=jdbc.queryForObject("SELECT COALESCE(MAX(policy_version),0) FROM crm_pool_policy WHERE tenant_id=?",Integer.class,tenant);
        if(latest!=c.expectedVersion())throw new StateConflictException("规则已被其他管理员更新，请重新加载后发布");
        long id=IdWorker.getId();queryCache.changed(tenant);
        jdbc.update("INSERT INTO crm_pool_policy(id,tenant_id,policy_version,first_visit_hours,followup_days,cooperating_days,return_cooldown_hours,activity_days,due_soon_hours,request_id,status_code,effective_from,published_at,published_by,description,created_at,updated_at,created_by,updated_by) VALUES(?,?,?,?,?,?,?,?,?,?,'PUBLISHED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),?,?)",
                id,tenant,latest+1,c.firstVisitHours(),c.followupDays(),c.cooperatingDays(),c.returnCooldownHours(),c.activityDays(),c.dueSoonHours(),c.requestId(),scope.access().userId(),c.description(),scope.access().userId(),scope.access().userId());
        return jdbc.queryForObject("SELECT * FROM crm_pool_policy WHERE tenant_id=? AND id=?",this::policyRow,tenant,id);
    }
    @Override
    public List<Event> events(StoreScope scope,String id) {
        detail(scope,id);
        return jdbc.query("SELECT id,event_type,actor_user_id,occurred_at,before_data,after_data,reason FROM crm_store_event WHERE tenant_id=? AND store_id=? ORDER BY occurred_at DESC,id DESC LIMIT 100",
                (rs,n)->new Event(rs.getString(1),rs.getString(2),rs.getString(3),instant(rs,"occurred_at"),rs.getString(5),rs.getString(6),rs.getString(7)),scope.access().tenantId(),id);
    }
    @Override
    @Transactional
    public void update(StoreScope scope,String id,Update c) {
        queryCache.changed(scope.access().tenantId());
        if(!"crm:store:manage".equals(scope.access().action()))throw new AuthorizationDeniedException("crm:store:manage");
        admissionLock(scope);lock(scope,id);var old=detail(scope,id);
        if(replayed(scope,c.requestId(),"PROFILE_UPDATED","STORE",id,c))return;
        duplicate(scope,c.name(),c.address(),c.location()==null?old.areaCode():c.location().areaCode(),id);
        if(old.revision()!=c.revision())throw new StateConflictException("门店资料已变化，请刷新");
        var location=c.location();
        if(location!=null) {
            if(!scope.permitsArea(location.areaCode()))throw new AuthorizationDeniedException("store-area");
            var chain=scope.ancestry(location.areaCode());
            var province=chain.stream().filter(n->"PROVINCE".equals(n.level())).findFirst().orElseThrow();
            var city=chain.stream().filter(n->"PREFECTURE".equals(n.level())).findFirst().orElse(null);
            boolean county="COUNTY".equals(chain.getFirst().level());
            String cityCode=city!=null?city.code():Set.of("110000","120000","310000","500000").contains(province.code())?province.code():null;
            String resolution=county?"COUNTY":"LEGAL_CITY_LEAF";
            jdbc.update("UPDATE crm_store_master SET admin_area_code=?,admin_area_version=?,area_resolution=?,longitude=?,latitude=?,coordinate_system=? WHERE tenant_id=? AND id=?",
                    location.areaCode(),scope.catalog().version(),resolution,location.longitude(),location.latitude(),location.coordinateSystem(),scope.access().tenantId(),id);
            jdbc.update("UPDATE crm_store_summary SET admin_area_code=?,admin_area_version=?,area_resolution=?,geo_region_code=?,province_code=?,city_code=?,county_code=? WHERE tenant_id=? AND store_id=?",
                    location.areaCode(),scope.catalog().version(),resolution,province.regionCode(),province.code(),cityCode,county?location.areaCode():null,scope.access().tenantId(),id);
        }
        if(c.amapPoiId()!=null)bindPoi(scope,id,c.amapPoiId());
        jdbc.update("UPDATE crm_store_master SET name=?,address=?,public_phone=?,store_type_code=?,revision=revision+1,updated_at=UTC_TIMESTAMP(6),updated_by=? WHERE tenant_id=? AND id=?",
                c.name().strip(),c.address().strip(),c.publicPhone(),c.storeTypeCode(),scope.access().userId(),scope.access().tenantId(),id);
        jdbc.update("UPDATE crm_store_summary SET revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND store_id=?",scope.access().tenantId(),id);
        refreshDedupKey(scope,id);
        jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,object_type,object_id,event_type,actor_user_id,actor_employee_id,occurred_at,before_data,after_data,reason,request_id,event_seq) VALUES(?,?,?,'STORE',?,'PROFILE_UPDATED',?,?,UTC_TIMESTAMP(6),JSON_OBJECT('name',?,'address',?,'publicPhone',?,'storeTypeCode',?,'areaCode',?,'longitude',?,'latitude',?,'coordinateSystem',?,'amapPoiId',?),JSON_OBJECT('name',?,'address',?,'publicPhone',?,'storeTypeCode',?,'areaCode',?,'longitude',?,'latitude',?,'coordinateSystem',?,'amapPoiId',?),?,?,1)",
                IdWorker.getId(),scope.access().tenantId(),id,id,scope.access().userId(),scope.access().employeeId(),
                old.name(),old.address(),old.publicPhone(),old.storeTypeCode(),old.areaCode(),old.longitude(),old.latitude(),old.coordinateSystem(),old.primaryPoi(),
                c.name().strip(),c.address().strip(),c.publicPhone(),c.storeTypeCode(),
                location==null?old.areaCode():location.areaCode(),location==null?old.longitude():location.longitude(),
                location==null?old.latitude():location.latitude(),location==null?old.coordinateSystem():location.coordinateSystem(),
                c.amapPoiId()==null?old.primaryPoi():c.amapPoiId(),c.reason(),c.requestId());
        if(c.businessStatus()!=null)applyBusinessStatus(scope,id,old,c.businessStatus().status(),c.businessStatus().reason(),c.requestId(),2);
        rememberCommand(scope,c.requestId(),c);
    }
    private void refreshDedupKey(StoreScope scope,String id) {
        jdbc.update("UPDATE crm_store_master SET dedup_key=UNHEX(SHA2(CONCAT_WS('|',admin_area_code,REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(name,'（','('),'）',')'))), '[[:space:]　]', ''),REGEXP_REPLACE(LOWER(TRIM(REPLACE(REPLACE(address,'（','('),'）',')'))), '[[:space:]　]', '')),256)) WHERE tenant_id=? AND id=?",scope.access().tenantId(),id);
    }
    @Override @Transactional public void businessStatus(StoreScope scope,String id,BusinessStatusChange c) {
        queryCache.changed(scope.access().tenantId());
        lock(scope,id);
        if(replayed(scope,c.requestId(),"BUSINESS_STATUS_CHANGED","STORE",id,c))return;
        var current=detail(scope,id);
        if(c.management()&&!"crm:store:manage".equals(scope.access().action()))throw new AuthorizationDeniedException("crm:store:manage");
        if(!c.management()&&(!"PRIVATE".equals(current.poolType())||scope.access().employeeId()==null||!scope.access().employeeId().equals(current.ownerEmployeeId())))throw new AuthorizationDeniedException("store-current-owner");
        if(current.revision()!=c.revision())throw new StateConflictException("门店状态已变化，请刷新");
        if(!c.management()&&"CLOSED".equals(current.businessStatus()))throw new AuthorizationDeniedException("store-status-reopen");
        if(!c.management()&&"UNKNOWN".equals(c.status()))throw new StateConflictException("业务员请填写已核实的经营状态");
        applyBusinessStatus(scope,id,current,c.status(),c.reason(),c.requestId(),1);
        jdbc.update("UPDATE crm_store_master SET updated_at=UTC_TIMESTAMP(6),updated_by=?,revision=revision+1 WHERE tenant_id=? AND id=?",scope.access().userId(),scope.access().tenantId(),id);
        jdbc.update("UPDATE crm_store_summary SET revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND store_id=?",scope.access().tenantId(),id);
        rememberCommand(scope,c.requestId(),c);
    }
    private void applyBusinessStatus(StoreScope scope,String id,Row current,String status,String reason,String requestId,int eventSeq) {
        applyBusinessStatus(scope.access().tenantId(),id,scope.access().userId(),scope.access().employeeId(),current.recordStatus(),current.businessStatus(),current.businessStatusReason(),current.currentOwnershipId(),status,reason,requestId,eventSeq);
    }
    void applyBusinessStatus(String tenant,String id,String actor,String employee,String recordStatus,String beforeStatus,String beforeReason,String ownershipId,String status,String reason,String requestId,int eventSeq) {
        if(!"ACTIVE".equals(recordStatus))throw new StateConflictException("归档或合并记录不能修改经营状态，请先核验档案");
        if(beforeStatus.equals(status))throw new StateConflictException("经营状态没有变化");
        jdbc.update("UPDATE crm_store_master SET business_status=?,business_status_reason=? WHERE tenant_id=? AND id=?",status,reason,tenant,id);
        jdbc.update("UPDATE crm_store_summary SET business_status=? WHERE tenant_id=? AND store_id=?",status,tenant,id);
        Long ownership=ownershipId==null?null:Long.valueOf(ownershipId);
        if("CLOSED".equals(status)&&ownership!=null) {
            jdbc.update("UPDATE crm_store_ownership o JOIN crm_pool_policy p ON p.tenant_id=o.tenant_id AND p.id=o.policy_id SET o.ended_at=UTC_TIMESTAMP(6),o.end_reason='STORE_CLOSED',o.cooldown_until=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL p.return_cooldown_hours HOUR),o.revision=o.revision+1,o.updated_at=UTC_TIMESTAMP(6),o.updated_by=? WHERE o.tenant_id=? AND o.id=? AND o.ended_at IS NULL",actor,tenant,ownership);
            jdbc.update("UPDATE crm_store_summary SET current_ownership_id=NULL,owner_employee_id=NULL,owner_employee_code=NULL,ownership_revision=NULL,phase=NULL,deadline_at=NULL WHERE tenant_id=? AND store_id=?",tenant,id);
        }
        jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,actor_user_id,actor_employee_id,occurred_at,request_id,event_seq,reason,before_data,after_data) VALUES(?,?,?,?,'STORE',?,'BUSINESS_STATUS_CHANGED',?,?,UTC_TIMESTAMP(6),?,?,?,JSON_OBJECT('businessStatus',?,'businessStatusReason',?,'ownershipId',?),JSON_OBJECT('businessStatus',?,'businessStatusReason',?,'ownershipEnded',?))",
                IdWorker.getId(),tenant,id,ownership,id,actor,employee,requestId,eventSeq,reason,beforeStatus,beforeReason,ownershipId,status,reason,"CLOSED".equals(status)&&ownership!=null);
    }
    private boolean replayed(StoreScope scope,String request,String event,String type,String object,Object command) {
        var rows=jdbc.queryForList("SELECT event_type,object_type,object_id,actor_user_id,JSON_EXTRACT(after_data,'$.command') command_payload FROM crm_store_event WHERE tenant_id=? AND request_id=? AND event_seq=1",scope.access().tenantId(),request);
        if(rows.isEmpty())return false;
        var prior=rows.getFirst();var mapper=new tools.jackson.databind.ObjectMapper();
        if(!event.equals(prior.get("event_type"))||!type.equals(prior.get("object_type"))||!object.equals(prior.get("object_id").toString())||!scope.access().userId().equals(prior.get("actor_user_id"))||prior.get("command_payload")==null||!mapper.readTree(mapper.writeValueAsString(command)).equals(mapper.readTree(prior.get("command_payload").toString())))
            throw new StateConflictException("请求标识已用于其他操作或内容，请刷新后重试");
        return true;
    }
    private void rememberCommand(StoreScope scope,String request,Object command) {
        jdbc.update("UPDATE crm_store_event SET after_data=JSON_SET(COALESCE(after_data,JSON_OBJECT()),'$.command',CAST(? AS JSON)) WHERE tenant_id=? AND request_id=? AND event_seq=1",new tools.jackson.databind.ObjectMapper().writeValueAsString(command),scope.access().tenantId(),request);
    }
    private void bindPoi(StoreScope scope,String storeId,String poiId) {
        bindPoi(scope,storeId,poiId,"AMAP");
    }
    private void bindPoi(StoreScope scope,String storeId,String poiId,String provider) {
        String tenant=scope.access().tenantId(),actor=scope.access().userId();
        var existing=jdbc.queryForList("SELECT store_id FROM crm_store_identity WHERE tenant_id=? AND provider_code=? AND identity_scope='CN' AND external_id=? FOR UPDATE",tenant,provider,poiId);
        if(!existing.isEmpty()&&!storeId.equals(existing.getFirst().get("store_id").toString()))
            throw new StateConflictException("该地图 POI 已关联其他门店，请先核验重复档案，不能直接覆盖");
        jdbc.update("UPDATE crm_store_identity SET status_code='INACTIVE',revision=revision+1,updated_at=UTC_TIMESTAMP(6),updated_by=? WHERE tenant_id=? AND store_id=? AND provider_code=? AND identity_scope='CN' AND external_id<>? AND status_code='ACTIVE'",actor,tenant,storeId,provider,poiId);
        if(existing.isEmpty()) {
            try {
                jdbc.update("INSERT INTO crm_store_identity(id,tenant_id,store_id,provider_code,identity_scope,external_id,acquisition_method,observed_at,verified_at,created_at,updated_at,created_by,updated_by) VALUES(?,?,?,?,'CN',?,'API_CONFIRM',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),?,?)",
                        IdWorker.getId(),tenant,storeId,provider,poiId,actor,actor);
            } catch(DuplicateKeyException e) {
                throw new StateConflictException("该地图 POI 已被关联，请刷新后核验重复档案");
            }
        } else jdbc.update("UPDATE crm_store_identity SET status_code='ACTIVE',observed_at=UTC_TIMESTAMP(6),verified_at=UTC_TIMESTAMP(6),revision=revision+1,updated_at=UTC_TIMESTAMP(6),updated_by=? WHERE tenant_id=? AND provider_code=? AND identity_scope='CN' AND external_id=?",actor,tenant,provider,poiId);
    }
    @Override
    public Coverage coverage(StoreScope scope,Query query,Set<String> typeCodes) {
        return queryCache.read(scope.access().tenantId(), "coverage:v2", java.util.Arrays.asList(scope.access(), scope.catalog().version(), scope.departmentMembers(), query, new java.util.TreeSet<>(typeCodes)), 30,
                new tools.jackson.core.type.TypeReference<>() {}, () -> loadCoverage(scope, query, typeCodes));
    }

    private Coverage loadCoverage(StoreScope scope,Query query,Set<String> typeCodes) {
        var f=filter(scope,query,false,typeCodes);
        return jdbc.queryForObject("""
                SELECT COUNT(*) total,SUM(q.pool_type='PUBLIC') public_count,SUM(q.pool_type='PRIVATE') private_count,
                    SUM(q.cooperation_status='COOPERATED') cooperated,SUM(q.valid_visit_count>0) visited,
                    SUM(q.wecom_active_contact_count>0) connected,SUM(q.customer_tier='A') a,SUM(q.customer_tier='B') b,
                    SUM(q.customer_tier='C') c,SUM(q.customer_tier='UNRATED') unrated,
                    SUM(q.visit_data_status='COMPLETE') visit_known,
                    SUM(q.visit_data_status='COMPLETE' AND q.valid_visit_count>0) visit_positive,
                    SUM(q.visit_data_status<>'UNKNOWN') visit_available,MAX(q.visit_synced_at) visit_at,
                    SUM(q.wecom_data_status='COMPLETE') wecom_known,
                    SUM(q.wecom_data_status='COMPLETE' AND q.wecom_active_contact_count>0) wecom_positive,
                    SUM(q.wecom_data_status<>'UNKNOWN') wecom_available,MAX(q.wecom_synced_at) wecom_at,
                    COUNT(*) cooperation_known,
                    SUM(q.cooperation_status='COOPERATED') cooperation_positive,
                    COUNT(*) cooperation_available,MAX(q.order_synced_at) cooperation_at
                """+FROM+" WHERE "+f.sql(), (rs,n)->{
                    long total=rs.getLong("total");
                    var visit=source(rs,"visit",total);
                    var wecom=source(rs,"wecom",total);
                    var cooperation=source(rs,"cooperation",total);
                    return new Coverage(total,rs.getLong("public_count"),rs.getLong("private_count"),
                            rs.getLong("cooperated"),rs.getLong("visited"),rs.getLong("connected"),rs.getLong("a"),
                            rs.getLong("b"),rs.getLong("c"),rs.getLong("unrated"),visit.unknownCount(),wecom.unknownCount(),
                            cooperation.unknownCount(),visit,wecom,cooperation);
                },f.args().toArray());
    }

    private static CoverageSource source(java.sql.ResultSet rs,String name,long total) throws java.sql.SQLException {
        long known=rs.getLong(name+"_known");
        var at=rs.getTimestamp(name+"_at");
        String status=rs.getLong(name+"_available")==0?"NOT_CONNECTED":known==total?"COMPLETE":"PARTIAL";
        return new CoverageSource(status,rs.getLong(name+"_positive"),known,total-known,at==null?null:at.toInstant());
    }

    private Object mapKey(StoreScope scope,Filter filter,Object partition) {
        return Arrays.asList(scope.access(),scope.catalog().version(),scope.departmentMembers(),filter.sql(),filter.args(),partition);
    }
    private MapStats mapStats(StoreScope scope,Filter f) {
        return queryCache.read(scope.access().tenantId(), "map-statistics", mapKey(scope,f,"total"), 30,
                new tools.jackson.core.type.TypeReference<MapStats>() {}, () -> {
        return jdbc.queryForObject("SELECT COUNT(*) AS total,COALESCE(SUM("+LOCATED+"),0) AS located,"
                +"MIN(CASE WHEN "+LOCATED+" THEN s.longitude END) AS west,MAX(CASE WHEN "+LOCATED+" THEN s.longitude END) AS east,"
                +"MIN(CASE WHEN "+LOCATED+" THEN s.latitude END) AS south,MAX(CASE WHEN "+LOCATED+" THEN s.latitude END) AS north"
                +FROM+" WHERE "+f.sql(),(rs,n)->new MapStats(rs.getLong("total"),rs.getLong("located"),rs.getLong("located")==0?null:
                    new MapBounds(rs.getDouble("west"),rs.getDouble("south"),rs.getDouble("east"),rs.getDouble("north"))),f.args().toArray());

        });
    }
    private static boolean intersects(MapBounds b,MapWindow w) {
        return w.west()==null || b.east()+.02>=w.west()&&b.west()-.02<=w.east()
                && b.north()+.02>=w.south()&&b.south()-.02<=w.north();
    }
    private MapResult streetMap(StoreScope scope,Filter f,MapStats stats,MapWindow window) {
        var bounds=window.west()==null?stats.bounds():new MapBounds(window.west(),window.south(),window.east(),window.north());
        int zoom=(int)Math.floor(window.zoom()==null?13:window.zoom());
        double tile=360/Math.pow(2,Math.max(1,zoom-2));
        // Fixed world grid, not a grid derived from the current viewport width. Large windows
        // are coarsened instead of truncating stores; adjacent requests reuse the same tiles.
        while ((Math.ceil((bounds.east()-bounds.west()+.04)/tile)+2)
                *(Math.ceil((bounds.north()-bounds.south()+.04)/tile)+2)>32) tile*=2;
        int west=(int)Math.floor((bounds.west()-.02)/tile),east=(int)Math.floor((bounds.east()+.02)/tile);
        int south=(int)Math.floor((bounds.south()-.02)/tile),north=(int)Math.floor((bounds.north()+.02)/tile);
        var points=new LinkedHashMap<String,MapPoint>();
        for(int x=west;x<=east;x++)for(int y=south;y<=north;y++) {
            double unit=tile; int tx=x,ty=y;
            var batch=queryCache.read(scope.access().tenantId(),"map-tile",
                    mapKey(scope,f,List.of(unit,tx,ty)),10,
                    new tools.jackson.core.type.TypeReference<List<MapPoint>>() {},
                    () -> streetTile(f,unit,tx,ty));
            for(var point:batch) {
                double margin="WGS84".equals(point.coordinateSystem())?.02:0;
                var box=point.bounds();
                if(window.west()==null || box.east()+margin>=window.west()&&box.west()-margin<=window.east()
                        &&box.north()+margin>=window.south()&&box.south()-margin<=window.north())points.put(point.id(),point);
            }
        }
        var visible=List.copyOf(points.values());
        return new MapResult(stats.total(),stats.located(),visible.stream().mapToLong(MapPoint::count).sum(),stats.bounds(),visible,"STORE");
    }
    private List<MapPoint> streetTile(Filter f,double tile,int x,int y) {
        // Half-open source-coordinate tiles avoid duplicate WGS84/GCJ02 edge points. The
        // viewport selects an extra 0.02-degree ring; display conversion remains client-side.
        String where=f.sql()+" AND "+LOCATED+" AND s.longitude>=? AND s.longitude<? AND s.latitude>=? AND s.latitude<?";
        var args=new ArrayList<Object>(f.args());
        args.add(x*tile);args.add((x+1)*tile);args.add(y*tile);args.add((y+1)*tile);
        long count=jdbc.queryForObject("SELECT COUNT(*)"+FROM+" WHERE "+where,Long.class,args.toArray());
        boolean exact=count<=100;
        String gx=exact?"s.longitude":"FLOOR(s.longitude/?)",gy=exact?"s.latitude":"FLOOR(s.latitude/?)";
        var parameters=new ArrayList<Object>();
        if(!exact){parameters.add(tile/8);parameters.add(tile/8);}
        parameters.addAll(args);
        return jdbc.query("SELECT "+gx+" gx,"+gy+" gy,s.coordinate_system,COUNT(*) amount,MIN(s.id) store_id,MIN(s.name) name,"
                +"AVG(s.longitude) lng,AVG(s.latitude) lat,SUM(q.pool_type='PRIVATE') private_count,"
                +"SUM(q.cooperation_status='COOPERATED') cooperated_count,MIN(s.longitude) west,MAX(s.longitude) east,"
                +"MIN(s.latitude) south,MAX(s.latitude) north"+FROM+" WHERE "+where
                +" GROUP BY gx,gy,s.coordinate_system ORDER BY gx,gy,s.coordinate_system",(rs,n)->{
                    long amount=rs.getLong("amount");String system=rs.getString("coordinate_system");
                    return new MapPoint(system+":"+(exact?"point":"grid:"+tile)+":"+rs.getString("gx")+":"+rs.getString("gy"),
                            amount==1?rs.getString("store_id"):null,amount==1?rs.getString("name"):null,
                            rs.getDouble("lng"),rs.getDouble("lat"),system,amount,rs.getLong("private_count"),rs.getLong("cooperated_count"),
                            new MapBounds(rs.getDouble("west"),rs.getDouble("south"),rs.getDouble("east"),rs.getDouble("north")),null,null);
                },parameters.toArray());
    }

    private static String publicNameMatch(String keyword,List<Object> args) {
        return directoryMatch(keyword,"s.name","s.address",true,args);
    }

    // 所有词都在数据库分页之前匹配，不能先截取当前页再拼接候选。
    static String directoryMatch(String keyword,String title,String address,boolean aliases,List<Object> args) {
        if (keyword.isBlank()) return "1=1";
        var term=StoreSearchTerm.of(keyword);
        var any=new StringJoiner(" OR ","(",")");
        String spacedTitle = "REPLACE(REPLACE(" + title + ",'·',''),'•','')";
        String cleanTitle = "REPLACE(REPLACE(" + spacedTitle + ",' ',''),'　','')";
        List<String> branchVariants = term.branch() == null ? List.of() : StoreSearchTerm.sqlVariants(term.branch());
        String branchClause = "";
        if (!branchVariants.isEmpty()) {
            var branchOr = new StringJoiner(" OR ", " AND (", ")");
            for (int i = 0; i < branchVariants.size(); i++) {
                branchOr.add("LOCATE(?," + cleanTitle + ")>0");
            }
            branchClause = branchOr.toString();
        }
        if (term.numberPattern()!=null) {
            // 正则仅由限定长度的数字和固定的中文数字表生成。同时匹配保留空格与去空格版本，避免“49 24h”连写漏查。
            any.add("((" + spacedTitle + " REGEXP ? OR " + cleanTitle + " REGEXP ?) AND " + title + " REGEXP ?" + branchClause + ")");
            Collections.addAll(args, term.numberPattern(), term.numberPattern(), StoreSearchTerm.VENUE);
            args.addAll(branchVariants);
        } else {
            any.add("LOCATE(?,"+title+")>0");
            args.add(keyword);
            String compactKeyword = term.text().replace("·","").replace("•","");
            for (String v : StoreSearchTerm.sqlVariants(compactKeyword)) {
                if (!v.isEmpty() && !v.equals(keyword)) {
                    any.add("LOCATE(?,"+cleanTitle+")>0");
                    args.add(v);
                }
            }
            if (!term.brands().isEmpty()) {
                var brands=new StringJoiner(" OR ","(",")");
                for (String brand:term.brands()) {
                    for (String v : StoreSearchTerm.sqlVariants(brand)) {
                        brands.add("LOCATE(?,"+cleanTitle+")>0");
                        args.add(v);
                    }
                }
                if (term.billiards()) {
                    any.add("("+brands+" AND "+title+" REGEXP ?" + branchClause + ")");
                    args.add(StoreSearchTerm.VENUE);
                    args.addAll(branchVariants);
                } else {
                    any.add("(" + brands + branchClause + ")");
                    args.addAll(branchVariants);
                }
            }
        }
        any.add(literalMatch(address,keyword,term,args));
        if (aliases) {
            String alias="IF(ev.event_type='SEARCH_ALIAS',ev.reason,ev.before_data->>'$.name')";
            any.add("EXISTS (SELECT 1 FROM crm_store_event ev WHERE ev.tenant_id=s.tenant_id AND ev.store_id=s.id"
                    +" AND ev.event_type IN ('PROFILE_UPDATED','SEARCH_ALIAS') AND "+literalMatch(alias,keyword,term,args)+")");
        }
        return any.toString();
    }

    private static String literalMatch(String column,String keyword,StoreSearchTerm term,List<Object> args) {
        args.add(keyword);
        String match="LOCATE(?,"+column+")>0";
        if (term.numberPattern()==null) return match;
        args.add(term.numberPattern());
        return "("+match+" AND "+column+" REGEXP ?)";
    }

    @Override @Transactional
    public void alias(StoreScope scope,String id,Release command) {
        lock(scope,id);
        var current=detail(scope,id);
        if(current.revision()!=command.revision()) throw new StateConflictException("门店状态已变化，请刷新后重试");
        event(scope,id,null,"STORE",Long.parseLong(id),"SEARCH_ALIAS",command.requestId(),command.reason().strip());
        queryCache.changed(scope.access().tenantId());
    }

    @Override @Transactional
    public void offer(StoreScope scope,String id,Transfer command) {
        lock(scope,id);
        var row=detail(scope,id);
        if(!Objects.equals(row.ownerEmployeeId(),scope.access().employeeId()))
            throw new AuthorizationDeniedException("store-current-owner");
        if(row.revision()!=command.revision()) throw new StateConflictException("门店状态已变化，请刷新");
        String tenant=scope.access().tenantId();
        if(jdbc.update("UPDATE crm_store_ownership SET handover_to=? WHERE tenant_id=? AND id=? AND ended_at IS NULL",
                command.targetCode(),tenant,row.currentOwnershipId())!=1) throw new StateConflictException("当前归属已变化");
        jdbc.update("UPDATE crm_store_summary SET revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE tenant_id=? AND store_id=?",tenant,id);
        var ownership=Long.parseLong(row.currentOwnershipId());
        event(scope,id,ownership,"OWNERSHIP",ownership,"TRANSFER_OFFER",command.requestId(),
                command.targetCode()==null?"撤回交接":"待接收员工 "+command.targetCode());
        queryCache.changed(tenant);
    }

    @Override public List<Offer> offers(StoreScope scope) {
        return jdbc.query("""
                SELECT s.id,s.name,s.address,s.admin_area_code,q.revision FROM crm_store_ownership o
                JOIN crm_store_summary q ON q.tenant_id=o.tenant_id AND q.current_ownership_id=o.id
                JOIN crm_store_master s ON s.tenant_id=q.tenant_id AND s.id=q.store_id
                WHERE o.tenant_id=? AND o.handover_to=? AND o.ended_at IS NULL AND s.record_status='ACTIVE'
                  AND s.admin_area_version=? AND s.business_status IN ('OPEN','UNKNOWN')
                ORDER BY s.id
                """,(r,n)->scope.permitsArea(r.getString(4))?new Offer(r.getString(1),r.getString(2),r.getString(3),r.getLong(5)):null,
                scope.access().tenantId(),scope.access().employeeCode(),scope.catalog().version()).stream().filter(Objects::nonNull).toList();
    }

    @Override @Transactional
    public void accept(StoreScope scope,String id,Claim command) {
        lock(scope,id);
        var tenant=scope.access().tenantId();
        if(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_ownership WHERE tenant_id=? AND request_id=? AND store_id=? AND owner_employee_id=?",
                Integer.class,tenant,command.requestId(),id,scope.access().employeeId())>0) return;
        var offer=offers(scope).stream().filter(o->o.id().equals(id)).findFirst()
                .orElseThrow(()->new StateConflictException("交接已失效，请刷新"));
        if(offer.revision()!=command.revision()) throw new StateConflictException("门店资料已更新，请刷新");
        if(jdbc.update("""
                UPDATE crm_store_ownership o SET ended_at=UTC_TIMESTAMP(6),end_reason='TRANSFER',updated_by=?,
                  updated_at=UTC_TIMESTAMP(6),revision=revision+1
                WHERE tenant_id=? AND store_id=? AND ended_at IS NULL AND handover_to=? AND deadline_at>UTC_TIMESTAMP(6)
                  AND NOT EXISTS(SELECT 1 FROM crm_visit v WHERE v.tenant_id=o.tenant_id AND v.ownership_id=o.id
                    AND v.status_code='IN_PROGRESS' AND v.checked_out_at IS NULL)
                """,scope.access().userId(),tenant,id,scope.access().employeeCode())!=1)
            throw new StateConflictException("原归属已到期或仍在拜访中");
        jdbc.update("""
                UPDATE crm_store_summary SET current_ownership_id=NULL,owner_employee_id=NULL,owner_employee_code=NULL,
                    ownership_revision=NULL,phase=NULL,deadline_at=NULL WHERE tenant_id=? AND store_id=?
                """,tenant,id);
        claim(scope,id,command);
        jdbc.update("UPDATE crm_store_ownership SET acquire_type='TRANSFER' WHERE tenant_id=? AND request_id=?",tenant,command.requestId());
    }
}
