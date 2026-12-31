package com.rigour.merchant.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.api.v1.model.NearbyModels.Origin;
import com.rigour.merchant.api.v1.model.StoreModels.Row;
import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.merchant.application.port.out.StoreVisitStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.domain.store.OwnershipProtection;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.api.ErrorCode;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcStoreVisitStore implements StoreVisitStore {
    private static final Logger log = LoggerFactory.getLogger(JdbcStoreVisitStore.class);
    private static final Pattern MOBILE_OPERATION = Pattern.compile(
            "crm-[a-z0-9]{1,13}-[a-z0-9]{1,12}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.rigour.shared.cache.QueryCache queryCache = com.rigour.shared.cache.QueryCache.disabled();

    private final JdbcTemplate jdbc;
    private final JdbcStorePoolStore pool;
    private final JdbcStoreLifecycleStore lifecycle;
    public JdbcStoreVisitStore(JdbcTemplate jdbc,JdbcStorePoolStore pool,JdbcStoreLifecycleStore lifecycle){this.jdbc=jdbc;this.pool=pool;this.lifecycle=lifecycle;}
    private String tenant(StoreScope s){return s.access().tenantId();}
    private Row lock(StoreScope s,String store){jdbc.queryForList("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",tenant(s),store);return pool.detail(s,store);}
    private com.rigour.merchant.application.port.out.StoreLifecycleStore.Cycle owner(StoreScope s,String store,String ownership,Instant now){
        var cycle=lifecycle.current(tenant(s),store);
        if(cycle==null||!cycle.id().equals(ownership)||!cycle.employeeId().equals(s.access().employeeId()))throw new AuthorizationDeniedException("store-current-owner");
        if(!now.isBefore(cycle.deadline()))throw new StateConflictException("当前归属已到期，不能开始或补交新作业；系统正在核验回收");
        return cycle;
    }
    @Override public Visit priorCheckIn(StoreScope s,String store,CheckIn c){
        var previous=jdbc.queryForList("SELECT id,store_id,ownership_id,salesperson_id FROM crm_visit WHERE tenant_id=? AND request_id=?",tenant(s),c.requestId());
        if(!previous.isEmpty()){
            var p=previous.getFirst();
            if(!store.equals(p.get("store_id").toString())||!c.ownershipId().equals(p.get("ownership_id").toString())||!Objects.equals(s.access().employeeId(),p.get("salesperson_id").toString()))throw new StateConflictException("签到请求已用于其他拜访");
            return visit(s,store,p.get("id").toString());
        }
        return null;
    }
    @Override @Transactional public Visit checkIn(StoreScope s,String store,CheckIn c,Policy policy,Instant now){
        return checkIn(s,store,c,policy,now,List.of());
    }
    @Override @Transactional public Visit checkIn(StoreScope s,String store,CheckIn c,Policy policy,Instant now,List<Origin> conversions){
        queryCache.changed(s.access().tenantId());
        var row=lock(s,store);
        var prior=priorCheckIn(s,store,c);
        if(prior!=null)return prior;
        var cycle=owner(s,store,c.ownershipId(),now);
        if(Set.of("TEMP_CLOSED","CLOSED").contains(row.businessStatus()))throw new StateConflictException("门店已停业或暂停营业，请先核实经营状态，不能开始新作业");
        if(row.longitude()==null||row.latitude()==null)throw new StateConflictException("请先补全门店定位");
        var target=gcjPoint(row.longitude(),row.latitude(),row.coordinateSystem(),conversions);
        boolean offline=c.offlineStartedAt()!=null;
        Instant arrivalTime=offline?c.offlineStartedAt():now;
        if(offline && arrivalTime.isBefore(cycle.startedAt())) throw new StateConflictException("拜访早于当前认领时间");
        var arrival=c.longitude()==null?null:gcjPoint(c.longitude(),c.latitude(),c.coordinateSystem(),conversions);
        Double distance=arrival==null?null:distance(arrival.longitude(),arrival.latitude(),target.longitude(),target.latitude());
        if (distance != null && distance > policy.radiusMeters() + (offline && c.accuracyMeters()!=null ? Math.min(200,c.accuracyMeters().doubleValue()) : 0)) {
            String operationId = c.requestId() != null && MOBILE_OPERATION.matcher(c.requestId()).matches() ? c.requestId() : null;
            log.info("CRM_STORE_VISIT_OUTSIDE_RADIUS tenantId={} storeId={} operationId={} distanceMeters={} allowedRadiusMeters={}",
                    tenant(s), row.id(), operationId, distance, policy.radiusMeters());
            throw new BusinessException(ErrorCode.CRM_STORE_VISIT_OUTSIDE_RADIUS);
        }
        if(jdbc.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND ownership_id=? AND status_code='IN_PROGRESS' AND checked_out_at IS NULL",Long.class,tenant(s),cycle.id())>0)throw new StateConflictException("本轮已有未完成拜访，请先处理原记录");
        long id=IdWorker.getId();
        jdbc.update("INSERT INTO crm_visit(id,tenant_id,created_at,updated_at,created_by,updated_by,store_id,ownership_id,salesperson_id,department_id_snapshot,visited_at,accepted_at,checkin_accepted_at,checkin_longitude,checkin_latitude,checkin_coordinate_system,accuracy_meters,distance_meters,store_snapshot,validation_policy_version,request_id,capture_ref,employee_code_snapshot,offline_capture) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,JSON_OBJECT('name',?,'address',?,'longitude',?,'latitude',?,'coordinateSystem',?,'gcjLongitude',?,'gcjLatitude',?,'areaCode',?,'areaVersion',?),?,?,?,?,?)",id,tenant(s),ts(now),ts(now),s.access().userId(),s.access().userId(),store,cycle.id(),cycle.employeeId(),s.access().departmentId(),ts(arrivalTime),ts(now),ts(arrivalTime),c.longitude(),c.latitude(),c.coordinateSystem(),c.accuracyMeters(),distance==null?null:BigDecimal.valueOf(distance),row.name(),row.address(),row.longitude(),row.latitude(),row.coordinateSystem(),target.longitude(),target.latitude(),row.areaCode(),s.catalog().version(),policy.id(),c.requestId(),c.captureRef(),s.access().employeeCode(),offline);
        jdbc.update("UPDATE crm_visit SET policy_snapshot=? WHERE tenant_id=? AND id=?",new tools.jackson.databind.ObjectMapper().writeValueAsString(policy),tenant(s),id);
        bump(cycle,now);event(s,store,cycle.id(),id,"VISIT_CHECKED_IN",null,now);
        return visit(s,store,Long.toString(id));
    }
    @Override @Transactional public Visit submit(StoreScope s,String store,String id,SubmitVisit c,Instant now){
        queryCache.changed(s.access().tenantId());
        lock(s,store);var v=visit(s,store,id);
        if(!Objects.equals(v.salespersonId(),s.access().employeeId()))throw new AuthorizationDeniedException("visit-owner");
        if(v.captureRef()!=null)throw new StateConflictException("请从销售工作台提交本次拜访结果");
        if(!"IN_PROGRESS".equals(v.status())) {
            if(Objects.equals(v.resultSummary(),c.resultSummary()))return v;
            throw new StateConflictException("拜访已提交，不能重复修改");
        }
        var cycle=owner(s,store,v.ownershipId(),now);
        if(v.revision()!=c.revision())throw new StateConflictException("拜访版本已变化");
        jdbc.update("UPDATE crm_visit SET status_code='SUBMITTED',result_summary=?,checked_out_at=?,submitted_at=?,revision=revision+1,updated_at=?,updated_by=? WHERE tenant_id=? AND id=?",c.resultSummary(),ts(now),ts(now),ts(now),s.access().userId(),tenant(s),id);
        for(String ref:c.photoRefs())jdbc.update("INSERT INTO crm_visit_evidence(id,tenant_id,visit_id,file_ref,evidence_type,created_at,updated_at,created_by,updated_by) VALUES(?,?,?,?,'PHOTO',?,?,?,?)",IdWorker.getId(),tenant(s),id,ref,ts(now),ts(now),s.access().userId(),s.access().userId());
        // 文件引用只是待核验材料，客户端不能通过填写字符串直接获得有效拜访。
        bump(cycle,now);event(s,store,cycle.id(),Long.parseLong(id),"VISIT_SUBMITTED",null,now);
        return visit(s,store,id);
    }
    @Override @Transactional public Visit cancel(StoreScope s,String store,String id,CancelVisit c,Instant now){
        queryCache.changed(s.access().tenantId());
        lock(s,store);var v=visit(s,store,id);if(!Objects.equals(s.access().employeeId(),v.salespersonId()))throw new AuthorizationDeniedException("visit-owner");
        if("INVALID".equals(v.status())&&Objects.equals(v.reviewReason(),c.reason()))return v;
        if(!"IN_PROGRESS".equals(v.status())||c.revision()!=v.revision())throw new StateConflictException("仅能取消尚未提交的本次拜访");
        jdbc.update("UPDATE crm_visit SET verification_state='FAILED',status_code='INVALID',review_reason=?,review_source='CANCELLED',revision=revision+1,updated_at=?,updated_by=? WHERE tenant_id=? AND id=?",c.reason(),ts(now),s.access().userId(),tenant(s),id);
        var cycle=lifecycle.current(tenant(s),store);if(cycle!=null&&cycle.id().equals(v.ownershipId()))bump(cycle,now);
        event(s,store,v.ownershipId(),Long.parseLong(id),"VISIT_CANCELLED",c.reason(),now);return visit(s,store,id);
    }
    @Override public Optional<AudioAppeal> pendingAudioAppeal(StoreScope s, String store, String id, long revision) {
        return jdbc.query("""
                SELECT v.capture_ref,a.submitted_at FROM crm_visit v JOIN crm_visit_appeal a ON a.tenant_id=v.tenant_id AND a.visit_id=v.id
                WHERE v.tenant_id=? AND v.store_id=? AND v.id=? AND v.revision=? AND a.status='PENDING' AND a.recording_review_required=1
                """, (r,n) -> new AudioAppeal(UUID.fromString(r.getString("capture_ref")),r.getTimestamp("submitted_at").toInstant()),
                tenant(s),store,id,revision).stream().findFirst();
    }
    @Override @Transactional public Visit review(StoreScope s,String store,String id,ReviewVisit c,Instant now){
        queryCache.changed(s.access().tenantId());
        lock(s,store);var v=visit(s,store,id);
        if(v.revision()!=c.revision())throw new StateConflictException("拜访版本已变化");
        var appeals=jdbc.queryForList("SELECT id,original_reason,CAST(recording_review_required AS UNSIGNED) audio_required FROM crm_visit_appeal WHERE tenant_id=? AND visit_id=? AND status='PENDING' FOR UPDATE",tenant(s),id);
        if(appeals.size()!=1)throw new StateConflictException("仅能处理销售已提交的拜访申诉");
        var appeal = appeals.getFirst();
        boolean riskOnly = "RECORDING_SILENCE".equals(appeal.get("original_reason"));
        var decisions = riskOnly ? Set.of("RISK_CLEARED","RISK_UPHELD") : Set.of("EFFECTIVE","INVALID");
        if (!decisions.contains(c.decision())) throw new StateConflictException("处理结论与申诉类型不匹配");
        if (((Number)appeal.get("audio_required")).intValue() == 1 && c.reviewedRecordingVersion() == null)
            throw new StateConflictException("请先试听本次申诉的录音");
        jdbc.update("UPDATE crm_visit_appeal SET status='RESOLVED',reviewed_at=?,reviewer_user_id=?,decision=?,review_note=?,reviewed_recording_version=? WHERE tenant_id=? AND id=?",ts(now),s.access().userId(),c.decision(),c.reason(),c.reviewedRecordingVersion(),tenant(s),appeal.get("id"));
        if (riskOnly) {
            jdbc.update("UPDATE crm_visit SET revision=revision+1,updated_at=?,updated_by=? WHERE tenant_id=? AND id=?",ts(now),s.access().userId(),tenant(s),id);
            event(s,store,v.ownershipId(),Long.parseLong(id),"VISIT_RECORDING_RISK_REVIEWED",c.reason(),now);
        } else decide(s,store,v,c.decision(),c.reason(),"MANUAL",now);
        return visit(s,store,id);
    }
    @Override @Transactional public Visit invalidate(StoreScope s,String store,String id,InvalidateVisit c,Instant now){
        queryCache.changed(s.access().tenantId());
        lock(s,store);var v=visit(s,store,id);
        if("RISK".equals(v.reviewSource())&&"INVALID".equals(v.status())&&v.revision()==c.revision()+1&&Objects.equals(v.reviewReason(),c.reason()))return v;
        if(v.revision()!=c.revision())throw new StateConflictException("拜访版本已变化");
        if(!"EFFECTIVE".equals(v.status()))throw new StateConflictException("仅能将有效拜访标记为无效");
        decide(s,store,v,"INVALID",c.reason(),"RISK",now);
        return visit(s,store,id);
    }
    private void decide(StoreScope s,String store,Visit v,String decision,String reason,String source,Instant now){
        jdbc.update("UPDATE crm_visit SET review_source=?,verification_state=IF(?='EFFECTIVE','PASSED','FAILED'),status_code=?,qualified_at=IF(?='EFFECTIVE',checkin_accepted_at,NULL),reviewed_at=?,reviewer_user_id=?,review_reason=?,revision=revision+1,updated_at=?,updated_by=? WHERE tenant_id=? AND id=?",source,decision,decision,decision,ts(now),s.access().userId(),reason,ts(now),s.access().userId(),tenant(s),v.id());
        jdbc.update("UPDATE crm_store_summary SET valid_visit_count=(SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND store_id=? AND status_code='EFFECTIVE'),first_valid_visit_at=(SELECT MIN(visited_at) FROM crm_visit WHERE tenant_id=? AND store_id=? AND status_code='EFFECTIVE'),last_visit_at=(SELECT MAX(visited_at) FROM crm_visit WHERE tenant_id=? AND store_id=? AND status_code='EFFECTIVE'),visit_synced_at=?,revision=revision+1,updated_at=? WHERE tenant_id=? AND store_id=?",tenant(s),store,tenant(s),store,tenant(s),store,ts(now),ts(now),tenant(s),store);
        var cycle=lifecycle.current(tenant(s),store);
        if(cycle!=null&&cycle.id().equals(v.ownershipId())) {
            var latest=jdbc.queryForList("SELECT id,qualified_at FROM crm_visit WHERE tenant_id=? AND ownership_id=? AND status_code='EFFECTIVE' ORDER BY qualified_at DESC,id DESC LIMIT 1",tenant(s),cycle.id());
            String visitId=latest.isEmpty()?null:latest.getFirst().get("id").toString();
            Instant visitAt=latest.isEmpty()?null:instant(latest.getFirst().get("qualified_at"));
            var orderAt=jdbc.queryForObject("SELECT last_valid_order_at FROM crm_store_ownership WHERE tenant_id=? AND id=?",Timestamp.class,tenant(s),cycle.id());
            var window=OwnershipProtection.calculate(cycle.policy(),cycle.startedAt(),lifecycle.protectionVisitAt(cycle,now),orderAt==null?null:orderAt.toInstant());
            jdbc.update("UPDATE crm_store_ownership SET phase=?,deadline_at=?,last_valid_visit_id=?,last_valid_visit_at=?,revision=revision+1,updated_at=?,next_check_at=? WHERE tenant_id=? AND id=?",window.phase(),ts(window.deadline()),visitId,ts(visitAt),ts(now),ts(now),tenant(s),cycle.id());
            jdbc.update("UPDATE crm_store_summary SET phase=?,deadline_at=?,ownership_revision=? WHERE tenant_id=? AND store_id=?",window.phase(),ts(window.deadline()),cycle.revision()+1,tenant(s),store);
        }
        jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,actor_user_id,actor_employee_id,occurred_at,request_id,event_seq,reason,before_data,after_data) VALUES(?,?,?,?,'VISIT',?,?,?,?,?,?,1,?,JSON_OBJECT('status',?,'revision',?),JSON_OBJECT('status',?,'source',?,'revision',?))",IdWorker.getId(),tenant(s),store,v.ownershipId(),v.id(),"RISK".equals(source)?"VISIT_INVALIDATED":"VISIT_"+decision,s.access().userId(),s.access().employeeId(),ts(now),UUID.randomUUID().toString(),reason,v.status(),v.revision(),decision,source,v.revision()+1);
    }
    @Override public List<Visit> visits(StoreScope s,String store){return queryVisits(s,store,null);}
    private List<Visit> queryVisits(StoreScope s,String store,String id){
        return queryVisits(s,store,id==null?"":" AND v.id=?",id==null?List.of():List.of(id),id==null);
    }
    @Override public List<Visit> standaloneHistory(StoreScope s,String store){
        return queryVisits(s,store," AND v.capture_ref IS NULL",List.of(),true);
    }
    @Override public List<Visit> historyReviews(StoreScope s,String store,List<String> ids){
        if(ids.isEmpty()) return List.of();
        return queryVisits(s,store," AND v.id IN ("+String.join(",",java.util.Collections.nCopies(ids.size(),"?"))+")",ids,true);
    }
    private List<Visit> queryVisits(StoreScope s,String store,String where,List<String> params,boolean display){
        pool.detail(s,store);
        var args=new java.util.ArrayList<Object>(List.of(tenant(s),store,tenant(s),store));args.addAll(params);
        String status = display ? "CASE WHEN v.review_source IN ('AUTOMATIC','TEMPORARY_H5') AND v.checked_out_at IS NOT NULL AND v.submitted_at IS NOT NULL THEN " + StoreVisitDisplaySql.STATE + " ELSE v.status_code END" : "v.status_code";
        return jdbc.query("SELECT v.*,JSON_UNQUOTE(JSON_EXTRACT(v.store_snapshot,'$.historySalespersonName')) history_name,"+status+" AS visit_status,"+StoreVisitDisplaySql.RESULT+" AS visit_result,n.store_no,n.employee_no,n.ownership_no FROM crm_visit v LEFT JOIN (SELECT id,ROW_NUMBER() OVER(ORDER BY visited_at,id) store_no,ROW_NUMBER() OVER(PARTITION BY salesperson_id ORDER BY visited_at,id) employee_no,ROW_NUMBER() OVER(PARTITION BY ownership_id ORDER BY visited_at,id) ownership_no FROM crm_visit WHERE tenant_id=? AND store_id=? AND submitted_at IS NOT NULL AND COALESCE(review_source,'')<>'CANCELLED') n ON n.id=v.id WHERE v.tenant_id=? AND v.store_id=? "+where+" ORDER BY v.visited_at DESC,v.id DESC LIMIT 100",(r,n)->new Visit(r.getString("id"),r.getString("store_id"),r.getString("ownership_id"),r.getString("salesperson_id"),r.getString("visit_status"),r.getTimestamp("visited_at").toInstant(),instant(r.getTimestamp("submitted_at")),instant(r.getTimestamp("qualified_at")),r.getString("result_summary"),r.getString("review_reason"),r.getLong("revision"),number(r.getObject("store_no")),number(r.getObject("employee_no")),r.getObject("ownership_id")==null?null:number(r.getObject("ownership_no")),r.getObject("store_no")==null?null:r.getLong("employee_no")==1?"INITIAL":"REVISIT",r.getString("capture_ref"),r.getString("review_source"),r.getString("history_name"),r.getString("visit_result")),args.toArray());
    }
    private Visit visit(StoreScope s,String store,String id){return queryVisits(s,store,id).stream().filter(v->id.equals(v.id())).findFirst().orElseThrow(()->new StateConflictException("拜访不存在"));}
    @Override @Transactional public OrderPermit authorize(StoreScope s,String store,OrderAuthorization c,Instant now){
        queryCache.changed(s.access().tenantId());
        lock(s,store);
        var prior=jdbc.queryForList("SELECT actor_user_id,store_id,ownership_id,object_id,after_data FROM crm_store_event WHERE tenant_id=? AND request_id=? AND event_type='ORDER_AUTHORIZED'",tenant(s),c.requestId());
        if(!prior.isEmpty()){
            var p=prior.getFirst();
            if(!store.equals(p.get("store_id").toString())||!c.ownershipId().equals(p.get("ownership_id").toString())||!c.orderId().equals(p.get("object_id").toString())||!s.access().userId().equals(p.get("actor_user_id")))throw new StateConflictException("订单授权请求不匹配");
            return new tools.jackson.databind.ObjectMapper().readValue(p.get("after_data").toString(),OrderPermit.class);
        }
        var cycle=owner(s,store,c.ownershipId(),now);var row=pool.detail(s,store);
        if(Set.of("TEMP_CLOSED","CLOSED").contains(row.businessStatus()))throw new StateConflictException("门店已停业或暂停营业，请先核实经营状态，不能开始新作业");bump(cycle,now);
        var permit=new OrderPermit(store,cycle.id(),cycle.employeeId(),s.access().departmentId(),row.name(),cycle.revision()+1,now);
        jdbc.update("INSERT INTO crm_store_order_request(tenant_id,order_id,store_id,ownership_id,request_id,accepted_at) VALUES(?,?,?,?,?,?)",tenant(s),c.orderId(),store,cycle.id(),c.requestId(),ts(now));
        jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,actor_user_id,actor_employee_id,occurred_at,request_id,event_seq,after_data) VALUES(?,?,?,?,'ORDER',?,'ORDER_AUTHORIZED',?,?,?,?,1,?)",IdWorker.getId(),tenant(s),store,cycle.id(),c.orderId(),s.access().userId(),s.access().employeeId(),ts(now),c.requestId(),new tools.jackson.databind.ObjectMapper().writeValueAsString(permit));
        return permit;
    }
    @Override public String evidenceCapture(StoreScope s,String store,String id){return visit(s,store,id).captureRef();}
    @Override public com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Context captureContext(StoreScope s,String store,String id){
        var v=visit(s,store,id);
        if(!Objects.equals(s.access().employeeId(),v.salespersonId()))throw new AuthorizationDeniedException("visit-owner");
        var data=jdbc.queryForMap("SELECT capture_ref,employee_code_snapshot,validation_policy_version,store_snapshot,distance_meters,policy_snapshot FROM crm_visit WHERE tenant_id=? AND id=?",tenant(s),id);
        var snapshot=new tools.jackson.databind.ObjectMapper().readTree(data.get("store_snapshot").toString());
        var policy=data.get("policy_snapshot")==null?null:new tools.jackson.databind.ObjectMapper().readValue(data.get("policy_snapshot").toString(),com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Policy.class);
        boolean normalized=snapshot.hasNonNull("gcjLongitude") && snapshot.hasNonNull("gcjLatitude");
        BigDecimal lng=snapshotCoordinate(snapshot.path(normalized?"gcjLongitude":"longitude"),180);
        BigDecimal lat=snapshotCoordinate(snapshot.path(normalized?"gcjLatitude":"latitude"),90);
        String system=normalized?"GCJ02":snapshot.path("coordinateSystem").asString("");
        if(!Set.of("GCJ02","WGS84").contains(system))throw new StateConflictException("本次拜访缺少有效的门店定位快照");
        return new com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Context(id,store,v.ownershipId(),(String)data.get("employee_code_snapshot"),(String)data.get("capture_ref"),(String)data.get("validation_policy_version"),v.visitedAt(),snapshot.get("name").asText(),snapshot.get("address").asText(),lng,lat,system,(BigDecimal)data.get("distance_meters"),v.revision(),v.status(),policy);
    }
    private void bump(com.rigour.merchant.application.port.out.StoreLifecycleStore.Cycle c,Instant now){
        jdbc.update("UPDATE crm_store_ownership SET revision=revision+1,updated_at=?,next_check_at=? WHERE tenant_id=? AND id=?",ts(now),ts(now),c.tenant(),c.id());
        jdbc.update("UPDATE crm_store_summary SET ownership_revision=?,revision=revision+1,updated_at=? WHERE tenant_id=? AND store_id=?",c.revision()+1,ts(now),c.tenant(),c.storeId());
    }
    private void event(StoreScope s,String store,String ownership,long object,String type,String reason,Instant now){jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,actor_user_id,actor_employee_id,occurred_at,request_id,event_seq,reason) VALUES(?,?,?,?,'VISIT',?,?,?,?,?,?,1,?)",IdWorker.getId(),tenant(s),store,ownership,object,type,s.access().userId(),s.access().employeeId(),ts(now),UUID.randomUUID().toString(),reason);}
    private static BigDecimal snapshotCoordinate(tools.jackson.databind.JsonNode node,int limit){
        BigDecimal value=node.isNumber() || node.isString()?node.asDecimal(null):null;
        if(value==null || value.abs().compareTo(BigDecimal.valueOf(limit))>0)
            throw new StateConflictException("本次拜访缺少有效的门店定位快照");
        return value;
    }
    private record Point(BigDecimal longitude,BigDecimal latitude) {}
    private static Point gcjPoint(BigDecimal lng,BigDecimal lat,String system,List<Origin> conversions){
        if("GCJ02".equals(system))return new Point(lng,lat);
        if(!"WGS84".equals(system))throw new StateConflictException("门店定位坐标系无效");
        // Only accept a conversion of the exact point read under the store lock.
        for(var p:conversions)
            if(p.gpsLongitude()==lng.doubleValue() && p.gpsLatitude()==lat.doubleValue())
                return new Point(BigDecimal.valueOf(p.gcjLongitude()),BigDecimal.valueOf(p.gcjLatitude()));
        throw new StateConflictException("门店定位已变更，请重新开始拜访");
    }
    private static double distance(BigDecimal lng,BigDecimal lat,BigDecimal slng,BigDecimal slat){double a=Math.sin(Math.toRadians(lat.subtract(slat).doubleValue())/2),b=Math.sin(Math.toRadians(lng.subtract(slng).doubleValue())/2);return 6371000*2*Math.asin(Math.min(1,Math.sqrt(a*a+Math.cos(Math.toRadians(lat.doubleValue()))*Math.cos(Math.toRadians(slat.doubleValue()))*b*b)));}
    private static Timestamp ts(Instant i){return i==null?null:Timestamp.from(i);}
    private static Long number(Object v){return v==null?null:((Number)v).longValue();}
    private static Instant instant(Object t){return t==null?null:t instanceof Timestamp stamp?stamp.toInstant():((java.time.LocalDateTime)t).toInstant(java.time.ZoneOffset.UTC);}
}
