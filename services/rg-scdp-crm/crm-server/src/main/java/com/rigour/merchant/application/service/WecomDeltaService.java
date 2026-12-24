package com.rigour.merchant.application.service;

import static com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class WecomDeltaService {
    private final WecomDeltaStore store;
    private final WecomFence fence;
    private final WecomFence.Resolver resolver;
    private final Set<String> enabled;
    private final ObjectMapper json=new ObjectMapper();
    public WecomDeltaService(WecomDeltaStore store,WecomFence fence,WecomFence.Resolver resolver,
            @Value("${crm.wecom.delta-scopes:}") Set<String> enabled){
        this.store=store;this.fence=fence;this.resolver=resolver;this.enabled=enabled;
    }
    private static StateConflictException conflict(){return new StateConflictException("企微单客同步待核对");}
    public Ack accept(Command c){
        var a=AuthorizationContext.requireCurrent();
        var m=c==null?null:c.message();
        if(m==null || m.subject()==null || !"SERVICE".equals(a.principalScope()) || !a.permissions().contains(WRITE)
                || !UUID.nameUUIDFromBytes(("service:"+WecomDelivery.CLIENT).getBytes(StandardCharsets.UTF_8)).equals(a.principalId())
                || a.tenantId()==null || !a.tenantId().toString().equals(m.subject().tenantId()))
            throw new AuthorizationDeniedException(WRITE);
        var q=m.subject();
        String key=WecomDelivery.fenceKey(q.corpId(),q.agentId(),q.scopeId(),q.identityScope());
        if(!enabled.contains(q.tenantId()+"/"+key))throw new AuthorizationDeniedException(WRITE);
        if(m.eventId()==null || !key.equals(m.scopeKey()))throw conflict();
        String digest;
        try{digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(c)));}
        catch(Exception invalid){throw conflict();}
        try{
            validate(c);
            var auth=resolver.resolve(q);
            if(auth==null || !auth.allowed() || auth.paused() || !q.equals(auth.subject()) ||
                    auth.generation()!=q.generation() || auth.bindingRevision()!=q.bindingRevision() ||
                    auth.expiresAt()==null || !auth.expiresAt().isAfter(Instant.now())){
                fence.pause(new WecomDelivery.Notice(q.tenantId(),key,q.generation(),true));
                throw conflict();
            }
            return store.apply(c,auth.expiresAt(),digest);
        }catch(StateConflictException invalid){
            store.reject(c,digest,"RECHECK");
            return new Ack(m.eventId(),c.refreshId(),"BLOCKED",0);
        }
    }
    static void validate(Command c){validate(c,false);}
    static void validate(Command c,boolean snapshot){
        var m=c.message();
        var q=m.subject();
        var f=c.fact();
        if(!identifier(q.corpId(),192) || !identifier(q.agentId(),19) || !identifier(q.scopeId(),64)
                || !identifier(q.identityScope(),192) || !identifier(q.userid(),192) || !identifier(q.employeeId(),64)
                || q.generation()<1 || q.bindingRevision()<1 || m.streamSeq()<(snapshot?0:1) || m.occurredAt()==null
                || m.payloadVersion()!=1 || m.evidence()==null || !m.evidence().matches("[a-f0-9]{64}")
                || m.changeType()==null || (snapshot?!"SNAPSHOT".equals(m.changeType()):!Set.of("add_external_contact","edit_external_contact","del_external_contact",
                "del_follow_user","transfer_fail","add_half_external_contact").contains(m.changeType()))
                || c.originId()==null || c.refreshId()==null || c.observationVersion()<1 || c.employeeSequence()!=m.streamSeq()
                || (!m.eventId().equals(c.originId()) && (!m.refresh() || !m.eventId().equals(c.refreshId())))
                || !identifier(c.employeeName(),100) || c.observedAt()==null || c.observedAt().isAfter(Instant.now().plusSeconds(30))
                || !"FOLLOW_USER".equals(c.basis()) || f==null || f.notes()==null || f.presence()!=c.presence()
                || !identifier(f.externalUserId(),192) || f.displayName()!=null && !identifier(f.displayName(),100)
                || f.avatarUrl()!=null && !avatarAllowed(f.avatarUrl()) || f.addedAt()==null || f.addedAt().getNano()!=0
                || !f.addedAt().isAfter(Instant.EPOCH) || f.addedAt().isAfter(c.observedAt()))throw conflict();
        var n=f.notes();
        if(n.remark()!=null && n.remark().length()>4096 || n.description()!=null && n.description().length()>8192
                || n.mobiles()!=null && (n.mobiles().size()>100 || n.mobiles().stream().anyMatch(v->!identifier(v,128)))
                || n.tags()!=null && (n.tags().size()>1000 || n.tags().stream().anyMatch(t->t==null ||
                    t.id()==null && t.name()==null || t.id()!=null&&!identifier(t.id(),192)
                    || t.name()!=null&&!identifier(t.name(),256) || t.group()!=null&&t.group().length()>256)))throw conflict();
    }
}
