package com.rigour.analytics.application.port.out;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;

public interface RegionalDisplayStore {
    record Device(String code, String name, Instant lastSeen) {}
    record Binding(String tenant, boolean revoked) {}
    record City(String area, String city, Integer count) {}
    record Daily(LocalDate day, int revision, Instant updatedAt, List<City> cities) {}
    record Submission(LocalDate day, int revision, Map<String,Integer> counts) {}
    Daily daily(String tenant, LocalDate day);
    boolean save(String tenant, String actor, Submission entry, Instant now);
    record Totals(BigDecimal[][] metrics, boolean[] incomplete, boolean[] sparse, LocalDate lastReport) {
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
    Totals totals(String tenant, Instant start, Instant endExclusive);
}
