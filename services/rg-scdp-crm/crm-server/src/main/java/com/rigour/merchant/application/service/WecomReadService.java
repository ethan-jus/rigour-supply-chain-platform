package com.rigour.merchant.application.service;

import static com.rigour.integration.api.v1.model.WecomRead.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.merchant.api.v1.model.WecomStatus.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.application.port.out.WecomReadStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

@Service
public class WecomReadService {
    private final StorePoolService pools;
    private final WecomReadStore store;
    private final Environment env;
    private final Set<String> enabled;
    public WecomReadService(StorePoolService pools,WecomReadStore store,Environment env,
            @Value("${crm.wecom.read-scopes:}") Set<String> enabled){
        this.pools=pools;this.store=store;this.env=env;this.enabled=enabled;
    }
    public Ack renew(Renewal req){
        var a=AuthorizationContext.requireCurrent();var b=req==null?null:req.batch();
        if(b==null || !"SERVICE".equals(a.principalScope()) || !a.permissions().contains(PERMISSION)
                || !UUID.nameUUIDFromBytes(("service:"+WecomDelivery.CLIENT).getBytes(StandardCharsets.UTF_8)).equals(a.principalId())
                || a.tenantId()==null || !a.tenantId().toString().equals(b.tenant()) || !enabled.contains(b.domain()))
            throw new AuthorizationDeniedException(PERMISSION);
        String key=env.getRequiredProperty("WECOM_READ_SIGNING_KEY");
        if(!valid(req,key))throw new AuthorizationDeniedException(PERMISSION);
        validate(b,System.currentTimeMillis());
        store.renew(b);
        return ack(b,key);
    }
    static void validate(Batch b,long now){
        if(b.corp()==null || b.agent()==null || b.scopeId()==null || b.identityScope()==null || b.id()==null || b.verification()==null || b.sequence()<1 || b.generation()<1 || b.observed()>b.issued()+1000
                || b.issued()>now+1000 || b.expires()<=now || b.expires()<=b.issued() || b.expires()>b.issued()+30000
                || b.expires()>b.observed()+900000 || b.parts()==null || b.pages()!=b.parts().size()
                || b.total()<0 || b.total()>100000 || b.pages()!=(b.total()+99)/100)throw invalid();
        var users=new HashSet<String>();var employees=new HashSet<String>();
        int page=0;
        for(var p:b.parts()){
            if(p==null || p.number()!=++page || p.rows()==null || p.rows().size()!=Math.min(100,b.total()-employees.size()))throw invalid();
            for(var e:p.rows()){
                if(e==null || !id(e.id()) || !employees.add(e.id()) || !users.add(e.accountHash()) || e.sealedAccount()==null
                        || e.accountHash()==null || !e.accountHash().matches("[a-f0-9]{64}") || e.sealedAccount().isBlank()
                        || !e.employed() || !e.visible() || e.binding()<1 || e.watermark()<0 || e.watermark()>e.high()
                        || e.uncertain()==null || e.uncertain().stream().anyMatch(v->v==null || !v.matches("[a-f0-9]{64}")) || e.baseline()!=(e.lastFull()>0) || e.lastFull()>b.issued()+1000)throw invalid();
            }
        }
        if(employees.size()!=b.total())throw invalid();
    }
    private static RequestValidationException invalid(){return new RequestValidationException("企微查询或授权批次无效");}
    private static boolean id(String v){return v!=null && v.matches("[1-9][0-9]{0,18}");}
    public Result read(Query q,boolean detail){
        if(q==null || q.contacts()==null || q.identities()==null || q.contacts().isEmpty()==q.identities().isEmpty()
                || !q.contacts().isEmpty() && !id(q.storeId()) || q.storeId()!=null && !id(q.storeId())
                || detail && q.identities().size()!=1)throw invalid();
        var ids=q.contacts().isEmpty()?q.identities():q.contacts();
        if(ids.size()>50 || ids.stream().anyMatch(v->!id(v)) || new HashSet<>(ids).size()!=ids.size())throw invalid();
        String action=switch(Objects.toString(q.view(),"")){
            case "ALL"->"crm:store:library-read";
            case "TEAM"->"crm:pool:team-read";
            case "MINE"->"crm:pool:private-read";
            default->throw invalid();
        };
        if("TEAM".equals(q.view()) && q.storeId()==null)throw invalid();
        var base=pools.scope(action);
        var rights=new HashMap<String,StoreScope>();
        for(String name:List.of("status","identity","notes","copy","account")){
            if(q.statusOnly() && !"status".equals(name) || !detail && Set.of("notes","account","copy").contains(name))continue;
            String grant="crm:store:wecom-"+name;
            if(base.access().permissions().contains(grant)){
                try{
                    var s=pools.scope(grant);
                    if(base.access().tenantId().equals(s.access().tenantId()) && base.access().userId().equals(s.access().userId())
                            && Objects.equals(base.access().employeeId(),s.access().employeeId())
                            && Objects.equals(base.access().version(),s.access().version()))rights.put(name,s);
                }catch(AuthorizationDeniedException denied){/* Optional capabilities fail closed. */}
            }
        }
        if(!rights.containsKey("status") || "MINE".equals(q.view()) && base.access().employeeId()==null)
            throw new AuthorizationDeniedException("crm:store:wecom-status");
        return store.read(base,Map.copyOf(rights),q,detail);
    }

    public WecomScene.Page candidates(WecomScene.Encrypted body){
        var actor=AuthorizationContext.requireCurrent();
        AuthorizationContext.requirePermission(WecomScene.READ);
        WecomScene.Lookup lookup;
        try{
            byte[] bytes=com.rigour.shared.core.sync.RecordEnvelope.open(env.getRequiredProperty("WECOM_SCENE_TRANSPORT_KEY"),
                    WecomScene.CRM+actor.tenantId(),body.bytes());
            lookup=new tools.jackson.databind.ObjectMapper().readValue(bytes,WecomScene.Lookup.class);
        }catch(RuntimeException error){throw invalid();}
        var call=lookup.call();
        var v=call.visit();
        if(!"TENANT".equals(actor.principalScope()) || !v.tenant().equals(actor.tenantId().toString())
                || !v.actor().equals(actor.userId().toString()) || call.deadline()<=System.currentTimeMillis()
                || lookup.answer().grant().until()>call.deadline())throw invalid();
        if(call.action()==WecomScene.Action.SELECT)AuthorizationContext.requirePermission(WecomScene.CONFIRM);
        var base=pools.scope("crm:pool:private-read");
        if(!v.employee().equals(base.access().employeeId()))throw invalid();
        return store.candidates(base,pools.scope("crm:store:wecom-identity"),lookup);
    }
}
