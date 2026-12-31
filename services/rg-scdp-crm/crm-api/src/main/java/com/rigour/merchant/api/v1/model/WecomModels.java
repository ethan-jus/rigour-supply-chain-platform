package com.rigour.merchant.api.v1.model;

import com.rigour.merchant.api.v1.model.StoreContactModels.Role;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public final class WecomModels {
    private WecomModels() {}
    public record Store(String id,String name,String role,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String address) {
        public Store(String id,String name,String role,List<Role> roles) {
            this(id,name,role,roles,null);
        }
        public Store(String id,String name,String role) {
            this(id, name, role, null);
        }
    }
    public record Official(String employeeName,String department,Instant addedAt,Integer addWay,String remark,
                           List<String> tags,String state,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           String avatarUrl) {
        @Override public String toString(){return "[personal WeCom follow]";}
    }
    public record Person(String id,String contactId,String name,boolean linked,List<Store> stores,
                         List<StoreContactModels.WecomRelation> relations,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         LocalDate addedOn,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Official official,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                         boolean reviewPending) {
        public Person(String id,String contactId,String name,boolean linked,List<Store> stores,
                      List<StoreContactModels.WecomRelation> relations,LocalDate addedOn,Official official){
            this(id,contactId,name,linked,stores,relations,addedOn,official,false);
        }
        public Person(String id,String contactId,String name,boolean linked,List<Store> stores,
                      List<StoreContactModels.WecomRelation> relations,LocalDate addedOn){
            this(id,contactId,name,linked,stores,relations,addedOn,null);
        }
        public Person(String id,String contactId,String name,boolean linked,List<Store> stores,
                      List<StoreContactModels.WecomRelation> relations){
            this(id,contactId,name,linked,stores,relations,null);
        }
        @Override public String toString(){return "[personal WeCom contact]";}
    }
    public record Page(long total,List<Person> items,String nextCursor) {}
    // Search terms go in the body. A mobile query never accepts a seller or tenant ID.
    public record ContactQuery(String filter,String keyword,String from,String to,String cursor,int size) {
        @Override public String toString(){return "[personal WeCom query]";}
    }
    // NOT_CONNECTED describes the requested scope. An empty personal scope cannot tell
    // whether the tenant has other snapshots, or whether credentials are configured.
    public record Summary(String dataStatus,Instant syncedAt,Long activeContacts,Long linkedContacts,
                          Long pendingContacts,Long coveredStores,Long newContacts,boolean hasTenantSnapshot,
                          Long addedContacts,LocalDate from,LocalDate to) {
        public Summary(String dataStatus,Instant syncedAt,Long activeContacts,Long linkedContacts,
                       Long pendingContacts,Long coveredStores,Long newContacts,boolean hasTenantSnapshot) {
            this(dataStatus,syncedAt,activeContacts,linkedContacts,pendingContacts,coveredStores,newContacts,
                    hasTenantSnapshot,null,null,null);
        }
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
