package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import static com.rigour.integration.application.service.wecom.ScopeConfig.*;
import static com.rigour.integration.api.v1.model.WecomScope.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class EmployeeScopeService {
    private static final String PREFIX="integration:wecom-scope:";
    private final ScopeConfig config;
    private final ScopeStore store;
    private final ScopeAudit audit;
    public EmployeeScopeService(ScopeConfig config,ScopeStore store,ScopeAudit audit){
        this.config=config;this.store=store;this.audit=audit;
    }
    private static void require(boolean ok){
        if (!ok) throw new AuthorizationDeniedException("wecom-employee-scope");
    }
    private static void valid(boolean ok){
        if (!ok) throw new RequestValidationException("请检查核对范围、版本和确认依据");
    }

    static boolean covers(SupplyAuthorizationView.Clause c,String department) {
        return "EMPLOYEE".equals(c.objectType()) && Set.of("NONE","ALL").contains(c.regions().mode())
                && Set.of("NONE","ALL").contains(c.warehouses().mode())
                && ("ALL".equals(c.scopeMode()) && "ALL".equals(c.departments().mode())
                || "DEPARTMENT".equals(c.scopeMode()) && "SPECIFIED".equals(c.departments().mode())
                    && c.departments().references().contains(department));
    }

    private boolean allowed(Domain d,String action) {
        var actor=AuthorizationContext.requireCurrent();
        String permission=PREFIX+action;
        if (!"TENANT".equals(actor.principalScope()) || !d.tenantId().equals(actor.tenantId())
                || !AuthorizationContext.hasPermission(permission)) return false;
        var policy=SupplyAuthorizationContext.requireAction(permission);
        return policy.clauses().stream().anyMatch(c->covers(c,d.departmentId()));
    }
    private Domain domain(String scopeId) {
        return config.getDomains().stream().filter(d->d.scopeId().equals(scopeId) && allowed(d,"read"))
                .findFirst().orElseThrow(()->new AuthorizationDeniedException(PREFIX+"read"));
    }
    public List<Choice> choices(){
        require("TENANT".equals(AuthorizationContext.requireCurrent().principalScope()));
        SupplyAuthorizationContext.requireAction(PREFIX+"read");
        return config.getDomains().stream().filter(d->allowed(d,"read")).map(d->new Choice(d.scopeId(),d.label(),
                d.corpId(),d.agentId(),d.departmentId(),d.callbackReady(),config.isChecksEnabled() && allowed(d,"check"),
                config.isBindingsEnabled() && allowed(d,"bind") && allowed(d,"identify"),allowed(d,"identify"))).toList();
    }
    public Report report(String scope,String filter,int page,int size){
        var d=domain(scope);
        valid(page>0 && size>0 && size<=100 && Set.of("ALL","GAP","CANDIDATE","ALIGNED","EXTRA","UNKNOWN").contains(filter));
        return store.report(d,filter,page,size,allowed(d,"identify"));
    }
    static boolean evidence(String value){
        return identifier(value) && !value.replaceAll("[ -]","").matches(".*1[3-9][0-9]{9}.*");
    }
    public Result check(Check c){
        valid(c!=null && c.requestId()!=null);
        var d=domain(c.scopeId());
        require(config.isChecksEnabled() && allowed(d,"check"));
        if (c.acceptShrinkRun()!=null) {
            require(config.isBindingsEnabled() && allowed(d,"bind"));
            valid(evidence(c.reason()));
        } else valid(c.reason()==null);
        var lease=store.begin(d,AuthorizationContext.requireCurrent().userId(),c);
        if (lease.acquired()) {
            var run=lease.result().runId();
            Thread.startVirtualThread(()->{
                try {
                    var result=audit.scan(d,run,store.bindings(d));
                    store.complete(d,run,result,c);
                } catch (Failure failure) {store.fail(d,run,failure.getMessage());}
                catch (RuntimeException ex) {store.fail(d,run,"CHECK_FAILED");}
            });
        }
        return lease.result();
    }
    public Result bind(Confirm c){
        valid(c!=null && c.requestId()!=null && c.runId()!=null && number(c.employeeId()) && identifier(c.userid())
                && evidence(c.evidence()) && c.employeeRevision()>0 && c.bindingRevision()>=0);
        var d=domain(c.scopeId());
        require(config.isBindingsEnabled() && allowed(d,"bind") && allowed(d,"identify"));
        UUID actor=AuthorizationContext.requireCurrent().userId();
        if (!store.replay(d,actor,c)) {
            try {
                store.validateCandidate(d,c);
                long version=audit.recheck(d,c);
                store.verifyStaff(d,c.runId(),c.employeeId(),c.employeeRevision(),version);
                store.bind(d,actor,c);
            } catch (Failure failure) {
                store.pause(d,c.runId());
                throw new StateConflictException("员工在职或授权证据已变化，已暂停，请重新核对");
            } catch (DuplicateKeyException ex) {
                throw new StateConflictException("员工身份、可见权限或绑定已变化，请重新核对");
            }
        }
        return new Result(c.runId(),"CONFIRMED");
    }

    // Recheck employment outside the transaction, then read the fence again before issuing a lease.
    private Decision resolveCurrent(Domain d,Request q) {
        var prior=store.resolve(d,q);
        if (!prior.allowed()) return prior;
        try {
            var active=audit.staff(d);
            var person=active.people().stream().filter(p->p.employeeId().equals(q.employeeId()) && p.assigned())
                    .findFirst().orElseThrow(()->new Failure("HR_DRIFT"));
            store.verifyStaff(d,prior.lastSuccessRun(),q.employeeId(),person.revision(),active.version());
            return store.resolve(d,q);
        } catch (Failure unavailable) {
            store.pause(d,prior.lastSuccessRun());
            return new Decision(q,false,"HR_UNAVAILABLE",true,prior.lastSuccessRun(),prior.generation(),0,null,Instant.now());
        }
    }

    public Decision resolve(Request q) {
        var a=AuthorizationContext.requireCurrent();
        require("SERVICE".equals(a.principalScope()) && a.tenantId()!=null && a.permissions().contains(PERMISSION)
                && a.principalId().equals(UUID.nameUUIDFromBytes(("service:"+CRM).getBytes(StandardCharsets.UTF_8)))
                && q!=null && a.tenantId().toString().equals(q.tenantId()));
        valid(number(q.employeeId()) && identifier(q.userid()) && q.bindingRevision()>0 && q.generation()>0);
        if (config.isDownstreamEnabled()) {
            for (var d:config.getDomains()) if (d.tenantId().equals(a.tenantId()) && d.scopeId().equals(q.scopeId())
                    && d.corpId().equals(q.corpId()) && d.agentId().equals(q.agentId()) && d.identityScope().equals(q.identityScope()))
                return resolveCurrent(d,q);
        }
        return new Decision(q,false,"UNAVAILABLE",true,null,0,0,null,Instant.now());
    }
}
