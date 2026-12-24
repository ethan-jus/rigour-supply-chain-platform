package com.rigour.integration.application.service.wecom;

import com.rigour.integration.api.v1.model.*;
import com.rigour.integration.application.service.wecom.SceneStore.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.merchant.api.v1.model.WecomScene.*;
import static com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.sync.RecordEnvelope;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class WecomSceneService {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final ScopeConfig scopes;
    private final EventConfig callbacks;
    private final EventStore events;
    private final EmployeeScopeService verifier;
    private final ScopeStore staff;
    private final SceneStore scenes;
    private final Provider provider;
    private final Environment env;
    private final Set<String> flags;
    private final int limit;
    public WecomSceneService(ScopeConfig scopes,EventConfig callbacks,EventStore events,EmployeeScopeService verifier,
            ScopeStore staff,SceneStore scenes,Provider provider,Environment env,
            @Value("${rigour.wecom.scene-actions:}") Set<String> flags,@Value("${rigour.wecom.scene-limit:0}") int limit){
        this.scopes=scopes;this.callbacks=callbacks;this.events=events;this.verifier=verifier;this.staff=staff;
        this.scenes=scenes;this.provider=provider;this.env=env;this.flags=flags;this.limit=limit;
    }
    private static String fence(Domain d){return WecomDelivery.fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope());}
    private boolean on(Domain d,String action){return flags.contains(d.tenant()+"/"+fence(d)+"/"+action);}
    private static void require(boolean ok){if(!ok)throw new AuthorizationDeniedException(PERMISSION);}
    private Owner owner(Call c){
        var v=c.visit();
        require(scopes.isDownstreamEnabled() && callbacks.isEnabled() && callbacks.isConsume() && callbacks.isNotifyCrm());
        Owner found=null;
        for(var d:scopes.getDomains()){
            if(!d.tenant().equals(v.tenant()) || !d.callbackReady() || callbacks.getRoutes().stream().noneMatch(r->r.owns(d)))continue;
            if(!switch(c.action()){
                case CREATE -> on(d,"create") && on(d,"show");
                case CURRENT,IMAGE -> on(d,"show");
                case SCANS,FRIENDS -> on(d,"candidates");
                case SELECT -> on(d,"candidates") && on(d,"confirm");
                default -> false;
            })continue;
            var b=staff.bindings(d).get(v.employee());
            if(b==null)continue;
            var current=events.current(d,b.userid());
            if(current==null || current.paused() || !v.employee().equals(current.employee()) || b.revision()!=current.revision())continue;
            require(found==null && events.confirmed(d,current.generation()));
            var decision=verifier.resolveCurrent(d,new WecomScope.Request(v.tenant(),d.corpId(),d.agentId(),d.scopeId(),
                    d.identityScope(),v.employee(),b.userid(),current.generation(),b.revision()));
            require(decision.allowed() && !decision.paused() && decision.generation()==current.generation()
                    && decision.bindingRevision()==b.revision());
            long fenceExpiry=Math.min(decision.observedAt().plusSeconds(900).toEpochMilli(),decision.expiresAt().toEpochMilli());
            long until=Math.min(c.deadline(),Math.min(v.cutoff(),fenceExpiry));
            require(until>System.currentTimeMillis());
            found=new Owner(d,b.userid(),new Grant(fence(d),current.generation(),b.revision(),ScopeConfig.hash(b.userid()),until));
        }
        require(found!=null);
        return found;
    }
    private void recheck(Call c,Owner o){
        var current=owner(c);
        require(current.domain().equals(o.domain()) && current.user().equals(o.user())
                && current.grant().binding()==o.grant().binding() && current.grant().generation()==o.grant().generation()
                && o.grant().until()>System.currentTimeMillis());
    }
    public Answer handle(Encrypted body){
        var a=AuthorizationContext.requireCurrent();
        require("SERVICE".equals(a.principalScope()) && a.tenantId()!=null && a.permissions().contains(PERMISSION)
                && UUID.nameUUIDFromBytes(("service:"+SALES).getBytes(StandardCharsets.UTF_8)).equals(a.principalId()));
        Call c;
        try{
            c=JSON.readValue(RecordEnvelope.open(env.getRequiredProperty("WECOM_SCENE_TRANSPORT_KEY"),
                    PATH+a.tenantId(),body.bytes()),Call.class);
        }catch(RuntimeException invalid){throw new AuthorizationDeniedException(PERMISSION);}
        long now=System.currentTimeMillis();
        require(c.visit().tenant().equals(a.tenantId().toString()) && c.deadline()>now && c.deadline()<=now+30000);
        if(c.action()==Action.END){
            scenes.close(c.visit());
            return new Answer(null,null,"CLOSED",0,null,List.of(),null);
        }
        var o=owner(c);
        if(c.action()==Action.SCANS || c.action()==Action.FRIENDS || c.action()==Action.SELECT){
            var result=c.action()==Action.SCANS || c.candidate()!=null?scenes.candidates(c,o):
                    new Answer(o.grant(),null,"OK",0,null,List.of(),null);
            recheck(c,o);
            return result;
        }
        var slot=scenes.reserve(c,o,limit,System.currentTimeMillis());
        if(slot.state()!=null){
            Receipt receipt=null;
            boolean valid=false;
            try{
                receipt=provider.create(o,slot.state());
                recheck(c,o);
                valid=true;
            }catch(RuntimeException unavailable){/* Never repeat an ambiguous create. */}
            slot=scenes.finish(o,slot.id(),receipt,valid,System.currentTimeMillis());
        }
        String image=null;
        if(c.action()==Action.IMAGE && slot.receipt()!=null){
            image=provider.image(slot.receipt());
            slot=scenes.reserve(c,o,limit,System.currentTimeMillis());
            if(!"ACTIVE".equals(slot.phase()))image=null;
        }
        recheck(c,o);
        String status=c.action()==Action.IMAGE && image==null && "ACTIVE".equals(slot.phase())?"IMAGE_UNAVAILABLE":slot.phase();
        return new Answer(o.grant(),slot.id(),status,slot.expires(),image,List.of(),null);
    }

    @Scheduled(fixedDelayString="${rigour.wecom.scene-delay-ms:5000}")
    public void sweep(){
        for(var d:scopes.getDomains())try{
            scenes.expire(d,System.currentTimeMillis());
            if(!on(d,"recycle"))continue;
            var job=scenes.claim(d,System.currentTimeMillis());
            if(job==null)continue;
            boolean removed=false;
            try{removed=provider.remove(d,job.receipt());}
            finally{scenes.complete(job,removed,System.currentTimeMillis());}
        }catch(RuntimeException unavailable){
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("企微场景码回收未完成，等待重试");
        }
    }
    private boolean can(Domain d,String action){
        String permission="integration:wecom-scene:"+action;
        var actor=AuthorizationContext.requireCurrent();
        return "TENANT".equals(actor.principalScope()) && d.tenantId().equals(actor.tenantId())
                && AuthorizationContext.hasPermission(permission) && SupplyAuthorizationContext.requireAction(permission)
                .clauses().stream().anyMatch(clause->EmployeeScopeService.covers(clause,d.departmentId()));
    }
    private Domain domain(String scope){
        return scopes.getDomains().stream().filter(d->d.scopeId().equals(scope) && can(d,"read")).findFirst()
                .orElseThrow(()->new AuthorizationDeniedException("integration:wecom-scene:read"));
    }
    public Summary report(String scope){
        var d=domain(scope);
        return scenes.report(d,limit,on(d,"retry") && on(d,"recycle") && can(d,"retry"));
    }
    public void retry(String scope,UUID id,long revision){
        var d=domain(scope);
        require(on(d,"retry") && on(d,"recycle") && can(d,"retry"));
        scenes.retry(d,id,revision,AuthorizationContext.requireCurrent().userId());
    }
}
