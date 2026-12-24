package com.rigour.merchant.application.service;

import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.merchant.application.port.out.WecomFence;
import com.rigour.merchant.api.v1.model.WecomModels.Snapshot;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class WecomDeliveryService {
    private final WecomFence fence;
    private final WecomFence.Resolver resolver;
    private final WecomService snapshots;
    private final ObjectMapper json;
    private final boolean enabled,snapshotEnabled;
    public WecomDeliveryService(WecomFence fence,WecomFence.Resolver resolver,WecomService snapshots,ObjectMapper json,
            @Value("${crm.wecom.scope-enabled:false}") boolean enabled,
            @Value("${crm.wecom.versioned-snapshot-enabled:false}") boolean snapshotEnabled){
        this.snapshotEnabled=snapshotEnabled;
        this.fence=fence;this.resolver=resolver;this.snapshots=snapshots;this.json=json;this.enabled=enabled;
    }
    private void require(String tenant,String permission){
        var a=AuthorizationContext.requireCurrent();
        if(!enabled || !"SERVICE".equals(a.principalScope()) || a.tenantId()==null || !a.tenantId().toString().equals(tenant)
                || !a.permissions().contains(permission) ||
                !a.principalId().equals(UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8))))
            throw new AuthorizationDeniedException(permission);
    }
    public void receive(Notice n){
        require(n.tenantId(),PERMISSION);
        if(n.scopeKey()==null || !n.scopeKey().matches("[a-f0-9]{64}") || n.generation()<1)throw conflict();
        fence.receive(n);
    }
    public void legacy(Snapshot body){
        if(enabled || body==null)throw conflict();
        var actor=AuthorizationContext.requireCurrent();
        if(!"SERVICE".equals(actor.principalScope()) || actor.tenantId()==null
                || !actor.tenantId().toString().equals(body.tenantId()) || !actor.permissions().contains("crm:wecom:source-write"))
            throw new AuthorizationDeniedException("crm:wecom:source-write");
        fence.legacy(body.tenantId(),()->snapshots.accept(body));
    }
    public record Versioned(Message message,Snapshot snapshot){}
    public void snapshot(Versioned input){
        if(!snapshotEnabled || input==null)throw conflict();
        var m=input.message();
        var body=input.snapshot();
        if(m==null || m.subject()==null)throw conflict();
        var q=m.subject();
        require(q.tenantId(),"crm:wecom:source-write");
        var key=fenceKey(q.corpId(),q.agentId(),q.scopeId(),q.identityScope());
        var reject=new Notice(q.tenantId(),key,q.generation(),true);
        try{
            if(body==null || !body.complete() || q.generation()<=0 || q.bindingRevision()<=0 ||
                    java.util.stream.Stream.of(q.corpId(),q.agentId(),q.scopeId(),q.identityScope(),q.employeeId(),q.userid())
                            .anyMatch(v->v==null || v.isBlank() || !v.equals(v.strip()) || v.chars().anyMatch(Character::isISOControl))
                    || !key.equals(m.scopeKey()) || !"SNAPSHOT".equals(m.changeType()) || m.payloadVersion()!=1
                    || m.eventId()==null || m.occurredAt()==null || m.streamSeq()<0 || m.evidence()==null
                    || !m.evidence().matches("[a-f0-9]{64}") || !q.tenantId().equals(body.tenantId())
                    || !q.identityScope().equals(body.identityScope()) || !q.employeeId().equals(body.employeeId()))throw conflict();
            var grant=resolver.resolve(q);
            if(grant==null || !grant.allowed() || grant.paused() || !q.equals(grant.subject())
                    || !grant.expiresAt().isAfter(Instant.now()))throw conflict();
            var digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(input)));
            fence.apply(m,grant.expiresAt(),digest,()->snapshots.accept(body));
        } catch(Exception e){
            fence.pause(reject);
            throw conflict();
        }
    }
    private static StateConflictException conflict(){return new StateConflictException("企微同步已暂停，请重新核对");}
}
