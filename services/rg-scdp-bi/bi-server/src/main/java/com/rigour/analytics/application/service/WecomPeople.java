package com.rigour.analytics.application.service;

import com.rigour.analytics.application.port.out.RegionalSource.Snapshot;
import com.rigour.merchant.api.v1.model.RegionalReach.*;
import java.time.*;
import java.util.*;

/** 按当前 HR 部门归属。客户序号只在本轮内有效，绝不写入 CRM 或用作绑定。 */
final class WecomPeople {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long TTL = Duration.ofHours(3).toSeconds();

    static Counts counts(UUID tenant, Snapshot data, Request request, Clock clock) {
        long age = clock.instant().getEpochSecond() - data.observed();
        if (!tenant.equals(data.tenant()) || age < 0 || age >= TTL || data.sellers()==null
                || data.sellers().isEmpty()) return Counts.waiting();
        Map<String,Integer> sales = new HashMap<>();
        Map<String,Set<Integer>> cities = new HashMap<>(), departments = new HashMap<>();
        Map<Integer,Set<Integer>> groups = new HashMap<>();
        var national = new HashSet<Integer>();
        Instant first = null;
        for (var account : data.sellers()) {
            if (account==null || account.id()==null || account.days()==null) return Counts.waiting();
            String id = account.id();
            var seller = request.roster().get(id);
            if (seller==null || sales.containsKey(id) || !seller.code().equals(account.code())
                    || !seller.departments().getFirst().equals(account.department())) return Counts.waiting();
            var people = new HashSet<Integer>();
            for (var day : account.days().entrySet()) {
                Instant instant;
                try {
                    instant = LocalDate.parse(day.getKey()).atStartOfDay(SHANGHAI).toInstant();
                } catch (DateTimeException malformed) {
                    return Counts.waiting();
                }
                if (day.getValue()==null || day.getValue().stream().anyMatch(n -> n==null || n<0)) return Counts.waiting();
                if (first==null || instant.isBefore(first)) first=instant;
                if ((request.start()==null || !instant.isBefore(request.start())) && instant.isBefore(request.endExclusive()))
                    people.addAll(day.getValue());
            }
            sales.put(id, people.size());
            cities.computeIfAbsent(seller.city(), k -> new HashSet<>()).addAll(people);
            groups.computeIfAbsent(seller.group(), k -> new HashSet<>()).addAll(people);
            for (String dep : seller.departments())
                departments.computeIfAbsent(dep, k -> new HashSet<>()).addAll(people);
            national.addAll(people);
        }
        return new Counts(sales, sizes(cities), sizes(groups), sizes(departments), national.size(),
                data.observed()*1000, (data.observed()+TTL)*1000, first, null);
    }

    private static <K> Map<K,Integer> sizes(Map<K,Set<Integer>> buckets) {
        var result = new HashMap<K,Integer>();
        buckets.forEach((key, ids) -> result.put(key, ids.size()));
        return result;
    }
}
