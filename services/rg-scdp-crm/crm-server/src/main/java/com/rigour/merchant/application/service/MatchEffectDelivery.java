package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.merchant.application.port.out.MatchEffects;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class MatchEffectDelivery {
    private final MatchEffects store;
    private final MatchEffects.Gateway remote;
    private final Environment env;
    private final ObjectMapper json=new ObjectMapper();
    public MatchEffectDelivery(MatchEffects store,MatchEffects.Gateway remote,Environment env){
        this.store=store;this.remote=remote;this.env=env;
    }
    public void run(String tenant){
        var key=env.getRequiredProperty(KEY);
        for(var d:store.claim(tenant)){
            try{
                var e=d.effect();
                if(!tenant.equals(e.tenant()) || d.deadline()<=System.currentTimeMillis())throw new IllegalStateException();
                String path=path(e.target());
                var message=PersonLink.sign(path,tenant,json.writeValueAsBytes(d),key);
                PersonLink.Receipt ack;
                if("CRM".equals(e.target())){
                    store.local(e);
                    ack=PersonLink.receipt(path,message,"APPLIED",d.deadline(),key);
                }else ack=remote.refresh(message);
                if(!PersonLink.valid(path,message,ack,key) || !"APPLIED".equals(ack.result())
                        || ack.until()!=d.deadline() || ack.until()<=System.currentTimeMillis())throw new IllegalStateException();
                store.complete(d,ack.signature());
            }catch(RuntimeException failed){store.fail(d);}
        }
    }
}
