package com.rigour.merchant.api.v1.model;

import java.util.List;

public final class WecomCustomer {
    private WecomCustomer() {}
    public static final String READ = "crm:wecom-customer:read";
    public static final String TRANSFER = "crm:wecom-customer:transfer";
    public static final String BROADCAST = "crm:wecom-customer:broadcast";
    public static final String GROUP = "crm:wecom-customer:group";

    public record Query(String view, String keyword, String linkState, String relationState, String employeeId,
                        String addedFrom, String addedTo, String cursor, Integer size,
                        String team, Integer addWay, String tag, String departmentId, String handoverUserid,
                        Integer page) {
        public Query(String view, String keyword, String linkState, String relationState, String employeeId,
                     String addedFrom, String addedTo, String cursor, Integer size, Integer page) {
            this(view, keyword, linkState, relationState, employeeId, addedFrom, addedTo, cursor, size, null, null, null, null, null, page);
        }
        public Query(String view, String keyword, String linkState, String relationState, String employeeId,
                     String addedFrom, String addedTo, String cursor, Integer size,
                     String team, Integer addWay, String tag, String departmentId, String handoverUserid) {
            this(view, keyword, linkState, relationState, employeeId, addedFrom, addedTo, cursor, size, team, addWay, tag, departmentId, handoverUserid, null);
        }
        public Query(String view, String keyword, String linkState, String relationState, String employeeId,
                     String addedFrom, String addedTo, String cursor, Integer size) {
            this(view, keyword, linkState, relationState, employeeId, addedFrom, addedTo, cursor, size, null, null, null, null, null);
        }
        public Query(String view, String keyword, String linkState, String relationState, String employeeId,
                     String addedFrom, String addedTo, String cursor, Integer size,
                     String team, Integer addWay, String tag) {
            this(view, keyword, linkState, relationState, employeeId, addedFrom, addedTo, cursor, size, team, addWay, tag, null, null);
        }
        public Query(String view, String keyword, String linkState, String relationState, String employeeId,
                     String addedFrom, String addedTo, String cursor, Integer size,
                     String team, Integer addWay, String tag, String departmentId) {
            this(view, keyword, linkState, relationState, employeeId, addedFrom, addedTo, cursor, size, team, addWay, tag, departmentId, null);
        }
        @Override public String toString() { return "[customer query]"; }
    }
    public record DepartmentNode(String id, String parentId, String name) {}
    public record Ref(String id, String name, String ownershipState, String team, String departmentId) {
        public Ref(String id, String name) { this(id,name,null,null,null); }
        public Ref(String id, String name, String ownershipState) { this(id,name,ownershipState,null,null); }
        public Ref(String id, String name, String ownershipState, String team) { this(id,name,ownershipState,team,null); }
    }
    public record Interval(boolean mine, String employeeName, long addedAt, Long endedAt, String state,
                           WecomStatus.Follow fields, String team, Integer addWay, List<String> tags, String remarkSummary,
                           String handoverUserid, String transferStatus, String takeoverName,
                           String lostReason, Long lostAt) {
        public Interval(boolean mine, String employeeName, long addedAt, Long endedAt, String state,
                        WecomStatus.Follow fields) {
            this(mine, employeeName, addedAt, endedAt, state, fields, null, null, List.of(), null, null, null, null, null, null);
        }
        public Interval(boolean mine, String employeeName, long addedAt, Long endedAt, String state,
                        WecomStatus.Follow fields, String team, Integer addWay, List<String> tags, String remarkSummary) {
            this(mine, employeeName, addedAt, endedAt, state, fields, team, addWay, tags, remarkSummary, null, null, null, null, null);
        }
        public Interval(boolean mine, String employeeName, long addedAt, Long endedAt, String state,
                        WecomStatus.Follow fields, String team, Integer addWay, List<String> tags, String remarkSummary,
                        String handoverUserid, String transferStatus, String takeoverName) {
            this(mine, employeeName, addedAt, endedAt, state, fields, team, addWay, tags, remarkSummary,
                    handoverUserid, transferStatus, takeoverName, null, null);
        }
    }
    public record Row(String identityId, WecomStatus.Profile profile, String myNoteSummary,
                      List<Interval> visibleFollowSummary, String linkState, String relationState,
                      Ref contactRef, List<Ref> storeRefs, List<Interval> followRows, Long lastSuccessAt) {
        @Override public String toString() { return "[wecom customer]"; }
    }
    public record Capabilities(boolean links, boolean employees, boolean notes, boolean teams,
                               boolean transfer, boolean broadcast, boolean group) {
        public Capabilities(boolean links, boolean employees) { this(links, employees, false, false, false, false, false); }
        public Capabilities(boolean links, boolean employees, boolean notes, boolean teams) {
            this(links, employees, notes, teams, false, false, false);
        }
        public Capabilities(boolean links, boolean employees, boolean notes, boolean teams, boolean transfer) {
            this(links, employees, notes, teams, transfer, false, false);
        }
    }
    public record Page(List<Row> items, Long total, String unit, long asOf, String nextCursor, String dataStatus,
                       Long lastSuccessAt, long expiresAt, Capabilities capabilities, Long persons,
                       Long activeFollows, Long stores, List<Ref> employees, java.util.Map<String,Integer> reconciliation,
                       boolean directory, List<String> teams, List<String> tags, List<DepartmentNode> departments) {
        public Page(List<Row> items, Long total, String unit, long asOf, String nextCursor, String dataStatus,
                    Long lastSuccessAt, long expiresAt, Capabilities capabilities, Long persons,
                    Long activeFollows, Long stores, List<Ref> employees, java.util.Map<String,Integer> reconciliation,
                    boolean directory) {
            this(items, total, unit, asOf, nextCursor, dataStatus, lastSuccessAt, expiresAt, capabilities, persons,
                    activeFollows, stores, employees, reconciliation, directory, List.of(), List.of(), List.of());
        }
        public Page(List<Row> items, Long total, String unit, long asOf, String nextCursor, String dataStatus,
                    Long lastSuccessAt, long expiresAt, Capabilities capabilities, Long persons,
                    Long activeFollows, Long stores, List<Ref> employees, java.util.Map<String,Integer> reconciliation,
                    boolean directory, List<String> teams, List<String> tags) {
            this(items, total, unit, asOf, nextCursor, dataStatus, lastSuccessAt, expiresAt, capabilities, persons,
                    activeFollows, stores, employees, reconciliation, directory, teams, tags, List.of());
        }
        @Override public String toString() { return "[customer page]"; }
    }
}
