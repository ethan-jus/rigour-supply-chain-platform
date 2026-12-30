package com.rigour.merchant.api.v1.model;

import com.rigour.merchant.api.v1.model.StoreContactModels.Role;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;

public final class CustomerWorkbenchModels {
    private CustomerWorkbenchModels() {}
    public record PublicCount(long total) {}
    public record Summary(Long purchasing, Long newCooperation, Long returning, Long unknownHistory,
            Long contacts, Long wecom, Long mine, Long cooperated, Long publicPool,
            Long dueSoon, Long dormant, Long contactPending, String orderCoverage, Instant observedAt) {}
    public record Item(String id, String name, String address, String relation, Instant lastOrderAt,
                       long orderCount, String creationSource) {
        public Item(String id, String name, String address, String relation, Instant lastOrderAt, long orderCount) {
            this(id,name,address,relation,lastOrderAt,orderCount,"UNKNOWN");
        }
    }
    public record Page(long total, List<Item> items, String nextCursor) {}
    public record ContactStore(String id,String name,String role,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles) {
        public ContactStore(String id,String name,String role) {
            this(id, name, role, null);
        }
    }
    public record ContactItem(String id,String name,String role,String storeId,String storeName,Instant createdAt,List<ContactStore> stores,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles) {
        public ContactItem(String id,String name,String role,String storeId,String storeName,Instant createdAt,List<ContactStore> stores) {
            this(id, name, role, storeId, storeName, createdAt, stores, null);
        }
    }
    public record Contacts(long total,List<ContactItem> items,String nextCursor) {}
    public record OrderItem(String id,Instant effectiveAt,BigDecimal amount) {}
    public record Orders(long total,BigDecimal amount,List<OrderItem> items,String nextCursor) {}
}
