package com.rigour.integration.application.service.wecom;

import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.EventStore.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class EventAdmin {
    private final EventStore store;
    private final ScopeConfig scopes;
    private final EventConfig config;
    private static final String PREFIX="integration:wecom-events:";
    public EventAdmin(EventStore store,ScopeConfig scopes,EventConfig config){
        this.store=store;this.scopes=scopes;this.config=config;
    }
    public record Choice(String scopeId,String label){}
    private boolean can(Domain d,String action,boolean all){
        var a=AuthorizationContext.requireCurrent();
        String permission=PREFIX+action;
        if(!"TENANT".equals(a.principalScope()) || !d.tenantId().equals(a.tenantId()) ||
                !AuthorizationContext.hasPermission(permission))return false;
        return SupplyAuthorizationContext.requireAction(permission).clauses().stream().anyMatch(c->
                EmployeeScopeService.covers(c,d.departmentId()) && (!all || "ALL".equals(c.scopeMode())));
    }
    private Domain domain(String id){
        return scopes.getDomains().stream().filter(d->d.scopeId().equals(id)&&can(d,"read",false)).findFirst()
                .orElseThrow(()->new AuthorizationDeniedException(PREFIX+"read"));
    }
    public List<Choice> choices(){
        SupplyAuthorizationContext.requireAction(PREFIX+"read");
        return scopes.getDomains().stream().filter(d->can(d,"read",false)).map(d->new Choice(d.scopeId(),d.label())).toList();
    }
    public Report list(String id,int page,int size){
        var d=domain(id);
        if(page<1 || size<1 || size>100)throw new RequestValidationException("请检查分页");
        return store.report(d,page,size,can(d,"read",true),config.isRetry()&&can(d,"retry",false),
                config.isRetry()&&can(d,"dismiss",false));
    }
    public void operate(UUID id,Action cmd,boolean dismiss){
        var d=domain(cmd.scopeId());
        String action=dismiss?"dismiss":"retry";
        if(!config.isRetry() || !can(d,action,false))throw new AuthorizationDeniedException(PREFIX+action);
        if(cmd.requestId()==null || cmd.revision()<1 || !EmployeeScopeService.evidence(cmd.reason())
                || (dismiss?!cmd.impactVerified() || cmd.evidence()==null || !cmd.evidence().matches("[A-Za-z0-9_-]{3,60}")
                || !EmployeeScopeService.evidence(cmd.evidence()):cmd.evidence()!=null))
            throw new RequestValidationException("请检查版本、原因与核查凭证，不得包含手机号");
        store.command(d,AuthorizationContext.requireCurrent().userId(),id,cmd,dismiss);
    }
}
