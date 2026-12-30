package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.NearbyModels;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/api/v1/crm/stores")
public class StorePoolController {
    private final StorePoolService service;
    public StorePoolController(StorePoolService service){this.service=service;}
    @GetMapping("/intake/context")
    public ApiResponse<Context> intakeContext(){return ApiResponse.success(service.intakeContext());}
    @GetMapping("/intake/similar")
    public ResponseEntity<ApiResponse<List<SearchMatch>>> similar(@RequestParam String name, @RequestParam String areaCode) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(service.similarStores(name,areaCode)));
    }
    @GetMapping("/intake/similar-map")
    public ResponseEntity<ApiResponse<IntakeResult>> similarMap(@RequestParam String name, @RequestParam String areaCode) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(service.similarMap(name,areaCode)));
    }
    @GetMapping("/intake/lookup")
    public ApiResponse<List<StoreMatch>> lookup(@RequestParam String keyword,@RequestParam String areaCode){return ApiResponse.success(service.lookup(keyword,areaCode));}
    @GetMapping("/leads/lookup")
    public ApiResponse<List<StoreMatch>> reviewLookup(@RequestParam String keyword,@RequestParam String areaCode){return ApiResponse.success(service.reviewLookup(keyword,areaCode));}
    @GetMapping("/intake/poi-candidates")
    public ResponseEntity<ApiResponse<List<Poi>>> intakeCandidates(@RequestParam String keyword,@RequestParam String areaCode,
            @RequestParam(defaultValue="false") boolean allowBackup) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(service.intakeCandidates(keyword,areaCode,allowBackup)));
    }
    @GetMapping("/intake/location")
    public ApiResponse<IntakeLocation> intakeLocation(@RequestParam double longitude,@RequestParam double latitude,@RequestParam String coordinateSystem,
            @RequestParam(defaultValue="true") boolean allowBackup){return ApiResponse.success(service.intakeLocation(longitude,latitude,coordinateSystem,allowBackup));}
    @GetMapping("/intake/company-search")
    public ApiResponse<List<SearchMatch>> companySearch(@RequestParam(defaultValue="") String keyword, @RequestParam(defaultValue="false") boolean recent, @RequestParam(defaultValue="") String areaCode,
            @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="PUBLIC") String view) {
        return ApiResponse.success(service.companySearch(keyword, areaCode, page, view, recent));
    }
    @GetMapping("/intake/discover")
    public ResponseEntity<ApiResponse<IntakeResult>> discover(@ModelAttribute IntakeQuery query,
            @RequestParam(defaultValue="false") boolean ownership, @RequestParam(required=false) Boolean allowBackup) {
        // 254 / 257 的公海搜索会传 ownership=true，但尚无 allowBackup 和独立 ticket 字段。
        if (ownership && allowBackup == null) return LegacyStoreIntake.discover(service, query);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(service.discover(query,ownership,Boolean.TRUE.equals(allowBackup))));
    }
    @GetMapping("/intake/types")
    public ApiResponse<List<com.rigour.settings.api.v1.model.DictItemView>> intakeTypes(){return ApiResponse.success(service.intakeTypes());}
    @GetMapping("/leads/{id}")
    public ApiResponse<Lead> lead(@PathVariable String id){return ApiResponse.success(service.lead(id));}
    @PostMapping("/intake/map")
    public ApiResponse<Admission> admitMap(@RequestBody MapAdmission command){return ApiResponse.success(service.admitMap(command));}
    @PostMapping("/intake/amap")
    public ApiResponse<Admission> admit(@RequestBody AmapAdmission command) {
        var mapped = LegacyStoreIntake.admission(command);
        return ApiResponse.success(mapped == null ? service.admit(command) : service.admitMap(mapped));
    }
    @PutMapping("/leads/{id}")
    public ApiResponse<Lead> resubmit(@PathVariable String id,@RequestBody Resubmit command){return ApiResponse.success(service.resubmit(id,LegacyStoreIntake.manual(command)));}
    @PostMapping("/leads/{id}/storefront-review")
    public ApiResponse<Lead> requestStorefrontReview(@PathVariable String id, @RequestBody StorefrontReviewRequest command) {
        return ApiResponse.success(service.requestStorefrontReview(id, command));
    }
    @PutMapping("/{id}/business-status")
    public ApiResponse<Void> businessStatus(@PathVariable String id,@RequestBody BusinessStatusChange command){service.businessStatus(id,command);return ApiResponse.success(null);}
    @GetMapping("/context")
    public ApiResponse<Context> context(@RequestParam(defaultValue="PUBLIC")String view){return ApiResponse.success(service.context(view));}
    @GetMapping
    public ApiResponse<Page> list(@ModelAttribute Query query){return ApiResponse.success(service.list(query));}
    @GetMapping("/followup-evidence")
    public ApiResponse<FollowupEvidencePage> followupEvidence(
            @RequestParam String view, @RequestParam java.time.LocalDate from,
            @RequestParam java.time.LocalDate through,
            @RequestParam(required=false) String ownerCode, @RequestParam(required=false) String cursor,
            @RequestParam(defaultValue="100") int size) {
        return ApiResponse.success(service.followupEvidence(view, from, through, ownerCode, cursor, size));
    }
    @GetMapping("/nearby/origin")
    public ApiResponse<NearbyModels.Origin> nearbyOrigin(@RequestParam String view,@ModelAttribute("near") NearbyModels.Query near){return ApiResponse.success(service.nearbyOrigin(view,near));}
    @GetMapping("/nearby")
    public ApiResponse<NearbyModels.Page<Row>> nearby(@ModelAttribute Query query,@ModelAttribute("near") NearbyModels.Query near){return ApiResponse.success(service.nearby(query,near));}
    @GetMapping("/map")
    public ApiResponse<MapResult> map(@ModelAttribute Query query,@ModelAttribute MapWindow window){return ApiResponse.success(service.map(query,window));}
    @GetMapping("/map/stores")
    public ApiResponse<Page> mapStores(@ModelAttribute Query query,@ModelAttribute MapWindow window,@RequestParam String coordinateSystem){return ApiResponse.success(service.mapStores(query,window,coordinateSystem));}
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<Row>> detail(@PathVariable String id,@RequestParam(defaultValue="PUBLIC")String view){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.detail(id,view)));
    }
    @GetMapping("/{id}/profile")
    public ResponseEntity<ApiResponse<StoreProfile>> profile(@PathVariable String id,@RequestParam String view){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.profile(id,view)));
    }
    @GetMapping("/{id}/sources")
    public ResponseEntity<ApiResponse<StoreSources>> sources(@PathVariable String id,@RequestParam String view){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.sources(id,view)));
    }
    @GetMapping("/{id}/ownerships")
    public ResponseEntity<ApiResponse<List<Ownership>>> ownerships(@PathVariable String id,@RequestParam(defaultValue="PUBLIC")String view){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.ownerships(id,view)));
    }
    @PostMapping("/{id}/claim")
    public ApiResponse<Void> claim(@PathVariable String id,@RequestBody Claim command){service.claim(id,command);return ApiResponse.success(null);}
    @PostMapping("/{id}/release")
    public ApiResponse<Void> release(@PathVariable String id,@RequestBody Release command){service.release(id,command);return ApiResponse.success(null);}
    @GetMapping("/leads")
    public ApiResponse<LeadPage> leads(@RequestParam(defaultValue="false")boolean review,
            @RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size,
            @RequestParam(required=false)String keyword,@RequestParam(required=false)String status){
        return ApiResponse.success(service.leads(review,page,size,keyword,status));
    }
    @GetMapping("/leads/review-history")
    public ApiResponse<ReviewHistory> reviewHistory(@ModelAttribute ReviewFilter filter) {
        return ApiResponse.success(service.reviewHistory(filter));
    }
    @GetMapping("/leads/{id}/events")
    public ApiResponse<List<Event>> leadEvents(@PathVariable String id,@RequestParam(defaultValue="false") boolean review) {
        return ApiResponse.success(service.leadEvents(id,review));
    }
    @PostMapping("/leads/{id}/approvals/{eventId}/revoke")
    public ApiResponse<Void> revokeReview(@PathVariable String id,@PathVariable String eventId,@RequestBody Correction command) {
        service.revokeReview(id,eventId,command);return ApiResponse.success(null);
    }
    @GetMapping("/{id}/deletion-impact")
    public ApiResponse<StoreImpact> storeImpact(@PathVariable String id) {
        return ApiResponse.success(service.storeImpact(id));
    }
    @PostMapping("/{id}/archive")
    public ApiResponse<Void> archive(@PathVariable String id,@RequestBody Correction command) {
        service.archive(id,false,command);return ApiResponse.success(null);
    }
    @PostMapping("/{id}/restore")
    public ApiResponse<Void> restore(@PathVariable String id,@RequestBody Correction command) {
        service.archive(id,true,command);return ApiResponse.success(null);
    }
    @PostMapping("/leads")
    public ApiResponse<Lead> submit(@RequestBody LeadCommand command){return ApiResponse.success(service.submit(LegacyStoreIntake.manual(command)));}
    @PostMapping("/leads/{id}/review")
    public ApiResponse<Lead> review(@PathVariable String id,@RequestBody Review command){return ApiResponse.success(service.review(id,command));}
    @GetMapping("/coverage")
    public ApiResponse<Coverage> coverage(@ModelAttribute Query query){return ApiResponse.success(service.coverage(query));}
    @GetMapping("/{id}/events")
    public ResponseEntity<ApiResponse<List<Event>>> events(@PathVariable String id,@RequestParam(defaultValue="PUBLIC")String view){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(service.events(id,view)));
    }
    @PutMapping("/{id}")
    public ApiResponse<Void> update(@PathVariable String id,@RequestBody Update command){service.update(id,command);return ApiResponse.success(null);}
    @GetMapping("/{id}/poi-candidates")
    public ApiResponse<List<Poi>> poiCandidates(@PathVariable String id,@RequestParam String keyword,@RequestParam String areaCode){return ApiResponse.success(service.poiCandidates(id,keyword,areaCode));}
    @GetMapping("/{id}/maintenance-context")
    public ApiResponse<Context> maintenanceContext(@PathVariable String id){return ApiResponse.success(service.maintenanceContext(id));}
    @GetMapping("/policy")
    public ApiResponse<com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy> policy(){return ApiResponse.success(service.poolPolicy());}
    @GetMapping("/policy/history")
    public ApiResponse<List<com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy>> policyHistory(){return ApiResponse.success(service.poolPolicyHistory());}
    @PutMapping("/policy")
    public ApiResponse<com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy> publishPolicy(@RequestBody com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Publish command){return ApiResponse.success(service.publishPoolPolicy(command));}

    @PostMapping("/{id}/handover")
    public ApiResponse<Void> handover(@PathVariable String id,@RequestBody Release command) {
        service.handover(id,command);
        return ApiResponse.success(null);
    }
    @PostMapping("/{id}/alias")
    public ApiResponse<Void> alias(@PathVariable String id,@RequestBody Release command) {
        service.alias(id,command);
        return ApiResponse.success(null);
    }

    @PostMapping("/{id}/transfer")
    public ApiResponse<Void> offer(@PathVariable String id,@RequestBody Transfer command) {
        service.offer(id,command);return ApiResponse.success(null);
    }
    @GetMapping("/transfers")
    public ApiResponse<List<Offer>> offers() {return ApiResponse.success(service.offers());}
    @PostMapping("/{id}/transfer/accept")
    public ApiResponse<Void> accept(@PathVariable String id,@RequestBody Claim command) {
        service.accept(id,command);return ApiResponse.success(null);
    }
}
