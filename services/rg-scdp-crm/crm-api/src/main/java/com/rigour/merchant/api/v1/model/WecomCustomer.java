package com.rigour.merchant.api.v1.model;

import java.util.List;

public final class WecomCustomer {
    private WecomCustomer() {}
    public static final String READ = "crm:wecom-customer:read";

    public record Query(String view, String keyword, String linkState, String relationState, String employeeId,
                        String addedFrom, String addedTo, String cursor, Integer size) {
        @Override public String toString() { return "[customer query]"; }
    }
    public record Ref(String id, String name, String ownershipState) {
        public Ref(String id, String name) { this(id,name,null); }
    }
    public record Interval(boolean mine, String employeeName, long addedAt, Long endedAt, String state,
                           WecomStatus.Follow fields) {}
    public record Row(String identityId, WecomStatus.Profile profile, String myNoteSummary,
                      List<Interval> visibleFollowSummary, String linkState, String relationState,
                      Ref contactRef, List<Ref> storeRefs, List<Interval> followRows, Long lastSuccessAt) {
        @Override public String toString() { return "[wecom customer]"; }
    }
    public record Capabilities(boolean links, boolean employees) {}
    public record Page(List<Row> items, Long total, String unit, long asOf, String nextCursor, String dataStatus,
                       Long lastSuccessAt, long expiresAt, Capabilities capabilities, Long persons,
                       Long activeFollows, Long stores, List<Ref> employees, java.util.Map<String,Integer> reconciliation, boolean directory) {
        @Override public String toString() { return "[customer page]"; }
    }
}
