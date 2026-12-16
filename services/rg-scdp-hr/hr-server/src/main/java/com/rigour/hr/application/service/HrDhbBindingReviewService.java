package com.rigour.hr.application.service;
import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrDhbBindingReviewStore;
import com.rigour.shared.context.*;
import org.springframework.stereotype.Service;
import java.util.List;
@Service
public final class HrDhbBindingReviewService {
    private final HrDhbBindingReviewStore store;
    public HrDhbBindingReviewService(HrDhbBindingReviewStore store) { this.store=store; }
    public List<DhbEmployeeBindingBatch.Outcome> reconcile(DhbEmployeeBindingBatch batch) {
        var caller = caller("integration:dhb:write");
        if (!"SERVICE".equals(caller.principalScope()) || !caller.roles().contains("DHB_SYNC_ORCHESTRATOR"))
            throw new AuthorizationDeniedException("dhb-binding-orchestrator");
        if (batch == null || batch.connectorId() == null || batch.staff() == null || batch.staff().size() > 5000
                || batch.staff().stream().anyMatch(s -> s == null || s.sourceId() == null
                        || !s.sourceId().matches("[1-9][0-9]{0,19}") || s.name() == null || s.name().length() > 128
                        || s.accountName() == null || s.accountName().length() > 128 || s.mobile() == null
                        || s.mobile().length() > 32 || s.department() == null || s.department().length() > 128
                        || s.payloadJson() == null || s.payloadJson().length() > 20000)
                || batch.staff().stream().map(DhbEmployeeBindingBatch.Identity::sourceId).distinct().count() != batch.staff().size())
            throw new IllegalArgumentException("订货宝完整员工目录无效");
        return store.reconcile(caller.tenantId().toString(), batch, caller.principalId().toString());
    }
    public List<HrDhbBindingReviewStore.Unmatched> unmatched() {
        var caller=caller("hr:employee:read");
        if (!"TENANT".equals(caller.principalScope())) throw new AuthorizationDeniedException("tenant-caller");
        return store.unmatched(caller.tenantId().toString());
    }
    public void decide(long id, HrDhbBindingReviewStore.Decision decision) {
        var caller=caller("hr:employee:update");
        if (!"TENANT".equals(caller.principalScope())) throw new AuthorizationDeniedException("tenant-caller");
        if (id<=0 || decision==null || decision.ignore()!=(decision.employeeId()==null)
                || decision.reason()==null || decision.reason().isBlank() || decision.reason().length()>300)
            throw new IllegalArgumentException("请选择关联员工或忽略，并填写处理依据");
        store.decide(caller.tenantId().toString(),id,decision,caller.principalId().toString());
    }
    public List<DhbBindingReviewView> pending() {
        var caller=caller("hr:employee:read");
        return store.pending(caller.tenantId().toString());
    }
    public void confirm(long bindingId, DhbBindingReviewCommand command) {
        var caller=caller("hr:employee:update");
        if (!"TENANT".equals(caller.principalScope())) throw new AuthorizationDeniedException("人工确认需要用户身份");
        if (bindingId<=0 || command==null || command.expectedVersion()<1
                || command.targetEmployeeId()==null || command.targetEmployeeId()<=0)
            throw new IllegalArgumentException("关联确认参数无效");
        store.confirm(caller.tenantId().toString(), bindingId, command, caller.principalId().toString());
    }
    private static CallerIdentity caller(String permission) {
        var caller=AuthorizationContext.requireCurrent();
        if(caller.tenantId()==null) throw new AuthorizationDeniedException("tenant-caller");
        AuthorizationContext.requirePermission(permission);
        return caller;
    }
}
