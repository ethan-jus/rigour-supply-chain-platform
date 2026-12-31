package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.NearbyModels;
import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Context;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.merchant.application.port.out.StoreVisitStore;
import com.rigour.merchant.application.port.out.StoreLifecycleStore;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.context.AuthorizationDeniedException;
import java.math.BigDecimal;
import com.rigour.shared.core.time.WorkbenchHistory;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class StoreWorkService {
    private final com.rigour.merchant.application.port.out.SalesStoreHistory history;
    private final StorePoolService pools;
    private final StoreVisitStore visits;
    private final StoreLifecycleStore cycles;
    private final StoreLifecycleService lifecycle;
    private final Clock clock;
    private final com.rigour.merchant.application.port.out.StoreVisitPolicyStore policies;
    private final com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck playbackCheck;
    public StoreWorkService(StorePoolService pools,StoreVisitStore visits,StoreLifecycleStore cycles,StoreLifecycleService lifecycle,Clock clock,com.rigour.merchant.application.port.out.StoreVisitPolicyStore policies, com.rigour.merchant.application.port.out.StoreRecordingPlaybackCheck playbackCheck,com.rigour.merchant.application.port.out.SalesStoreHistory history){this.history=history;this.playbackCheck=playbackCheck;this.pools=pools;this.visits=visits;this.cycles=cycles;this.lifecycle=lifecycle;this.clock=clock;this.policies=policies;}
    private StoreScope scope(String store,String action){
        id(store);var s=pools.scopeForStore(action,store);
        if(s.access().employeeId()==null&&action.endsWith("write"))throw new AuthorizationDeniedException("store-employee-required");
        return s;
    }
    private void checkExpiry(StoreScope s,String store){
        var cycle=cycles.current(s.access().tenantId(),store);
        if(cycle==null||clock.instant().isBefore(cycle.deadline()))return;
        var result=lifecycle.refresh(s.access().tenantId(),store);
        if(cycle.employeeId().equals(s.access().employeeId()) && cycle.id().equals(result.ownershipId()) && "RELEASED".equals(result.outcome()))
            throw new BusinessException(ErrorCode.CRM_STORE_OWNERSHIP_CHANGED);
    }
    public Visit checkIn(String store,CheckIn c){
        if(c==null)throw new RequestValidationException("签到参数不能为空");id(c.ownershipId());request(c.requestId());
        boolean offline = c.offlineStartedAt()!=null;
        if (offline && (c.captureRef()==null || !c.offlineStartedAt().isBefore(clock.instant())
                || c.offlineStartedAt().isBefore(clock.instant().minus(java.time.Duration.ofDays(7)))))
            throw new RequestValidationException("离线拜访时间无效");
        boolean missing = offline && c.longitude()==null && c.latitude()==null && c.accuracyMeters()==null;
        if (offline && !"GCJ02".equals(c.coordinateSystem())) throw new RequestValidationException("离线坐标系无效");
        if(!missing && (c.longitude()==null||c.latitude()==null||c.longitude().abs().doubleValue()>180||c.latitude().abs().doubleValue()>90||!Set.of("GCJ02","WGS84").contains(c.coordinateSystem()==null?"":c.coordinateSystem())||c.accuracyMeters()!=null&&c.accuracyMeters().signum()<0))throw new RequestValidationException("签到定位无效");
        if(c.captureRef()!=null)try{java.util.UUID.fromString(c.captureRef());}catch(IllegalArgumentException e){throw new RequestValidationException("采集标识无效");}
        var s=scope(store,"crm:store:visit-write");checkExpiry(s,store);
        var policy=policies.active(s,store,clock.instant());
        var maximum=policy.captureRules().maximumLocationAccuracyMeters();
        if(!offline && maximum!=null && (c.accuracyMeters()==null || c.accuracyMeters().signum()<=0 || c.accuracyMeters().doubleValue()>maximum))
            throw new com.rigour.shared.core.exception.BusinessException(com.rigour.shared.core.api.ErrorCode.LOCATION_ACCURACY_INSUFFICIENT,"当前定位精度不满足政策，请到开阔处重新定位（要求不超过"+maximum+"米）",List.of());
        var row=pools.visibleStore(s,store);
        var conversions=new ArrayList<NearbyModels.Origin>(2);
        if ("WGS84".equals(row.coordinateSystem()) || "WGS84".equals(c.coordinateSystem())) {
            // 重放同一请求时沿用首次签到的门店和定位快照。
            var prior=visits.priorCheckIn(s,store,c);
            if(prior!=null)return prior;
            if("WGS84".equals(row.coordinateSystem()) && row.longitude()!=null && row.latitude()!=null)
                conversions.add(convert(s,row.longitude(),row.latitude()));
            if(!missing && "WGS84".equals(c.coordinateSystem()) && conversions.stream().noneMatch(p->
                    p.gpsLongitude()==c.longitude().doubleValue() && p.gpsLatitude()==c.latitude().doubleValue()))
                conversions.add(convert(s,c.longitude(),c.latitude()));
        }
        return visits.checkIn(s,store,c,policy,clock.instant(),conversions);
    }
    private NearbyModels.Origin convert(StoreScope scope,BigDecimal longitude,BigDecimal latitude) {
        return pools.nearbyOrigin(scope,new NearbyModels.Query(longitude.doubleValue(),latitude.doubleValue(),"WGS84",null));
    }
    public Context capture(String store,String visit) {
        id(visit);
        var s=scope(store,"crm:store:visit-write");
        var ctx=visits.captureContext(s,store,visit);
        if(!"WGS84".equals(ctx.coordinateSystem()))return ctx;
        // Older visits have only the original store point. Never substitute today's master coordinates.
        var point=convert(s,ctx.longitude(),ctx.latitude());
        return new Context(ctx.visitId(),ctx.storeId(),ctx.ownershipId(),ctx.employeeCode(),ctx.captureRef(),
                ctx.policyId(),ctx.checkedInAt(),ctx.storeName(),ctx.address(),BigDecimal.valueOf(point.gcjLongitude()),
                BigDecimal.valueOf(point.gcjLatitude()),"GCJ02",ctx.distanceMeters(),ctx.revision(),ctx.status(),ctx.policy());
    }
    public String evidenceAccess(String store,String visit){
        id(visit);
        return pools.evidence(store,s->visits.evidenceCapture(s,store,visit));
    }
    public Visit submit(String store,String visit,SubmitVisit c){
        id(visit);if(c==null)throw new RequestValidationException("提交参数不能为空");text(c.resultSummary(),2000,"拜访结果");
        if(c.photoRefs()==null||c.photoRefs().size()>10)throw new RequestValidationException("照片引用最多10项");
        for(String ref:c.photoRefs())if(ref==null||!ref.matches("[A-Za-z0-9_./-]{1,500}")||ref.contains("..")||ref.startsWith("/"))throw new RequestValidationException("请使用受控文件引用");
        var s=scope(store,"crm:store:visit-write");checkExpiry(s,store);return visits.submit(s,store,visit,c,clock.instant());
    }
    public Visit cancel(String store,String visit,CancelVisit c){id(visit);if(c==null)throw new RequestValidationException("取消参数不能为空");text(c.reason(),1000,"取消原因");return visits.cancel(scope(store,"crm:store:visit-write"),store,visit,c,clock.instant());}
    public Visit invalidate(String store,String visit,InvalidateVisit c){
        id(visit);if(c==null)throw new RequestValidationException("风控参数不能为空");text(c.reason(),1000,"无效原因");
        return visits.invalidate(scope(store,"crm:store:visit-review"),store,visit,c,clock.instant());
    }
    public Visit review(String store,String visit,ReviewVisit c){
        id(visit);if(c==null||!Set.of("EFFECTIVE","INVALID","RISK_CLEARED","RISK_UPHELD").contains(c.decision()==null?"":c.decision()))throw new RequestValidationException("核验结论无效");text(c.reason(),1000,"核验依据");
        var scope = scope(store,"crm:store:visit-review");
        if (c.reviewedRecordingVersion() != null) {
            if (!c.reviewedRecordingVersion().matches("[a-f0-9]{64}")) throw new RequestValidationException("录音版本无效，请重新试听");
            var appeal = visits.pendingAudioAppeal(scope, store, visit, c.revision())
                    .orElseThrow(() -> new com.rigour.shared.core.exception.StateConflictException("申诉已更新，请刷新"));
            if (!playbackCheck.playedForReview(appeal.capture(), c.reviewedRecordingVersion(), appeal.submittedAt()))
                throw new com.rigour.shared.core.exception.StateConflictException("请先试听本次申诉的录音");
        }
        return visits.review(scope,store,visit,c,clock.instant());
    }
    public List<Visit> visits(String store,String view) {
        return pools.history(store,view,s->StoreDetailRead.visits(historyRows(store,s,view),view));
    }
    private List<Visit> historyRows(String store,StoreScope scope,String view){
        // Apply the mobile window before taking the newest 100. Leave management history intact.
        var until="MINE".equals(view)?WorkbenchHistory.at(clock).untilExclusive():null;
        var facts=history.history(scope.access().tenantId(),store);
        if(until!=null) facts=facts.stream().filter(f->inHistory(f.arrived(),until)).toList();
        var linked=facts.stream().map(com.rigour.merchant.api.v1.model.StoreHistoryFact::visitId)
                .filter(java.util.Objects::nonNull).toList();
        var reviews=visits.historyReviews(scope,store,linked).stream().collect(
                java.util.stream.Collectors.toMap(Visit::id,java.util.function.Function.identity()));
        var rows=new ArrayList<Visit>();
        for(var fact:facts) {
            var v=reviews.get(fact.visitId());
            if(fact.visitId()!=null && (v==null || !fact.captureRef().equalsIgnoreCase(v.captureRef())
                    || !java.util.Objects.equals(v.salespersonId(),fact.employeeId())))
                throw new com.rigour.shared.core.exception.StateConflictException("门店拜访与销售采集关联不一致");
            var en=fact.employeeVisits();
            String state=historyState("MINE".equals(view),fact,v);
            rows.add(new Visit(v==null?fact.captureRef():v.id(),store,v==null?null:v.ownershipId(),fact.employeeId(),state,
                    fact.arrived(),fact.submitted(),v==null?null:v.qualifiedAt(),fact.result(),v==null?null:v.reviewReason(),
                    v==null?0:v.revision(),fact.storeVisits(),en,v==null?null:v.ownershipVisitNo(),
                    en==null?null:en==1?"INITIAL":"REVISIT",fact.captureRef(),v==null?null:v.reviewSource(),fact.employeeName(),
                    "PENDING_REVIEW".equals(state) ? "INTERRUPTED" : v==null ? state : v.visitResult()));
        }
        // Preserve pre-capture CRM visits for tenants that still have them.
        rows.addAll(visits.standaloneHistory(scope,store));
        return rows.stream().filter(v->until==null||inHistory(v.visitedAt(),until))
                .sorted(java.util.Comparator.comparing(Visit::visitedAt).thenComparing(Visit::id).reversed()).limit(100).toList();
    }
    private static String historyState(boolean mine, com.rigour.merchant.api.v1.model.StoreHistoryFact fact, Visit review) {
        if (review == null) {
            if ("CANCELLED".equals(fact.captureStatus())) return "CANCELLED";
            if (mine && "PENDING_REVIEW".equals(fact.captureStatus())) return "PENDING_REVIEW";
            return fact.submitted() == null ? "IN_PROGRESS" : "VISITED";
        }
        if (!mine) return review.status();
        // A closed capture may reach Sales before the CRM interruption is applied.
        if ("IN_PROGRESS".equals(review.status()) && "PENDING_REVIEW".equals(fact.captureStatus()))
            return "PENDING_REVIEW";
        if ("SUBMITTED".equals(review.status()) && ("PERMISSION_LOST".equals(review.reviewSource())
                || "WORK_DAY_CUTOFF".equals(review.reviewSource()))) return "PENDING_REVIEW";
        return review.status();
    }
    private static boolean inHistory(java.time.Instant at,java.time.Instant until){
        return at!=null && !at.isBefore(WorkbenchHistory.START) && at.isBefore(until);
    }
    public OrderPermit authorize(String store,OrderAuthorization c){
        if(c==null)throw new RequestValidationException("订单授权参数不能为空");id(c.orderId());id(c.ownershipId());request(c.requestId());
        var s=scope(store,"crm:store:order-write");checkExpiry(s,store);return visits.authorize(s,store,c,clock.instant());
    }
    public RefreshResult refresh(String store){pools.detail(store,"ALL");var s=scope(store,"crm:store:manage");return lifecycle.refresh(s.access().tenantId(),store);}
    private static void id(String id){if(id==null||!id.matches("[1-9][0-9]{0,18}"))throw new RequestValidationException("业务ID无效");}
    private static void request(String id){if(id==null||!id.matches("[A-Za-z0-9_-]{16,64}"))throw new RequestValidationException("请求标识无效");}
    private static void text(String s,int limit,String name){if(s==null||s.isBlank()||s.length()>limit)throw new RequestValidationException(name+"不能为空或过长");}
}
