package com.rigour.merchant.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.api.v1.model.StoreWorkModels.RefreshResult;
import com.rigour.merchant.application.port.out.StoreLifecycleStore;
import com.rigour.merchant.domain.store.OwnershipProtection;
import com.rigour.merchant.domain.store.OwnershipProtection.Policy;
import com.rigour.order.api.v1.model.StoreOrderFacts;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcStoreLifecycleStore implements StoreLifecycleStore {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.rigour.shared.cache.QueryCache queryCache = com.rigour.shared.cache.QueryCache.disabled();

    private static final String CYCLES = "SELECT o.*,p.first_visit_hours,p.followup_days,p.cooperating_days,p.return_cooldown_hours FROM crm_store_ownership o JOIN crm_pool_policy p ON p.tenant_id=o.tenant_id AND p.id=o.policy_id";
    private final JdbcTemplate jdbc;
    private final JdbcStorePoolStore policies;
    public JdbcStoreLifecycleStore(JdbcTemplate jdbc,JdbcStorePoolStore policies) { this.jdbc=jdbc;this.policies=policies; }
    @Override public List<Cycle> pending(int limit, Instant now) {
        return jdbc.query(CYCLES+" WHERE o.ended_at IS NULL AND o.next_check_at<=? ORDER BY o.next_check_at,o.id LIMIT ?",this::cycle,ts(now),Math.min(limit,100));
    }
    @Override public List<Cycle> dueForOwner(String tenant, String employee, Instant now) {
        return jdbc.query(CYCLES + " WHERE o.tenant_id=? AND o.owner_employee_id=? AND o.ended_at IS NULL"
                + " AND o.deadline_at<=? AND (o.hold_reason IS NULL OR o.hold_until<=?) ORDER BY o.store_id",
                this::cycle, tenant, employee, ts(now), ts(now));
    }
    @Override public Cycle current(String tenant,String store) {
        var rows=jdbc.query(CYCLES+" WHERE o.tenant_id=? AND o.store_id=? AND o.ended_at IS NULL",this::cycle,tenant,store);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private Cycle cycle(ResultSet r,int n)throws SQLException {
        return new Cycle(r.getString("tenant_id"),r.getString("store_id"),r.getString("id"),r.getString("owner_employee_id"),r.getLong("revision"),r.getTimestamp("started_at").toInstant(),r.getTimestamp("deadline_at").toInstant(),new Policy(r.getInt("first_visit_hours"),r.getInt("followup_days"),r.getInt("cooperating_days"),r.getInt("return_cooldown_hours")));
    }
    private boolean unchanged(Cycle expected) {
        jdbc.queryForList("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",expected.tenant(),expected.storeId());
        var actual=current(expected.tenant(),expected.storeId());
        return actual!=null&&actual.id().equals(expected.id())&&actual.revision()==expected.revision();
    }
    private RefreshResult stale(Cycle c) { return new RefreshResult(c.id(),"RETRY",null,null,null); }
    @Override @Transactional public RefreshResult hold(Cycle c,Instant now) {
        queryCache.changed(c.tenant());
        if(!unchanged(c))return stale(c);
        return setHold(c,now,"SOURCE_UNAVAILABLE");
    }
    private RefreshResult setHold(Cycle c,Instant now,String reason) {
        int changed=jdbc.update("UPDATE crm_store_ownership SET hold_reason=?,hold_until=?,next_check_at=?,updated_at=? WHERE tenant_id=? AND id=? AND (hold_reason IS NULL OR hold_reason<>?)",reason,ts(now.plusSeconds(60)),ts(now.plusSeconds(60)),ts(now),c.tenant(),c.id(),reason);
        jdbc.update("UPDATE crm_store_ownership SET hold_until=?,next_check_at=? WHERE tenant_id=? AND id=?",ts(now.plusSeconds(60)),ts(now.plusSeconds(60)),c.tenant(),c.id());
        if(changed>0)event(c,"RECOVERY_HELD",reason,now);
        return new RefreshResult(c.id(),"HOLD",null,c.deadline(),reason);
    }
    @Override @Transactional public RefreshResult reconcile(Cycle c,StoreOrderFacts facts,Instant now) {
        queryCache.changed(c.tenant());
        if(!unchanged(c))return stale(c);
        if(!c.tenant().equals(facts.tenantId())||!c.storeId().equals(facts.storeId())||!c.id().equals(facts.ownershipId()))throw new IllegalArgumentException("订单事实范围错误");
        var before=visibleState(c);
        var visits=jdbc.queryForList("SELECT id,qualified_at FROM crm_visit WHERE tenant_id=? AND ownership_id=? AND salesperson_id=? AND status_code='EFFECTIVE' ORDER BY qualified_at DESC,id DESC LIMIT 1",c.tenant(),c.id(),c.employeeId());
        String visitId=visits.isEmpty()?null:visits.getFirst().get("id").toString();
        Instant visit=visits.isEmpty()?null:instant(visits.getFirst().get("qualified_at"));
        var order=facts.orders().stream().filter(f->c.id().equals(f.ownershipId())&&c.employeeId().equals(f.salespersonId()))
                .filter(f->f.effectiveAt()!=null&&!f.effectiveAt().isBefore(c.startedAt())&&!f.effectiveAt().isAfter(now))
                .max(java.util.Comparator.comparing(StoreOrderFacts.Fact::effectiveAt)).orElse(null);
        var window=OwnershipProtection.calculate(c.policy(),c.startedAt(),protectionVisitAt(c,now),order==null?null:order.effectiveAt());
        // 只投影已确认的新链路事实，不把尚未迁移的订单窗口标为 COMPLETE。
        projectOrders(c.tenant(),c.storeId(),facts.firstStoreOrderAt(),facts.lastStoreOrderAt(),now,window.phase(),window.deadline(),c.revision()+1);
        jdbc.update("UPDATE crm_store_ownership SET phase=?,deadline_at=?,last_valid_visit_id=?,last_valid_visit_at=?,last_valid_order_id=?,last_valid_order_at=?,revision=revision+1,updated_at=?,updated_by='CRM_LIFECYCLE',next_check_at=? WHERE tenant_id=? AND id=?",window.phase(),ts(window.deadline()),visitId,ts(visit),order==null?null:order.orderId(),ts(order==null?null:order.effectiveAt()),ts(now),ts(now.plusSeconds(60)),c.tenant(),c.id());
        if(window.expired(now)) {
            // A capture heartbeat confirms the visit is still on site. Only a terminal event or checkout ends it.
            boolean onSite=jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM crm_visit WHERE tenant_id=? AND ownership_id=?
                        AND capture_ref IS NOT NULL AND checkin_accepted_at<? AND checked_out_at IS NULL
                        AND status_code='IN_PROGRESS')
                    """,Boolean.class,c.tenant(),c.id(),ts(window.deadline()));
            if(onSite){
                // Recording the hold alone must not invalidate the store revision of the open visit form.
                before.put("hold_reason","VISIT_IN_PROGRESS");
                return finish(c,before,setHold(c,now,"VISIT_IN_PROGRESS"));
            }
            boolean pendingCapture=jdbc.queryForObject("SELECT COUNT(*) FROM crm_visit WHERE tenant_id=? AND ownership_id=? AND capture_ref IS NOT NULL AND status_code='IN_PROGRESS' AND (capture_synced_at IS NULL OR capture_synced_at<?)",Long.class,c.tenant(),c.id(),ts(window.deadline()))>0;
            if(pendingCapture)return finish(c,before,setHold(c,now,"SOURCE_UNAVAILABLE"));
            boolean pendingVisit=jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM crm_visit WHERE tenant_id=? AND ownership_id=?
                        AND status_code='SUBMITTED' AND checked_out_at IS NULL AND checkin_accepted_at<?
                        AND submitted_at IS NOT NULL AND (submitted_at<? OR
                            (capture_ref IS NOT NULL AND review_source='AUTOMATIC' AND verification_state='PROCESSING')))
                    """,Boolean.class,c.tenant(),c.id(),ts(window.deadline()),ts(window.deadline()));
            if(pendingVisit||facts.pendingAuthorization())return finish(c,before,setHold(c,now,pendingVisit?"PENDING_REVIEW":"PENDING_ORDER"));
            jdbc.update("UPDATE crm_store_ownership SET ended_at=?,end_reason=?,cooldown_until=?,hold_reason=NULL,hold_until=NULL WHERE tenant_id=? AND id=?",ts(now),window.expiryReason(),ts(now.plusSeconds(c.policy().cooldownHours()*3600L)),c.tenant(),c.id());
            jdbc.update("UPDATE crm_store_summary SET current_ownership_id=NULL,owner_employee_id=NULL,owner_employee_code=NULL,ownership_revision=NULL,phase=NULL,deadline_at=NULL WHERE tenant_id=? AND store_id=? AND current_ownership_id=?",c.tenant(),c.storeId(),c.id());
            event(c,"AUTO_RELEASED",window.expiryReason(),now);
            return finish(c,before,new RefreshResult(c.id(),"RELEASED",window.phase(),window.deadline(),null));
        }
        jdbc.update("UPDATE crm_store_ownership SET hold_reason=NULL,hold_until=NULL WHERE tenant_id=? AND id=?",c.tenant(),c.id());
        if(!c.deadline().equals(window.deadline()))event(c,"PROTECTION_UPDATED",window.phase(),now);
        return finish(c,before,new RefreshResult(c.id(),"PROTECTED",window.phase(),window.deadline(),null));
    }
    // Protection follows completed visits; effective-visit metrics remain separate.
    Instant protectionVisitAt(Cycle c,Instant now) {
        var rows=jdbc.queryForList("SELECT checkin_accepted_at FROM crm_visit WHERE tenant_id=? AND store_id=? AND ownership_id=? AND salesperson_id=? AND submitted_at IS NOT NULL AND checked_out_at IS NOT NULL AND status_code IN ('SUBMITTED','EFFECTIVE','INVALID') AND COALESCE(review_source,'') NOT IN ('CANCELLED','RISK','WORK_DAY_CUTOFF','PERMISSION_LOST') AND checkin_accepted_at>=? AND checkin_accepted_at<=? AND submitted_at<=? AND checked_out_at<=? ORDER BY checkin_accepted_at DESC,id DESC LIMIT 1",c.tenant(),c.storeId(),c.id(),c.employeeId(),ts(c.startedAt()),ts(now),ts(now),ts(now));
        return rows.isEmpty()?null:instant(rows.getFirst().get("checkin_accepted_at"));
    }
    public void projectOrders(String tenant,String store,Instant first,Instant last,Instant now) {
        projectOrders(tenant,store,first,last,now,null,null,null);
    }
    private void projectOrders(String tenant,String store,Instant first,Instant last,Instant now,
                               String phase,Instant deadline,Long revision) {
        var policy=policies.currentPolicy(tenant);
        if(policy==null)throw new com.rigour.shared.core.exception.StateConflictException("客户保护规则尚未配置");
        // 归店历史仅在计算展示日期时合并。上方 OwnershipProtection 已按本轮销售本人实际成交独立计算。
        var linked=jdbc.queryForMap("""
                SELECT linked_first_order_at,linked_last_order_at FROM crm_store_summary
                WHERE tenant_id=? AND store_id=? FOR UPDATE
                """,tenant,store);
        var linkedFirst=instant(linked.get("linked_first_order_at"));
        var linkedLast=instant(linked.get("linked_last_order_at"));
        if(linkedFirst!=null && (first==null || linkedFirst.isBefore(first)))first=linkedFirst;
        if(linkedLast!=null && (last==null || linkedLast.isAfter(last)))last=linkedLast;
        // 轮询保留归属版本的并发保护，订单状态和保护期只写一次汇总行。
        Instant expires=last==null?null:last.plusSeconds(policy.activityDays()*86400L);
        jdbc.update("""
                UPDATE crm_store_summary q
                SET q.cooperation_status=IF(? IS NOT NULL,'COOPERATED','NEVER'),
                    q.first_cooperated_at=?,
                    q.last_order_at=?,q.order_synced_at=?,q.activity_status=?,q.activity_expires_at=?,
                    q.phase=COALESCE(?,q.phase),q.deadline_at=COALESCE(?,q.deadline_at),
                    q.ownership_revision=COALESCE(?,q.ownership_revision),q.updated_at=IF(? IS NULL,q.updated_at,?)
                WHERE q.tenant_id=? AND q.store_id=?
                """,ts(first),ts(first),ts(last),ts(now),expires!=null&&expires.isAfter(now)?"ACTIVE":"UNKNOWN",
                ts(expires),phase,ts(deadline),revision,revision,ts(now),tenant,store);
    }
    private Map<String,Object> visibleState(Cycle c) {
        return jdbc.queryForMap("SELECT q.current_ownership_id,q.owner_employee_id,q.phase,q.deadline_at,q.cooperation_status,q.first_cooperated_at,q.last_order_at,q.activity_status,q.activity_expires_at,q.valid_visit_count,q.first_valid_visit_at,q.last_visit_at,o.hold_reason FROM crm_store_summary q LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.id=q.current_ownership_id WHERE q.tenant_id=? AND q.store_id=?",c.tenant(),c.storeId());
    }
    private RefreshResult finish(Cycle c,Map<String,Object> before,RefreshResult result) {
        // 轮询时间和内部归属版本不是门店变更；仍保留归属版本以拒绝过期的回收任务。
        if(!before.equals(visibleState(c)))jdbc.update("UPDATE crm_store_summary SET revision=revision+1 WHERE tenant_id=? AND store_id=?",c.tenant(),c.storeId());
        return result;
    }
    private void event(Cycle c,String type,String reason,Instant now) {
        jdbc.update("INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,actor_user_id,occurred_at,reason,request_id,event_seq) VALUES(?,?,?,?,'OWNERSHIP',?,?,'CRM_LIFECYCLE',?,?,?,1)",IdWorker.getId(),c.tenant(),c.storeId(),c.id(),c.id(),type,ts(now),reason,java.util.UUID.randomUUID().toString());
    }
    private static Instant instant(Object t){return t==null?null:t instanceof Timestamp stamp?stamp.toInstant():((java.time.LocalDateTime)t).toInstant(java.time.ZoneOffset.UTC);}
    private static Timestamp ts(Instant i) { return i==null?null:Timestamp.from(i); }

    @Override public List<Holder> holders() {
        return jdbc.query("SELECT DISTINCT tenant_id,owner_employee_id FROM crm_store_summary WHERE current_ownership_id IS NOT NULL AND owner_employee_id IS NOT NULL ORDER BY tenant_id,owner_employee_id",
                (r,n) -> new Holder(r.getString(1), r.getLong(2)));
    }

    @Override public List<Cycle> holdings(Holder holder) {
        return jdbc.query(CYCLES+" WHERE o.tenant_id=? AND o.owner_employee_id=? AND o.ended_at IS NULL ORDER BY o.store_id",
                this::cycle, holder.tenant(), holder.employee());
    }

    @Override @Transactional
    public boolean releaseDeparted(Cycle cycle, Instant now) {
        jdbc.queryForList("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",cycle.tenant(),cycle.storeId());
        int ended = jdbc.update("""
                UPDATE crm_store_ownership SET ended_at=?,end_reason='EMPLOYEE_LEFT',cooldown_until=NULL,
                  hold_reason=NULL,hold_until=NULL,updated_at=?,updated_by='CRM_LIFECYCLE',revision=revision+1
                WHERE tenant_id=? AND store_id=? AND id=? AND owner_employee_id=? AND ended_at IS NULL
                """,ts(now),ts(now),cycle.tenant(),cycle.storeId(),cycle.id(),cycle.employeeId());
        if (ended == 0) return false;
        if (jdbc.update("""
                UPDATE crm_store_summary SET current_ownership_id=NULL,owner_employee_id=NULL,owner_employee_code=NULL,
                  ownership_revision=NULL,phase=NULL,deadline_at=NULL,revision=revision+1,updated_at=?
                WHERE tenant_id=? AND store_id=? AND current_ownership_id=? AND owner_employee_id=?
                """,ts(now),cycle.tenant(),cycle.storeId(),cycle.id(),cycle.employeeId()) != 1)
            throw new IllegalStateException("离职交接时门店归属不一致");
        jdbc.update("""
                INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,
                  actor_user_id,occurred_at,reason,request_id,event_seq)
                VALUES(?,?,?,?,'OWNERSHIP',?,'RELEASED','CRM_LIFECYCLE',?,'HR 离职生效，自动退回公海',?,1)
                """,IdWorker.getId(),cycle.tenant(),cycle.storeId(),cycle.id(),cycle.id(),ts(now),"left-"+cycle.id());
        queryCache.changed(cycle.tenant());
        return true;
    }
}
