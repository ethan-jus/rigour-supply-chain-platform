package com.rigour.analytics.application.port.out;

import com.rigour.merchant.api.v1.model.RegionalReach.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import java.util.*;

public interface RegionalSource {
    AdminDivisionCatalog catalog(UUID tenant);
    record Account(String id, String code, String department, Map<String,List<Integer>> days) {}
    record Snapshot(UUID tenant, long observed, List<Account> sellers, String excludedTestCode,Map<String,Integer> reconciliation) {
        public Snapshot(UUID tenant,long observed,List<Account> sellers,String excludedTestCode){
            this(tenant,observed,sellers,excludedTestCode,null);
        }
    }
    default Optional<Snapshot> snapshot(UUID tenant) { return Optional.empty(); }
    Counts reach(UUID tenant, Request request);
}
