package com.rigour.integration.application.service.wecom;

import java.time.Instant;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;

@Component
@ConfigurationProperties("rigour.wecom.callbacks")
public class EventConfig {
    public record Route(String ref,UUID tenantId,String corpId,String agentId,String current,
                        String previous,Instant previousUntil,String wrappingVersion) {
        public Route {
            if(ref==null || !ref.matches("[A-Za-z0-9_-]{32,96}") || tenantId==null || !ScopeConfig.identifier(corpId)
                    || !ScopeConfig.number(agentId) || !version(current) || !version(wrappingVersion)
                    || previous!=null && (!version(previous)||previousUntil==null || previous.equals(current)))
                throw new IllegalArgumentException("回调域或密钥版本无效");
        }
        private static boolean version(String v){return v!=null && v.matches("[A-Z0-9_]{1,32}");}
        public boolean owns(Domain d){return tenantId.equals(d.tenantId())&&corpId.equals(d.corpId())&&agentId.equals(d.agentId());}
    }
    private List<Route> routes=List.of();
    private boolean enabled,consume,retry,notifyCrm;
    public void setRoutes(List<Route> list){
        var unique=new HashSet<String>();
        for(var r:list)if(!unique.add(r.ref()))throw new IllegalArgumentException("回调路由重复");
        routes=List.copyOf(list);
    }
    public List<Route> getRoutes(){return routes;}
    public void setEnabled(boolean v){enabled=v;}
    public void setConsume(boolean v){consume=v;}
    public void setRetry(boolean v){retry=v;}
    public void setNotifyCrm(boolean v){notifyCrm=v;}
    public boolean isEnabled(){return enabled;}
    public boolean isConsume(){return consume;}
    public boolean isRetry(){return retry;}
    public boolean isNotifyCrm(){return notifyCrm;}
}
