package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.api.v1.model.WecomRead.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class ReadGrantPublisher {
    public interface Journal {Batch issue(Domain d);}
    public interface Sink {Ack renew(Renewal message);}
    private final Journal journal;
    private final Sink sink;
    private final ScopeConfig scopes;
    private final EventConfig callbacks;
    private final Environment env;
    private final Set<String> enabled;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ReadGrantPublisher.class);
    public ReadGrantPublisher(Journal journal,Sink sink,ScopeConfig scopes,EventConfig callbacks,Environment env,
            @Value("${rigour.wecom.read-scopes:}") Set<String> enabled){
        this.journal=journal;this.sink=sink;this.scopes=scopes;this.callbacks=callbacks;this.env=env;this.enabled=enabled;
    }
    @Scheduled(fixedDelay=2000)
    public void publish(){
        if(!scopes.isDownstreamEnabled() || !callbacks.isEnabled() || !callbacks.isConsume() || !callbacks.isNotifyCrm())return;
        for(var d:scopes.getDomains()){
            if(!d.callbackReady() || !enabled.contains(d.tenant()+"/"+WecomDelivery.fenceKey(
                    d.corpId(),d.agentId(),d.scopeId(),d.identityScope())) || callbacks.getRoutes().stream().noneMatch(v->v.owns(d)))continue;
            try{
                var b=journal.issue(d);
                if(b==null)continue;
                String secret=env.getRequiredProperty("WECOM_READ_SIGNING_KEY");
                if(!ack(b,secret).equals(sink.renew(sign(b,secret))))throw new IllegalStateException();
            }catch(RuntimeException failed){LOG.warn("企微只读授权未续期，按原期限失效");}
        }
    }
}
