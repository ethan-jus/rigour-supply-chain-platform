package com.rigour.merchant.api.v1.model;

import java.time.Instant;
import java.util.List;

public final class StoreContactModels {
    private StoreContactModels() {}
    public record Role(String code, String name) {}
    public record Method(String id,String type,String value,String status,String verificationMethod,
                         Instant verifiedAt,String verifiedBy,long revision) {}
    // Only authenticated official projections can produce these relations; external identifiers stay server-side.
    public record WecomRelation(String employeeId,String employeeName,
                                String status,Instant addedAt) {}
    public record Contact(String id,String name,long personRevision,String role,boolean primary,
                          String status,long revision,List<Method> methods,List<WecomRelation> wecomRelations,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles) {
        public Contact(String id,String name,long personRevision,String role,boolean primary,
                          String status,long revision,List<Method> methods,List<WecomRelation> wecomRelations) {
            this(id, name, personRevision, role, primary, status, revision, methods, wecomRelations, null);
        }
    }
    public static Contact project(Contact c, boolean email) {
        if (c == null || c.methods() == null || (email && "ACTIVE".equals(c.status()))) return c;
        return new Contact(c.id(), c.name(), c.personRevision(), c.role(), c.primary(), c.status(), c.revision(),
                c.methods().stream().filter(m -> !"EMAIL".equals(m.type())).toList(), c.wecomRelations(), c.roles());
    }

    public record Create(String requestId,String name,String role,boolean primary,String phone,String wechatHint,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String email) {
        public Create(String requestId,String name,String role,boolean primary,String phone,String wechatHint,List<Role> roles) {
            this(requestId,name,role,primary,phone,wechatHint,roles,null);
        }
        public Create(String requestId,String name,String role,boolean primary,String phone,String wechatHint) {
            this(requestId, name, role, primary, phone, wechatHint, null);
        }
    }
    public record Update(String requestId,long revision,long personRevision,String name,String role,
                         boolean primary,String status,String reason,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles) {
        public Update(String requestId,long revision,long personRevision,String name,String role,
                         boolean primary,String status,String reason) {
            this(requestId, revision, personRevision, name, role, primary, status, reason, null);
        }
    }
    public record Link(String requestId,String sourceStoreId,String contactId,String role,boolean primary,String reason,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Role> roles) {
        public Link(String requestId,String sourceStoreId,String contactId,String role,boolean primary,String reason) {
            this(requestId, sourceStoreId, contactId, role, primary, reason, null);
        }
    }
    public record AddMethod(String requestId,String type,String value,String reason) {}
    public record VerifyMethod(String requestId,long revision,String status,String verificationMethod,String reason) {}
    public record Reception(String requestId,List<String> contactIds) {}
    public record Change(String id,String contactId,String operation,String actorUserId,String actorEmployeeId,
                         String reason,Instant occurredAt) {}
}
