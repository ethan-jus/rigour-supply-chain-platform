package com.rigour.merchant.api.v1.model;

import com.rigour.merchant.api.v1.model.StoreContactModels.Role;
import java.time.Instant;
import java.util.List;

public final class WecomModels {
    private WecomModels() {}
    public record Store(String id,String name,String role,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles) {
        public Store(String id,String name,String role) {
            this(id, name, role, null);
        }
    }
    public record Person(String id,String contactId,String name,boolean linked,List<Store> stores,
                         List<StoreContactModels.WecomRelation> relations) {}
    public record Page(long total,List<Person> items,String nextCursor) {}
    // NOT_CONNECTED describes the requested scope. An empty personal scope cannot tell
    // whether the tenant has other snapshots, or whether credentials are configured.
    public record Summary(String dataStatus,Instant syncedAt,Long activeContacts,Long linkedContacts,
                          Long pendingContacts,Long coveredStores,Long newContacts,boolean hasTenantSnapshot) {
        public Summary(String dataStatus,Instant syncedAt,Long activeContacts,Long linkedContacts,
                       Long pendingContacts,Long coveredStores,Long newContacts) {
            this(dataStatus,syncedAt,activeContacts,linkedContacts,pendingContacts,coveredStores,newContacts,syncedAt!=null);
        }
    }
    public record StoreSummary(long contacts,long phoneContacts,Long wecomContacts,String dataStatus) {}
    // Integration supplies a fully paged official snapshot and an explicitly mapped HR employee.
    // BASELINE / TRANSFER / RETURN are never acquisition credit. Missing rows end active relations.
    public record CustomerFact(String externalUserId,String name,Instant addedAt,String origin) {}
    public record Snapshot(String tenantId,String identityScope,String employeeId,String employeeName,
                           long sequence,Instant observedAt,boolean complete,List<CustomerFact> customers) {}
}
