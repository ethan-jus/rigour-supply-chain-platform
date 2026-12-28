package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.api.v1.model.RegionalReach.*;
import com.rigour.merchant.application.port.out.RegionalReachQuery;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

@Repository
public class JdbcRegionalReachQuery implements RegionalReachQuery {
    private final JdbcTemplate db;
    private final JdbcWecomReadStore read;

    public JdbcRegionalReachQuery(JdbcTemplate db, JdbcWecomReadStore read) {
        this.db = db;
        this.read = read;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED, readOnly=true)
    public Counts counts(String tenant, Request request) {
        if (request==null || request.roster()==null) throw new IllegalArgumentException("缺少销售范围");
        var roster = request.roster();
        if (request.endExclusive()==null || request.start()!=null && !request.start().isBefore(request.endExclusive()))
            throw new IllegalArgumentException("企微统计时间不合法");
        var scopes = read.reachScopes(tenant);
        if (roster.isEmpty() || scopes.isEmpty()) return Counts.waiting();
        long now = System.currentTimeMillis();
        var leases = read.leases(tenant, now, true);
        if (!leases.keySet().equals(scopes) || leases.values().stream().anyMatch(l -> !l.fresh(now))
                || leases.values().stream().map(l -> l.identityScope()).distinct().count() != 1)
            return Counts.waiting();

        var covered = new HashSet<String>();
        long observed = now, expires = Long.MAX_VALUE;
        for (var lease : leases.values()) {
            expires = Math.min(expires, lease.expires());
            for (var e : lease.staff().values()) {
                var seller = roster.get(e.id());
                if (seller == null) continue;
                if (!e.employed() || !e.visible() || e.code() == null || !e.code().equals(seller.code())
                        || !covered.add(e.id())) return Counts.waiting();
                observed = Math.min(observed, e.lastFull());
                expires = Math.min(expires, e.lastFull() + 86400000L);
            }
        }
        if (covered.isEmpty()) return Counts.waiting();

        // identity_id 在租户内按企微身份唯一。只在 CRM 内存中做集合并集。
        var customers=new Rollup(roster);
        var stores=new Rollup(roster);
        var linked=new HashSet<Long>();
        String identity = leases.values().iterator().next().identityScope();
        String scopeKey = JdbcWecomDeltaStore.hash(identity);
        var first = new java.util.concurrent.atomic.AtomicReference<java.time.Instant>();
        // 先在本租户同一企微身份域内确定门店首次建联，再按窗口筛选。离岗人员的早期记录只防重复，不向其归功。
        record First(java.time.Instant at, String seller) {}
        var bySeller = new HashMap<String,Map<Long,First>>();
        var rejected = new HashSet<String>();
        var order = Comparator.comparing(First::at).thenComparing(First::seller);
        db.query("""
                SELECT r.identity_id,r.employee_id,r.auth_scope,r.scope_key,r.binding_revision,i.identity_scope,r.added_at,m.id
                FROM crm_wecom_relation r JOIN crm_wecom_identity i ON i.tenant_id=r.tenant_id AND i.id=r.identity_id
                LEFT JOIN crm_store_contact c ON c.tenant_id=i.tenant_id AND c.contact_id=i.contact_id
                    AND c.status_code='ACTIVE'
                LEFT JOIN crm_store_summary q ON q.tenant_id=c.tenant_id AND q.store_id=c.store_id AND q.record_status='ACTIVE'
                LEFT JOIN crm_store_master m ON m.tenant_id=q.tenant_id AND m.id=q.store_id AND m.record_status='ACTIVE'
                    AND m.admin_area_version=q.admin_area_version AND m.admin_area_code=q.admin_area_code
                WHERE r.tenant_id=? AND r.added_at<?
                """, (RowCallbackHandler) rs -> {
            String id = rs.getString(2);
            var added = rs.getTimestamp(7).toInstant();
            long store = rs.getLong(8);
            boolean hasStore = !rs.wasNull();
            boolean sameScope = scopeKey.equals(rs.getString(4)) && identity.equals(rs.getString(6));
            if (rejected.contains(id)) return;
            if (covered.contains(id)) {
                var lease = leases.get(rs.getString(3));
                var employee = lease == null ? null : lease.staff().get(id);
                if (employee == null || !sameScope || employee.binding()!=rs.getLong(5)) {
                    covered.remove(id);
                    rejected.add(id);
                    bySeller.remove(id); // 连同先读到的记录一起排除，避免依赖数据库返回顺序。
                    return;
                }
            }
            if (hasStore && sameScope)
                bySeller.computeIfAbsent(id,k -> new HashMap<>())
                        .merge(store, new First(added,id), java.util.function.BinaryOperator.minBy(order));
            // 人数和待关联人数仍按本期添加去重。
            if (!covered.contains(id) || (request.start()!=null && added.isBefore(request.start()))) return;
            long key = rs.getLong(1);
            var s = roster.get(id);
            if (first.get()==null || added.isBefore(first.get())) first.set(added);
            customers.add(id,s,key);
            if (hasStore) linked.add(key);
        }, tenant, java.sql.Timestamp.from(request.endExclusive()));
        var earliest = new HashMap<Long,First>();
        bySeller.values().forEach(rows -> rows.forEach((store,entry) ->
                earliest.merge(store,entry,java.util.function.BinaryOperator.minBy(order))));
        earliest.forEach((store,entry) -> {
            if (covered.contains(entry.seller()) && (request.start()==null || !entry.at().isBefore(request.start())))
                stores.add(entry.seller(),roster.get(entry.seller()),store);
        });
        if (covered.isEmpty() || System.currentTimeMillis() >= expires) return Counts.waiting();
        roster.forEach((id,s) -> {
            if (!covered.contains(id)) {
                customers.exclude(id,s);
                stores.exclude(id,s);
            }
        });
        boolean full=covered.size()==roster.size();
        var summary=new Stores(sizes(stores.sales),sizes(stores.cities),sizes(stores.groups),sizes(stores.departments),
                full ? stores.national.size() : null, full ? customers.national.size()-linked.size() : null, true);
        return new Counts(sizes(customers.sales), sizes(customers.cities), sizes(customers.groups), sizes(customers.departments),
                full ? customers.national.size() : null, observed, expires, full ? first.get() : null, summary);
    }

    private static final class Rollup {
        final Map<String,Set<Long>> sales=new HashMap<>(), cities=new HashMap<>(), departments=new HashMap<>();
        final Map<Integer,Set<Long>> groups=new HashMap<>();
        final Set<Long> national=new HashSet<>();

        Rollup(Map<String,Seller> roster) {
            roster.forEach((id,s)->{
                s.departments().forEach(dep->departments.computeIfAbsent(dep,k->new HashSet<>()));
                sales.put(id,new HashSet<>());
                cities.computeIfAbsent(s.city(),k->new HashSet<>());
                groups.computeIfAbsent(s.group(),k->new HashSet<>());
            });
        }

        void add(String id,Seller s,long key) {
            s.departments().forEach(dep -> departments.get(dep).add(key));
            sales.get(id).add(key);
            cities.get(s.city()).add(key);
            groups.get(s.group()).add(key);
            national.add(key);
        }

        void exclude(String id,Seller s) {
            s.departments().forEach(departments::remove);
            sales.remove(id);
            cities.remove(s.city());
            groups.remove(s.group());
        }
    }

    private static <K> Map<K,Integer> sizes(Map<K,Set<Long>> data) {
        var result = new HashMap<K,Integer>();
        data.forEach((k,v) -> result.put(k,v.size()));
        return result;
    }
}
