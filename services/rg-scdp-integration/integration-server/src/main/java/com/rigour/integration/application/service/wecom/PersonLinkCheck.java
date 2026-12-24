package com.rigour.integration.application.service.wecom;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.integration.api.v1.model.*;
import com.rigour.shared.context.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class PersonLinkCheck {
    private final ScopeConfig config;
    private final ScopeStore bindings;
    private final EventStore events;
    private final EmployeeScopeService verifier;
    private final Environment env;
    public PersonLinkCheck(ScopeConfig config,ScopeStore bindings,EventStore events,EmployeeScopeService verifier,Environment env){
        this.config=config;this.bindings=bindings;this.events=events;this.verifier=verifier;this.env=env;
    }
    private static void require(boolean ok){if(!ok)throw new AuthorizationDeniedException(VERIFY);}
    public Receipt verify(Envelope body){
        var a=AuthorizationContext.requireCurrent();
        require("SERVICE".equals(a.principalScope()) && a.tenantId()!=null && a.permissions().contains(VERIFY)
                && a.principalId().equals(UUID.nameUUIDFromBytes(("service:"+WecomScope.CRM).getBytes(StandardCharsets.UTF_8)))
                && body!=null && a.tenantId().toString().equals(body.tenant()) && config.isDownstreamEnabled());
        String key=env.getRequiredProperty(KEY);
        require(valid(CHECK,body,key));
        Check q;
        try{q=new ObjectMapper().readValue(body.body(),Check.class);}
        catch(RuntimeException bad){throw new AuthorizationDeniedException(VERIFY);}
        require(q!=null && body.tenant().equals(q.tenant()) && q.nonce()!=null && q.command()!=null
                && q.deadline()>System.currentTimeMillis() && q.deadline()<=System.currentTimeMillis()+30000);
        for(var d:config.getDomains()){
            if(!d.tenant().equals(q.tenant()) || !d.identityScope().equals(q.identityScope())
                    || !WecomDelivery.fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope()).equals(q.scope()))continue;
            var binding=bindings.bindings(d).get(q.employee());
            require(binding!=null && binding.revision()==q.binding() && ScopeConfig.hash(binding.userid()).equals(q.accountHash()));
            var current=events.current(d,binding.userid());
            require(current!=null && !current.paused() && q.employee().equals(current.employee()) && current.revision()==q.binding()
                    && current.generation()==q.generation() && events.confirmed(d,q.generation()));
            var request=new WecomScope.Request(q.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),
                    q.employee(),binding.userid(),q.generation(),q.binding());
            var result=verifier.resolveCurrent(d,request);
            require(result.allowed() && !result.paused() && result.generation()==q.generation()
                    && result.bindingRevision()==q.binding() && result.lastSuccessRun()!=null
                    && current.equals(events.current(d,binding.userid())) && events.confirmed(d,q.generation()));
            long until=Math.min(q.deadline(),Math.min(result.expiresAt().toEpochMilli(),result.observedAt().plusSeconds(900).toEpochMilli()));
            require(until>System.currentTimeMillis());
            return receipt(CHECK,body,"VERIFIED",until,key);
        }
        throw new AuthorizationDeniedException(VERIFY);
    }
}
