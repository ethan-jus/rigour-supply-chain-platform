package com.rigour.sales.application.service;

import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.sales.application.port.out.MatchEffectInbox;
import com.rigour.shared.context.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class MatchEffectReceiver {
    private final MatchEffectInbox inbox;
    private final Environment env;
    public MatchEffectReceiver(MatchEffectInbox inbox,Environment env){this.inbox=inbox;this.env=env;}
    public PersonLink.Receipt receive(PersonLink.Envelope request){
        var a=AuthorizationContext.requireCurrent();
        String key=env.getRequiredProperty(KEY);
        if(!"SERVICE".equals(a.principalScope()) || !a.permissions().contains(RECEIVE) || a.tenantId()==null
                || !UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8)).equals(a.principalId())
                || request==null || !a.tenantId().toString().equals(request.tenant()) || !PersonLink.valid(SALES,request,key)
                || !Arrays.asList(env.getProperty("sales.match.effect-tenants","").split(",")).contains(request.tenant()))
            throw new AuthorizationDeniedException(RECEIVE);
        var d=new ObjectMapper().readValue(request.body(),Delivery.class);
        if(d==null || d.lease()==null || d.effect()==null || !request.tenant().equals(d.effect().tenant())
                || !"SALES".equals(d.effect().target()) || d.deadline()<=System.currentTimeMillis()
                || d.deadline()>System.currentTimeMillis()+60000)throw new AuthorizationDeniedException(RECEIVE);
        inbox.apply(d.effect());
        return PersonLink.receipt(SALES,request,"APPLIED",d.deadline(),key);
    }
}
