package com.rigour.sales.application.service;
import com.rigour.sales.application.port.out.*;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationEvidence;
import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.*;
import java.time.Clock;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;
/** 新入口只创建采集工作区，证据处理继续复用销售现有服务。 */
@Service
public class StoreVisitCaptureService {
    public record Command(String requestId,String storeId,String ownershipId,UUID workDayId,LocationEvidence location,UUID visitPlanId,
                          java.time.Instant offlineStartedAt, java.time.Instant offlineEndedAt, java.time.Instant sampledAt){
        public Command(String requestId,String storeId,String ownershipId,UUID workDayId,LocationEvidence location,UUID visitPlanId) {
            this(requestId,storeId,ownershipId,workDayId,location,visitPlanId,null,null,null);
        }
    }
    public record Created(String visitId,UUID captureId,String storeId,String ownershipId){}
    private final SalesWorkContextService context;private final SalesWorkAttendanceRepository days;private final StoreVisitCaptureStore store;private final CrmStoreVisitClient crm;private final Clock clock;private final SalesWorkVisitRepository visits;
    private final WorkbenchAdmission admission;
    public StoreVisitCaptureService(SalesWorkContextService context,SalesWorkAttendanceRepository days,StoreVisitCaptureStore store,CrmStoreVisitClient crm,Clock clock,SalesWorkVisitRepository visits,WorkbenchAdmission admission){this.admission=admission;this.context=context;this.days=days;this.store=store;this.crm=crm;this.clock=clock;this.visits=visits;}
    public Created create(Command c){
        AuthorizationContext.requirePermission("sales:visit:own:write");var actor=AuthorizationContext.requireCurrent();
        if(c==null||c.requestId()==null||!c.requestId().matches("[A-Za-z0-9_-]{16,64}")||c.storeId()==null||!c.storeId().matches("[1-9][0-9]{0,18}")||c.ownershipId()==null||!c.ownershipId().matches("[1-9][0-9]{0,18}")||c.workDayId()==null||(c.offlineStartedAt()==null && c.location()==null)
                ||(c.location()!=null && (c.location().longitude()==null||c.location().latitude()==null||c.location().accuracyMeters()==null)))throw new RequestValidationException("新门店拜访参数无效");
        var identity=context.resolveIdentity(actor,clock.instant());
        var day=days.findWorkDay(actor.tenantId(),identity.profile().id(),c.workDayId()).orElseThrow(()->new StateConflictException("工作日不存在"));
        boolean offline=c.offlineStartedAt()!=null;
        if(!offline && !"ACTIVE".equals(day.status()))throw new StateConflictException("请先开始工作日");
        var fieldPolicy=context.resolvePolicyVersion(actor.tenantId(),day.fieldPolicyVersionId());
        var cutoff=day.businessDate().plusDays(1).atTime(fieldPolicy.businessDayCutoff()).atZone(java.time.ZoneId.of(day.timezoneId())).toInstant();
        if (offline || c.offlineEndedAt()!=null)
            validateOffline(c.offlineStartedAt(),c.offlineEndedAt(),day.checkedInAt(),day.checkedOutAt(),cutoff,clock.instant());
        if (offline && c.location()!=null && (c.sampledAt()==null || c.sampledAt().isAfter(c.offlineStartedAt())
                || c.sampledAt().isBefore(c.offlineStartedAt().minusSeconds(30)) || c.location().accuracyMeters().signum()<=0
                || !"APP_NATIVE".equals(c.location().source())))
            throw new RequestValidationException("离线定位时间或来源无效");
        if(!offline && !clock.instant().isBefore(cutoff))throw new StateConflictException("上一作业日已截止，请重新签到");
        UUID capture=UUID.nameUUIDFromBytes((actor.tenantId()+":crm-capture:"+c.requestId()).getBytes(StandardCharsets.UTF_8));
        var active=visits.findActiveVisit(actor.tenantId(),identity.profile().id());
        if(active.isPresent()&&!capture.equals(active.get().id()))throw new StateConflictException("请先结束当前进行中的拜访");
        if(active.isEmpty() && store.link(actor.tenantId(),capture)==null)
            admission.checkAction(actor.tenantId(),identity.profile());
        var v=crm.checkIn(c.storeId(),new CheckIn(c.requestId(),c.ownershipId(),c.location()==null?null:c.location().longitude(),c.location()==null?null:c.location().latitude(),"GCJ02",c.location()==null?null:c.location().accuracyMeters(),capture.toString(),c.offlineStartedAt()));
        var snapshot=crm.context(c.storeId(),v.id());
        if(!Objects.equals(snapshot.employeeCode(),identity.profile().employeeCode())||!capture.toString().equals(snapshot.captureRef())||!"GCJ02".equals(snapshot.coordinateSystem()))throw new StateConflictException("采集人与CRM拜访不一致");
        if(!"IN_PROGRESS".equals(snapshot.status())&&store.link(actor.tenantId(),capture)==null)throw new StateConflictException("原签到已结束或取消，请重新发起拜访");
        if (offline && !snapshot.checkedInAt().equals(c.offlineStartedAt())) throw new StateConflictException("离线拜访请求已被使用");
        try{
            if(offline) store.create(actor.tenantId(),identity.profile().id(),c.workDayId(),capture,snapshot,c.location(),c.visitPlanId(),c.offlineEndedAt(),c.sampledAt());
            else store.create(actor.tenantId(),identity.profile().id(),c.workDayId(),capture,snapshot,c.location(),c.visitPlanId());
        }
        catch(StateConflictException conflict){crm.cancel(c.storeId(),v.id(),new CancelVisit(snapshot.revision(),"采集工作区创建冲突，本次签到取消"));throw conflict;}
        return new Created(v.id(),capture,c.storeId(),c.ownershipId());
    }
    public void requireEvidenceAccess(UUID tenant,UUID capture){
        var link=store.link(tenant,capture);if(link==null)return;
        if(!capture.toString().equals(crm.evidenceAccess(link.storeId(),link.visitId())))throw new AuthorizationDeniedException("crm:store:history-read");
    }
    @org.springframework.beans.factory.annotation.Autowired private SalesWorkManagementRepository evidence;
    public com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted readFieldwork(UUID capture){
        AuthorizationContext.requirePermission("sales:visit:own:read");var actor=AuthorizationContext.requireCurrent();
        var identity=context.resolveIdentity(actor,clock.instant());
        visits.findVisit(actor.tenantId(),identity.profile().id(),capture).orElseThrow(()->new StateConflictException("拜访不存在"));
        requireEvidenceAccess(actor.tenantId(),capture);return store.fieldwork(actor.tenantId(),capture,false);
    }
    public boolean cancel(UUID tenant,UUID capture,String reason,java.time.Instant now){return store.cancel(tenant,capture,reason,now);}
    public boolean saveFieldwork(UUID tenant,UUID capture,com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft draft){
        var link=store.link(tenant,capture);if(link==null)throw new RequestValidationException("仅门店拜访支持结构化信息");
        var old=store.fieldwork(tenant,capture,true);
        if(old!=null){if(!old.draft().equals(draft))throw new StateConflictException("拜访信息已提交，不能重复修改");return false;}
        if(link.offlineEndedAt()==null && draft.offlineReceptionName()!=null && !draft.offlineReceptionName().isBlank())
            throw new RequestValidationException("在线拜访请选择接待人");
        // An offline draft may arrive after midnight. Keep the date valid at the time of completion.
        var completedAt=link.offlineEndedAt()==null ? clock.instant() : link.offlineEndedAt();
        if(draft.nextContactDate()!=null && !draft.nextContactDate().isAfter(completedAt.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()))
            throw new RequestValidationException("跟进日期最早可选明天，请重新选择");
        var facts=evidence.findVisitAssessment(tenant,capture).orElseThrow(()->new StateConflictException("拜访规则缺失"));
        if(facts.verifiedStorefrontPhotoCount()<Math.max(1,facts.requiredPhotoCount()))throw new RequestValidationException("请拍摄并上传至少"+Math.max(1,facts.requiredPhotoCount())+"张门头照");
        var accepted=crm.validateFieldwork(link.storeId(),link.visitId(),draft);
        if(!draft.equals(accepted.draft())||!Objects.equals(accepted.actorUserId(),AuthorizationContext.requireCurrent().userId().toString()))throw new StateConflictException("拜访信息校验响应不一致");
        store.fieldwork(tenant,capture,accepted);return true;
    }
    public boolean isCapture(UUID tenant,UUID capture) { return store.link(tenant,capture)!=null; }

    static void validateOffline(java.time.Instant start,java.time.Instant end,java.time.Instant clockIn,
            java.time.Instant clockOut,java.time.Instant cutoff,java.time.Instant now) {
        if(start==null || end==null || clockIn==null || start.isBefore(clockIn) || !end.isAfter(start)
                || end.isAfter(now) || !end.isBefore(cutoff) || (clockOut!=null && end.isAfter(clockOut))
                || start.isBefore(now.minus(java.time.Duration.ofDays(7))))
            throw new RequestValidationException("离线拜访时间不在本人已签到的工作时段内");
    }
}
