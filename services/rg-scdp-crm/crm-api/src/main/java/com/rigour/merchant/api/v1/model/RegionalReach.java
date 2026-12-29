package com.rigour.merchant.api.v1.model;

import java.util.*;
import java.time.Instant;

/** 服务间只交换销售归属与汇总。未覆盖的销售及其上级没有数值。 */
public final class RegionalReach {
    private RegionalReach() {}
    public record SalesAccount(String id,String code,String department,Map<String,List<Integer>> days) {}
    public record SalesSnapshot(UUID tenant,long observed,List<SalesAccount> sellers,String excludedTestCode,
                                Map<String,Integer> reconciliation) {}
    public record Seller(String code, String city, int group, List<String> departments) {}
    public record Request(Map<String,Seller> roster, Instant start, Instant endExclusive) {}
    public record Stores(Map<String,Integer> sales, Map<String,Integer> cities, Map<Integer,Integer> groups,
                         Map<String,Integer> departments, Integer national, Integer unlinkedCustomers, Boolean firstOnly) {}
    public record Counts(Map<String,Integer> sales, Map<String,Integer> cities, Map<Integer,Integer> groups,
                         Map<String,Integer> departments, Integer national, Long observedAt, Long expiresAt, Instant firstAdded, Stores stores) {
        public static Counts waiting() { return new Counts(Map.of(), Map.of(), Map.of(), Map.of(), null, null, null, null, null); }
    }
}
