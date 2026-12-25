package com.rigour.merchant.api.v1.model;

import java.time.Instant;
import java.util.List;

public final class PersonDirectory {
    private PersonDirectory() {}
    public static final String READ = "crm:person:read";
    public static final String STATUS = "crm:store:wecom-status";

    public record Query(String view, String keyword, String cityCode, String ownerEmployeeId,
                        String role, String channel, String wecomStatus, String cursor, Integer size) {
        @Override public String toString() { return "[person query]"; }
    }
    public record Capabilities(boolean email, boolean wecom) {}
    public record Change(String operation, Instant occurredAt) {}
    public record Shop(String storeId, String storeName, String city, List<String> roles, boolean primary,
                       String ownerDisplayName, String wecomState, List<Change> changes, String ownershipState) {
        public Shop(String storeId, String storeName, String city, List<String> roles, boolean primary,
                    String ownerDisplayName, String wecomState, List<Change> changes) {
            this(storeId,storeName,city,roles,primary,ownerDisplayName,wecomState,changes,null);
        }
        @Override public String toString() { return "[visible shop]"; }
    }
    public record Method(String type, String masked, String status) {}
    public record Person(String contactId, String name, Instant contactUpdatedAt, List<String> channels,
                         String maskedPhone, String phoneState, int visibleStoreCount, List<Shop> stores,
                         String wecomState, List<Method> methods) {
        @Override public String toString() { return "[visible person]"; }
    }
    public record Option(String id,String label) {}
    public record Page(List<Person> items, int total, String unit, long asOf, String nextCursor,
                       String dataStatus, Capabilities capabilities, long expiresAt, List<Option> cities, List<Option> owners) {}
}
