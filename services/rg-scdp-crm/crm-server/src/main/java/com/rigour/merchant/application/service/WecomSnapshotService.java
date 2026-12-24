package com.rigour.merchant.application.service;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

@Service
public class WecomSnapshotService {
    private final WecomSnapshotStore store;
    private final WecomFence fence;
    private final WecomFence.Resolver resolver;
    private final Set<String> staging,apply;
    private final Environment env;
    public WecomSnapshotService(WecomSnapshotStore store,WecomFence fence,WecomFence.Resolver resolver,
            @Value("${crm.wecom.snapshot-stage:}") Set<String> staging,
            @Value("${crm.wecom.snapshot-apply:}") Set<String> apply,Environment env){
        this.store=store;this.fence=fence;this.resolver=resolver;this.staging=staging;this.apply=apply;this.env=env;
    }
    private static StateConflictException conflict(){return new StateConflictException("对账批次或授权已变化");}
    public Signed handle(String op,Call c){
        var a=AuthorizationContext.requireCurrent();
        if(c==null || c.run()==null || c.run().subject()==null || c.step()==null
                || !op.equals(c.step().name().toLowerCase(Locale.ROOT)) || !"SERVICE".equals(a.principalScope())
                || !a.permissions().contains(WRITE) || !a.principalId().equals(UUID.nameUUIDFromBytes(
                ("service:"+WecomDelivery.CLIENT).getBytes(StandardCharsets.UTF_8))) || a.tenantId()==null
                || !a.tenantId().toString().equals(c.run().tenant()) || !staging.contains(c.run().domain())
                || (c.step()==Step.APPLY || c.step()==Step.COMPLETE) && !apply.contains(c.run().domain()))
            throw new AuthorizationDeniedException(WRITE);
        var r=c.run();var q=r.subject();
        if(r.epoch()<1 || r.h0()<0 || r.id()==null || !WecomDelta.identifier(r.employeeName(),100)
                || c.deadline()<=System.currentTimeMillis() || c.deadline()>System.currentTimeMillis()+120000
                || q.generation()<1 || q.bindingRevision()<1 || c.number()<0)throw conflict();
        if(c.step()==Step.PAGE){
            var page=c.page();
            if(page==null || page.number()!=c.number() || page.number()<1 || page.item()==null)throw conflict();
            var item=page.item();
            if(item.version()<1 || item.arrivals()<0 || item.observedAt()==null || item.observedAt().isAfter(Instant.now().plusSeconds(30))
                    || !WecomDelta.identifier(item.external(),192) || (item.fact()==null)==(item.removal()==null))throw conflict();
            if(item.fact()!=null){
                if(!item.external().equals(item.fact().externalUserId()) || item.fact().notes()==null)throw conflict();
                WecomDeltaService.validate(command(r,page),true);
            }else{
                var removal=item.removal();
                if(removal.addedAt()<0 || removal.sequence()<1 || removal.sequence()>r.h0() || removal.deletedAt()<=removal.addedAt()
                        || removal.deletedAt()>=item.observedAt().getEpochSecond() || removal.eventDigest()==null
                        || !removal.eventDigest().matches("[0-9a-f]{64}"))throw conflict();
            }
        }
        com.rigour.integration.api.v1.model.WecomScope.Decision auth;
        try{auth=resolver.resolve(q);}
        catch(RuntimeException unavailable){
            fence.pause(new WecomDelivery.Notice(r.tenant(),r.scope(),q.generation(),true));
            throw conflict();
        }
        if(auth==null || !auth.allowed() || auth.paused() || !q.equals(auth.subject()) || auth.generation()!=q.generation()
                || auth.bindingRevision()!=q.bindingRevision() || auth.expiresAt()==null || !auth.expiresAt().isAfter(Instant.now())){
            fence.pause(new WecomDelivery.Notice(r.tenant(),r.scope(),q.generation(),true));
            throw conflict();
        }
        String key=env.getRequiredProperty("WECOM_SNAPSHOT_RECEIPT_KEY");
        var reply=store.execute(c,auth.expiresAt());
        return new Signed(reply,sign(reply,key));
    }
}
