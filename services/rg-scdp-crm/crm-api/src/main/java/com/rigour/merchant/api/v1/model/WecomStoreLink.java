package com.rigour.merchant.api.v1.model;

import java.time.Instant;
import java.util.List;

/** Scoped directory workflow. No external account identifier, phone or contact method crosses the API. */
public final class WecomStoreLink {
    private WecomStoreLink() {}

    public record Capability(boolean enabled,boolean canSubmit,boolean canReview,boolean fresh) {}
    public record Target(String identityId,String storeId) {}
    public record Option(String id,String name,String role,long personRevision,long relationRevision) {}
    public record Preview(String identityId,String nickname,String storeId,String storeName,String address,
                          String mode,String version,boolean knownPerson,List<Option> contacts) {}
    public record Choice(String id,long personRevision,long relationRevision) {}
    public record Submit(String requestId,String identityId,String storeId,String mode,String version,
                         String name,String role,String reason,Choice contact) {}
    public record Decision(String requestId,String version,Boolean approve,String reason,Choice contact) {}
    public record Receipt(String id,String state) {}
    public record Item(String id,String identityId,String nickname,String storeId,String storeName,String address,
                       String state,String mode,String name,String role,String reason,String decisionReason,Instant submittedAt) {}
    public record Requests(List<Item> items,String nextCursor) {}
}
