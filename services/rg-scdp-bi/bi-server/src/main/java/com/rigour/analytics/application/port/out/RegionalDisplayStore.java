package com.rigour.analytics.application.port.out;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

public interface RegionalDisplayStore {
    record Device(String code, String name, Instant lastSeen) {}
    record Binding(String tenant, boolean revoked) {}
    record Staff(String id, String code, String name, String departmentId, String city) {}
    record Group(String name, String leader, List<String> cities) {}
    record Plan(int revision, List<Group> groups, Map<String,String> assignments) {
        public static Plan empty() { return new Plan(0, List.of(), Map.of()); }
    }
    Plan plan(String tenant);
    boolean save(String tenant, String actor, Plan plan, Instant now);
    record Department(String id, String name, List<String> path) {}
    List<Department> departments(String tenant);
    List<Staff> staff(String tenant);
    record Totals(BigDecimal[][] metrics, boolean[] incomplete, boolean[] sparse) {
        public boolean partial() {
            for (boolean missing : incomplete) if (missing) return true;
            return false;
        }
    }
    Binding resolve(String code, Instant now);
    List<Device> devices(String tenant);
    boolean bind(String tenant, String actor, String code, String name, Instant now);
    boolean disable(String tenant, String actor, String code, Instant now);
    Instant syncedAt(String tenant);
    Instant firstEvent(String tenant);
    Totals totals(String tenant, Instant start, Instant endExclusive, List<Set<String>> regions);
}
