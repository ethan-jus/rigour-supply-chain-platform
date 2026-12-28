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
        var sales = new HashMap<String,Set<Long>>();
        var cities = new HashMap<String,Set<Long>>();
        var groups = new HashMap<Integer,Set<Long>>();
        var departments = new HashMap<String,Set<Long>>();
        var national = new HashSet<Long>();
        roster.forEach((id,s) -> {
            s.departments().forEach(dep -> departments.put(dep,new HashSet<>()));
            sales.put(id, new HashSet<>());
            cities.put(s.city(), new HashSet<>());
            groups.put(s.group(), new HashSet<>());
        });
        String identity = leases.values().iterator().next().identityScope();
        String scopeKey = JdbcWecomDeltaStore.hash(identity);
        var first = new java.util.concurrent.atomic.AtomicReference<java.time.Instant>();
        var args = new ArrayList<Object>();
        args.add(tenant);
        args.add(java.sql.Timestamp.from(request.endExclusive()));
        if (request.start()!=null) args.add(java.sql.Timestamp.from(request.start()));
        // 添加时间取真实跟进关系，结束后保留历史区间。重复添加在各自时间窗内去重。
        db.query("""
                SELECT r.identity_id,r.employee_id,r.auth_scope,r.scope_key,r.binding_revision,i.identity_scope,r.added_at
                FROM crm_wecom_relation r JOIN crm_wecom_identity i ON i.tenant_id=r.tenant_id AND i.id=r.identity_id
                WHERE r.tenant_id=? AND r.added_at<?
                """ + (request.start()==null ? "" : " AND r.added_at>=?"), (RowCallbackHandler) rs -> {
            String id = rs.getString(2);
            if (!covered.contains(id)) return;
            var lease = leases.get(rs.getString(3));
            var employee = lease == null ? null : lease.staff().get(id);
            if (employee == null || !scopeKey.equals(rs.getString(4)) || employee.binding()!=rs.getLong(5)
                    || !identity.equals(rs.getString(6))) {
                covered.remove(id);
                return;
            }
            long key = rs.getLong(1);
            var s = roster.get(id);
            var added = rs.getTimestamp(7).toInstant();
            if (first.get()==null || added.isBefore(first.get())) first.set(added);
            s.departments().forEach(dep -> departments.get(dep).add(key));
            sales.get(id).add(key);
            cities.get(s.city()).add(key);
            groups.get(s.group()).add(key);
            national.add(key);
        }, args.toArray());
        if (covered.isEmpty() || System.currentTimeMillis() >= expires) return Counts.waiting();
        roster.forEach((id,s) -> {
            if (!covered.contains(id)) {
                s.departments().forEach(departments::remove);
                sales.remove(id);
                cities.remove(s.city());
                groups.remove(s.group());
            }
        });
        return new Counts(sizes(sales), sizes(cities), sizes(groups), sizes(departments),
                covered.size()==roster.size() ? national.size() : null, observed, expires, covered.size()==roster.size() ? first.get() : null);
    }

    private static <K> Map<K,Integer> sizes(Map<K,Set<Long>> data) {
        var result = new HashMap<K,Integer>();
        data.forEach((k,v) -> result.put(k,v.size()));
        return result;
    }
}
