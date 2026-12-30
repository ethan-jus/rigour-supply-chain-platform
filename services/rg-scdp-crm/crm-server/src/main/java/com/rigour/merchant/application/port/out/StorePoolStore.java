package com.rigour.merchant.application.port.out;

import com.rigour.merchant.application.service.LeadMapCheck;
import com.rigour.merchant.api.v1.model.NearbyModels;
import com.rigour.merchant.api.v1.model.PunchStoreReferences;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.application.service.StorefrontPhoto;
import java.util.List;
import java.util.Set;

public interface StorePoolStore {
    record AddressCandidate(String name,String address,java.math.BigDecimal longitude,
                            java.math.BigDecimal latitude,String system) {}
    List<AddressCandidate> punchCandidates(java.util.Map<String,StoreScope> scopes, PunchStoreReferences.Point point);

    com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy currentPolicy(String tenant);
    List<com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy> policyHistory(String tenant);
    com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy publishPolicy(StoreScope scope, com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Publish command);
    List<SearchMatch> similarStores(StoreScope scope, String areaCode, List<String> names);
    List<StoreMatch> lookup(StoreScope scope,String keyword,String areaCode);
    List<SearchMatch> companySearch(StoreScope scope, String keyword, String areaCode, int page, boolean recent);
    default List<SearchMatch> companySearch(StoreScope scope, String keyword, String areaCode, int page) {
        return companySearch(scope,keyword,areaCode,page,false);
    }
    List<IntakeCandidate> intakeCandidates(StoreScope scope, List<Poi> pois);
    boolean mapCheckRedundant(StoreScope scope, LeadCommand command, String leadId);
    StorefrontPhoto storefrontPhoto(StoreScope scope, String id);
    String duplicateStoreForSubmitter(StoreScope scope,String leadId);
    String visibleDuplicateOwnerCode(StoreScope scope, String leadId);
    Lead lead(StoreScope scope, String id);
    default java.util.Optional<Admission> findAdmittedByRequest(StoreScope scope, AmapAdmission command) {
        return java.util.Optional.empty();
    }
    Admission admitCandidate(StoreScope scope,AmapAdmission command,Poi poi,String typeCode);
    Lead resubmit(StoreScope scope,String id,Resubmit command, StorefrontPhoto photo, boolean removePhoto, StorefrontRecognition.Result sign, LeadMapCheck map);
    Lead requestStorefrontReview(StoreScope scope, String id, StorefrontReviewRequest command);
    void businessStatus(StoreScope scope,String id,BusinessStatusChange command);
    void update(StoreScope scope, String id, Update command);
    List<Event> events(StoreScope scope, String id);
    default Page list(StoreScope scope, Query query) {return list(scope, query, Set.of());}
    default Page list(StoreScope scope, Query query, Set<String> typeCodes) {return list(scope,query,typeCodes,java.util.Map.of());}
    Page list(StoreScope scope, Query query, Set<String> typeCodes,java.util.Map<String,String> ownerNames);
    List<String> listOwnerCodes(StoreScope scope,Query query,Set<String> typeCodes);
    FollowupEvidencePage followupEvidence(
            StoreScope scope, Query query, String ownerCode, java.time.LocalDate from, java.time.LocalDate through);
    NearbyModels.Page<Row> nearby(StoreScope scope, Query query, Set<String> typeCodes, NearbyModels.Origin origin, String cursor);
    long count(StoreScope scope, Query query, Set<String> typeCodes);
    MapResult map(StoreScope scope, Query query, Set<String> typeCodes, MapWindow window);
    Page mapStores(StoreScope scope, Query query, Set<String> typeCodes, MapWindow window, String coordinateSystem);
    record Snapshot(String storeId,String masterRevision,String summaryRevision,String currentOwnershipId,
            String ownershipRevision,String adminAreaVersion,String regionCode,java.time.Instant startedAt,
            String departmentIdAtStart,String ownerEmployeeId,String areaCode,String poolType,String recordStatus) {}
    Snapshot snapshot(String id,String view,List<StoreScope> scopes);
    Row detail(StoreScope scope, String id);
    void claim(StoreScope scope, String id, Claim command);
    void release(StoreScope scope, String id, Release command);
    List<Ownership> ownerships(StoreScope scope, String id);
    ReviewHistory reviewHistory(StoreScope scope, ReviewFilter filter);
    List<Event> leadEvents(StoreScope scope, String id);
    void revokeReview(StoreScope scope, String id, String eventId, Correction command);
    StoreImpact storeImpact(StoreScope scope, String id);
    void archive(StoreScope scope, String id, boolean restore, Correction command);
    LeadPage leads(StoreScope scope, boolean review, int page, int size, String keyword, String status);
    Lead submit(StoreScope scope, LeadCommand command, StorefrontPhoto photo, StorefrontRecognition.Result sign, LeadMapCheck map);
    Lead review(StoreScope scope, String id, Review command);
    default Coverage coverage(StoreScope scope, Query query) {return coverage(scope, query, Set.of());}
    Coverage coverage(StoreScope scope, Query query, Set<String> typeCodes);

    void alias(StoreScope scope,String id,Release command);

    void offer(StoreScope scope,String id,Transfer command);
    List<Offer> offers(StoreScope scope);
    void accept(StoreScope scope,String id,Claim command);
}
