package com.rigour.hr.api.v1.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class WecomStaff {
    private WecomStaff() {}
    public static final String PATH = "/internal/v1/hr/wecom/active-staff";
    public static final String CLIENT = "rigour-integration-migration-service";
    public static final String READ = "hr:wecom:active-staff";
    public static final String VERIFY = "hr:wecom:verify-mobiles";
    public record Staff(String employeeId, String code, String name, String departmentId, String department,
                        long revision, boolean assigned) {}
    public record Page(long version, List<Staff> items, String next, boolean complete) {}
    public record Verify(UUID runId, String departmentId, long version, Instant expiresAt, Map<String,Long> revisions) {}
    public record Numbers(Map<String,String> values) {
        @Override public String toString() { return "Numbers[redacted]"; }
    }
}
