package com.rigour.merchant.api.v1.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class StoreModels {
    private StoreModels() {}
    public record Area(String code, String name, String level, String parentCode, String regionCode) {}
    public record Context(String areaVersion, String scopeLabel, boolean national, List<Area> areas,
            Set<String> permissions, String employeeId, String emptyScopeReason, boolean contactMultiRole,
            boolean pendingLocationReviewEnabled, boolean similarStoresEnabled) {
        public Context(String areaVersion, String scopeLabel, boolean national, List<Area> areas,
                Set<String> permissions, String employeeId, String emptyScopeReason, boolean contactMultiRole,
                boolean pendingLocationReviewEnabled) {
            this(areaVersion,scopeLabel,national,areas,permissions,employeeId,emptyScopeReason,contactMultiRole,pendingLocationReviewEnabled,false);
        }
        public Context(String areaVersion, String scopeLabel, boolean national, List<Area> areas,
                Set<String> permissions, String employeeId, String emptyScopeReason, boolean contactMultiRole) {
            this(areaVersion,scopeLabel,national,areas,permissions,employeeId,emptyScopeReason,contactMultiRole,false);
        }
        public Context(String areaVersion, String scopeLabel, boolean national, List<Area> areas,
                Set<String> permissions, String employeeId, String emptyScopeReason) {
            this(areaVersion,scopeLabel,national,areas,permissions,employeeId,emptyScopeReason,false);
        }
    }
    public record Row(String id, String name, String address, String publicPhone,
            String storeTypeCode, String primaryPoi, Instant createdAt, String createdBy, Instant updatedAt, String updatedBy,
            String areaCode, String provinceName, String cityName, String countyName,
            String regionCode, BigDecimal longitude, BigDecimal latitude, String coordinateSystem,
            String recordStatus, String poolType, String ownerEmployeeId, String ownerName,
            String cooperationStatus, String customerTier, String tierUnratedReason,
            String activityStatus, String potentialLevel, Instant lastVisitAt, Instant lastOrderAt,
            String phase, Instant deadlineAt, Instant cooldownUntil, String claimBlockedReason,
            long revision, String currentOwnershipId, String holdReason, Instant holdUntil, Long validVisitCount, String businessStatus, String businessStatusReason, Instant firstCooperatedAt, Instant lastSubmittedVisitAt, String lastSubmittedVisitStatus, long totalVisitCount, Instant latestVisitAt,
            String masterRevision, String summaryRevision, String ownershipRevision, long policyVersion, String creationSource) {}
    public record StoreProfile(String storeId,String masterRevision,String summaryRevision,String currentOwnershipId,
            String ownershipRevision,long policyVersion,String view,Instant asOf,String adminAreaVersion,
            String regionCode,Instant ownershipStartedAt,String departmentIdAtStart,
            String currentDepartmentName,String approvedBranchAlias,String coordinateVerification,
            Instant adminEffectiveAt,String regionVersion,Instant regionEffectiveAt,
            java.util.Map<String,String> fieldStatus,boolean wecomJump) {}
    public record StoreSources(String storeId, String status, List<SourceLink.Entry> items) {
        public StoreSources(String storeId, String status) { this(storeId, status, List.of()); }
    }
    public record StoreMatch(String id,String name,String address,String areaCode,String provinceName,String cityName,
            String countyName,String recordStatus,String businessStatus,String poolType,String creationSource) {}
    public record Page(long total, List<Row> items, String nextCursor) {}
    public record FollowupEvidence(String storeId, String name, String city, String ownerCode,
            String ownerName, String reason, Instant lastVisitAt, Instant lastOrderAt, String orderId) {}
    public record FollowupEvidencePage(List<FollowupEvidence> items, String nextCursor) {}
    public record LeadPage(long total, List<Lead> items, int page, int size) {}
    public record Query(String view, String keyword, String region, String province, String city,
            String county, String cooperation, String tier, String activity, String potential,
            String cursor, int size, String storeType, String pool, String recordStatus,
            String phase, String protection, String businessStatus, String followup, String sortBy, String sortDirection) {
        public Query(String view,String keyword,String region,String province,String city,String county,String cooperation,String tier,String activity,String potential,String cursor,int size,String storeType,String pool,String recordStatus,String phase,String protection,String businessStatus,String followup) {
            this(view,keyword,region,province,city,county,cooperation,tier,activity,potential,cursor,size,storeType,pool,recordStatus,phase,protection,businessStatus,followup,null,null);
        }
        public Query(String view,String keyword,String region,String province,String city,String county,String cooperation,String tier,String activity,String potential,String cursor,int size,String storeType,String pool,String recordStatus,String phase,String protection,String businessStatus) {
            this(view,keyword,region,province,city,county,cooperation,tier,activity,potential,cursor,size,storeType,pool,recordStatus,phase,protection,businessStatus,null);
        }
        public Query(String view,String keyword,String region,String province,String city,String county,String cooperation,String tier,String activity,String potential,String cursor,int size,String storeType,String pool,String recordStatus,String phase,String protection) {
            this(view,keyword,region,province,city,county,cooperation,tier,activity,potential,cursor,size,storeType,pool,recordStatus,phase,protection,null);
        }
        public Query(String view, String keyword, String region, String province, String city,
                String county, String cooperation, String tier, String activity, String potential,
                String cursor, int size, String storeType) {
            this(view, keyword, region, province, city, county, cooperation, tier, activity, potential,
                    cursor, size, storeType, null, null, null, null);
        }
        public Query(String view, String keyword, String region, String province, String city,
                String county, String cooperation, String tier, String activity, String potential,
                String cursor, int size) {
            this(view, keyword, region, province, city, county, cooperation, tier, activity, potential, cursor, size, null);
        }
    }
    public record MapWindow(Double west, Double south, Double east, Double north, Double zoom) {}
    public record MapBounds(double west, double south, double east, double north) {}
    public record MapPoint(String id, String storeId, String name, double longitude, double latitude,
            String coordinateSystem, long count, long privateCount, long cooperatedCount, MapBounds bounds,
            String areaCode, String areaLevel) {}
    public record MapResult(long total, long located, long visible, MapBounds bounds, List<MapPoint> points, String level) {}
    public record ReviewFilter(int page, int size, String keyword, String status, String submitter, String reviewer,
            java.time.LocalDate from, java.time.LocalDate through) {}
    public record ReviewEntry(String eventId, String type, String actor, Instant time, String reason, String admission,
            String resultId, boolean currentApproval, Lead lead) {}
    public record ReviewHistory(long total, List<ReviewEntry> items, List<String> submitters, List<String> reviewers) {}
    public record Correction(String requestId, long revision, String reason) {}
    public record StoreImpact(List<String> business) {}
    public record Claim(String requestId, long revision) {}
    public record Release(String requestId, long revision, String reason) {}
    public record LeadCommand(String requestId, String name, String address, String areaCode,
            BigDecimal longitude, BigDecimal latitude, String publicPhone, String storeTypeCode, String coordinateSystem, @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String amapPoiId,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) Boolean locationPending) {
        public LeadCommand { locationPending = Boolean.TRUE.equals(locationPending); }
        public LeadCommand(String requestId,String name,String address,String areaCode,BigDecimal longitude,BigDecimal latitude,String publicPhone,String storeTypeCode,String coordinateSystem,String amapPoiId) {
            this(requestId,name,address,areaCode,longitude,latitude,publicPhone,storeTypeCode,coordinateSystem,amapPoiId,false);
        }
        public LeadCommand(String requestId,String name,String address,String areaCode,BigDecimal longitude,BigDecimal latitude,String publicPhone,String storeTypeCode,String coordinateSystem) {
            this(requestId,name,address,areaCode,longitude,latitude,publicPhone,storeTypeCode,coordinateSystem,null);
        }
        public LeadCommand(String requestId,String name,String address,String areaCode,BigDecimal longitude,BigDecimal latitude,String publicPhone) {
            this(requestId,name,address,areaCode,longitude,latitude,publicPhone,null,"GCJ02");
        }
    }
    public record IntakeLocation(String status,String formattedAddress,String adcode,Double amapLongitude,
                                 Double amapLatitude, String provider) {
        public IntakeLocation(String status, String formattedAddress, String adcode, Double amapLongitude, Double amapLatitude) {
            this(status, formattedAddress, adcode, amapLongitude, amapLatitude, "AMAP");
        }
    }
    public record IntakeQuery(String keyword, String areaCode, Double longitude, Double latitude, String coordinateSystem, Integer radiusMeters) {}
    public record PrivateOwnership(String ownerCode, String ownerName, Instant deadlineAt, String holdReason) {}
    /** poi.provider 是本次命中地图，creationSource 是有权查看的原门店建档来源。 */
    public record IntakeCandidate(Poi poi, String state, String storeId, Double distanceMeters, PrivateOwnership ownership, String creationSource) {
        public IntakeCandidate(Poi poi, String state, String storeId, Double distanceMeters, PrivateOwnership ownership) {
            this(poi,state,storeId,distanceMeters,ownership,null);
        }
        public IntakeCandidate(Poi poi, String state, String storeId, Double distanceMeters) {
            this(poi,state,storeId,distanceMeters,null);
        }
    }
    /** 补充公海行已有的展示和认领信息，受保护门店和待审提报不返回。 */
    public record PublicCard(long revision, String businessStatus, Instant cooldownUntil, String claimBlockedReason,
                             String provinceName, String cityName, String countyName) {}
    /** 仅可查看详情的公海或本人档案可返回坐标，供客户端本地计算距离。 */
    public record SearchMatch(String name, String address, String areaCode, String state, String storeId, String poiId, PrivateOwnership ownership, Instant releasedAt, String creationSource,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Location location,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) PublicCard publicCard) {
        public SearchMatch {
            if (storeId == null || storeId.isBlank() || !("PUBLIC".equals(state) || "MINE".equals(state))) location = null;
            if (storeId == null || storeId.isBlank() || !"PUBLIC".equals(state)) publicCard = null;
        }
        public SearchMatch(String name,String address,String areaCode,String state,String storeId,String poiId,PrivateOwnership ownership,Instant releasedAt,String creationSource,Location location) {
            this(name,address,areaCode,state,storeId,poiId,ownership,releasedAt,creationSource,location,null);
        }
        public SearchMatch(String name,String address,String areaCode,String state,String storeId,String poiId,PrivateOwnership ownership,Instant releasedAt,String creationSource) {
            this(name,address,areaCode,state,storeId,poiId,ownership,releasedAt,creationSource,null);
        }
        public SearchMatch(String name,String address,String areaCode,String state,String storeId,String poiId,PrivateOwnership ownership,Instant releasedAt) {
            this(name,address,areaCode,state,storeId,poiId,ownership,releasedAt,null);
        }
        public SearchMatch(String name,String address,String areaCode,String state,String storeId,String poiId,PrivateOwnership ownership) {
            this(name,address,areaCode,state,storeId,poiId,ownership,null);
        }
    }
    public record IntakeResult(List<IntakeCandidate> items, String coordinateSystem) {}
    public record AmapAdmission(String requestId, String poiId, String provider) {
        public AmapAdmission { if (provider == null) provider = "AMAP"; }
        public AmapAdmission(String requestId, String poiId) { this(requestId,poiId,"AMAP"); }
    }
    /** 仅收服务端签发的原始候选，不接受客户端提供的门店资料或来源。 */
    public record MapAdmission(String requestId, String ticket) {}
    public record Admission(String storeId, String name) {}
    public record BusinessStatusChange(String requestId,long revision,String status,String reason,boolean management) {}
    public record BusinessStatusUpdate(String status,String reason) {}
    public record Resubmit(long revision, LeadCommand proposal) {}
    public record StorefrontReviewRequest(String requestId, long revision) {}
    public record Location(String areaCode, BigDecimal longitude, BigDecimal latitude, String coordinateSystem) {}
    /** 候选位置统一为 GCJ-02。地图身份由 provider 和 id 共同确定，ticket 仅在授权搜索时签发。
     * tiandituTypeCode 仅供集成服务向 CRM 传递搜索分类，不能作为高德 typeCode 或门店行业编码。 */
    public record Poi(String id, String name, String address, String publicPhone, String typeCode,
            String areaCode, BigDecimal longitude, BigDecimal latitude, String provider,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String ticket,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String tiandituTypeCode) {
        public Poi(String id, String name, String address, String publicPhone, String typeCode,
                   String areaCode, BigDecimal longitude, BigDecimal latitude, String provider, String ticket) {
            this(id, name, address, publicPhone, typeCode, areaCode, longitude, latitude, provider, ticket, null);
        }
        public Poi withoutSearchMetadata() {
            return tiandituTypeCode == null ? this : new Poi(id, name, address, publicPhone, typeCode,
                    areaCode, longitude, latitude, provider, ticket);
        }
        public Poi(String id, String name, String address, String publicPhone, String typeCode,
                   String areaCode, BigDecimal longitude, BigDecimal latitude, String provider) {
            this(id, name, address, publicPhone, typeCode, areaCode, longitude, latitude, provider, null);
        }
        public Poi(String id, String name, String address, String publicPhone, String typeCode,
                   String areaCode, BigDecimal longitude, BigDecimal latitude) {
            this(id, name, address, publicPhone, typeCode, areaCode, longitude, latitude, "AMAP");
        }
    }
    public record Update(long revision, String requestId, String name, String address, String publicPhone,
            String storeTypeCode, String reason, Location location, String amapPoiId, BusinessStatusUpdate businessStatus) {
        public Update(long revision, String requestId, String name, String address, String publicPhone, String storeTypeCode, String reason, Location location, String amapPoiId) {
            this(revision,requestId,name,address,publicPhone,storeTypeCode,reason,location,amapPoiId,null);
        }
        public Update(long revision, String requestId, String name, String address, String publicPhone, String storeTypeCode, String reason) {
            this(revision,requestId,name,address,publicPhone,storeTypeCode,reason,null,null,null);
        }
    }
    public record Event(String id, String type, String actorUserId, Instant occurredAt, String beforeData, String afterData, String reason) {}
    public record Review(String requestId, long revision, boolean approve, String reason, String existingStoreId, boolean distinctConfirmed) {
        public Review(String requestId,long revision,boolean approve,String reason) {this(requestId,revision,approve,reason,null,false);}
    }
    public record Lead(String id, String name, String address, String areaCode,
            BigDecimal longitude, BigDecimal latitude, String status, Instant submittedAt,
            Instant reviewedAt, String reviewReason, String resultStoreId, long revision, String publicPhone, String storeTypeCode, String coordinateSystem, String submitterUserId, String reviewerUserId, boolean hasStorefrontPhoto, String existingStoreId, String existingStoreView, boolean locationPending) {
        public static final String SIGN_CHECKER = "STORE_SIGN_CHECK";

        public boolean isStorefrontReviewAvailable() {
            return hasStorefrontPhoto && "REJECTED".equals(status) && SIGN_CHECKER.equals(reviewerUserId);
        }

        public Lead withExistingStore(String store, String view) {
            return new Lead(id,name,address,areaCode,longitude,latitude,status,submittedAt,reviewedAt,reviewReason,resultStoreId,
                    revision,publicPhone,storeTypeCode,coordinateSystem,submitterUserId,reviewerUserId,hasStorefrontPhoto,store,view,locationPending);
        }

        public Lead withReviewReason(String reason) {
            return new Lead(id,name,address,areaCode,longitude,latitude,status,submittedAt,reviewedAt,reason,resultStoreId,
                    revision,publicPhone,storeTypeCode,coordinateSystem,submitterUserId,reviewerUserId,hasStorefrontPhoto,existingStoreId,existingStoreView,locationPending);
        }
    }
    public record Ownership(String id, String ownerEmployeeId, String acquireType, String phase,
            Instant startedAt, Instant endedAt, String endReason, Instant deadlineAt) {}
    public record Coverage(long total, long publicCount, long privateCount, long cooperatedCount,
            long visitedCount, long connectedCount, long tierA, long tierB, long tierC,
            long unratedCount, long unknownVisitCount, long unknownWecomCount,
            long unknownCooperationCount, CoverageSource visit, CoverageSource wecom, CoverageSource cooperation) {}
    public record CoverageSource(String status,long knownPositive,long knownTotal,long unknownCount,Instant asOf) {}

    public record Transfer(String requestId,long revision,String targetCode) {}
    public record Offer(String id,String name,String address,long revision) {}
}
