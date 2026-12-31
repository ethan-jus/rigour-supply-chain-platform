package com.rigour.merchant.api.v1.model;

import java.time.Instant;
import java.util.List;

/** Sales reminders are derived from current CRM facts. They never change the pool protection clock. */
public final class StoreReminders {
    private StoreReminders() {}

    public static final String FIRST = "FIRST_VISIT";
    /** Read-only subset of FIRST, using the same claim deadline as Summary.overdue. */
    public static final String OVERDUE = "OVERDUE";
    public static final String NO_ORDER = "NO_ORDER";
    public static final String REVISIT = "REVISIT";
    public static final String EXPIRING = "EXPIRING";
    public static final String HISTORY = "RECORDED";

    public record Summary(long firstVisit, long noOrder, long revisit, long expiring, long overdue,
                          int firstHours, int noOrderDays, int revisitDays, Instant asOf) {}
    public record Item(String id, String storeId, String ownershipId, String name, String address,
                       String kind, Instant baseAt, Instant dueAt, Instant deadlineAt,
                       boolean overdue, boolean canRecord, Instant recordedAt, String channel, String note) {}
    public record Page(String kind, long total, List<Item> items, String nextCursor,
                       int firstHours, int noOrderDays, int revisitDays) {}
    public record RecordContact(String requestId, String ownershipId, String kind, Instant baseAt,
                                String channel, String note) {}
    public record Receipt(String id, String storeId, String channel, Instant recordedAt) {}
}
