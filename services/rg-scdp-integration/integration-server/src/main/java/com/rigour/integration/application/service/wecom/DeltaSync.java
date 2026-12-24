package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.api.v1.model.WecomDelta.*;
import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import static com.rigour.integration.application.service.wecom.DeltaStore.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.EventDispatcher.Receipt;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class DeltaSync implements EventDispatcher.Consumer {
    public interface Source {CustomerFactV2 read(Domain domain,String external,String user);}
    public interface Sink {Ack send(Command c);}
    private final DeltaStore journal;
    private final EventStore events;
    private final EventEnvelope crypto;
    private final EmployeeScopeService access;
    private final Source source;
    private final Sink sink;
    private final EventConfig config;
    private final Set<String> enabled;
    public DeltaSync(DeltaStore journal,EventStore events,EventEnvelope crypto,EmployeeScopeService access,
                     Source source,Sink sink,EventConfig config,@Value("${rigour.wecom.delta-scopes:}") Set<String> enabled){
        this.journal=journal;this.events=events;this.crypto=crypto;this.access=access;this.source=source;
        this.sink=sink;this.config=config;this.enabled=enabled;
    }
    @Override public boolean enabled(Domain d){
        String key=fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope());
        return enabled.contains(d.tenant()+"/"+key) && config.getRoutes().stream().anyMatch(r->r.owns(d));
    }
    private boolean allowed(Domain d,Request q){
        if(!enabled(d) || !d.tenant().equals(q.tenantId()) || !d.corpId().equals(q.corpId())
                || !d.agentId().equals(q.agentId()) || !d.scopeId().equals(q.scopeId()) || !d.identityScope().equals(q.identityScope())
                || !events.confirmed(d,q.generation()))return false;
        var a=access.resolveCurrent(d,q);
        return a!=null && a.allowed() && !a.paused() && q.equals(a.subject()) && a.expiresAt().isAfter(Instant.now());
    }
    @Override public Receipt deliver(Domain d,Message message,String external,UUID token){
        return sync(d,new Ticket(message,message.eventId(),token),external);
    }
    private Receipt sync(Domain d,Ticket ticket,String external){
        var m=ticket.message();
        var q=m.subject();
        try{
            if(!allowed(d,q) || !journal.owns(d,ticket))return new Receipt(m.eventId(),false,0,"REVOKED");
            var command=journal.pending(d,ticket);
            if(command==null){
                var before=journal.before(d,external);
                var fact=source.read(d,external,q.userid());
                if(!external.equals(fact.externalUserId()))return new Receipt(m.eventId(),false,0,"INVALID_IDENTITY");
                if(!allowed(d,q))return new Receipt(m.eventId(),false,0,"REVOKED");
                var route=config.getRoutes().stream().filter(r->r.owns(d)).findFirst().orElseThrow();
                command=journal.freeze(d,ticket,before,fact,route.wrappingVersion());
                if(command==null)return new Receipt(m.eventId(),false,0,"REFRESH_REQUIRED");
            }
            if(!command.message().equals(m) || !ticket.origin().equals(command.originId())
                    || !external.equals(command.fact().externalUserId()))return new Receipt(m.eventId(),false,0,"CONFLICT");
            if(!journal.owns(d,ticket))return new Receipt(m.eventId(),false,0,"REVOKED");
            var ack=sink.send(command);
            if(ack==null)return new Receipt(m.eventId(),false,0);
            if(!m.eventId().equals(ack.eventId()) || !command.refreshId().equals(ack.refreshId()))
                return new Receipt(m.eventId(),false,0,"INVALID_RECEIPT");
            if(!"APPLIED".equals(ack.result()) || ack.revision()!=command.observationVersion())
                return new Receipt(m.eventId(),false,0,ticket.refresh()?"UNVERIFIED":"REFRESH_REQUIRED");
            journal.acknowledge(d,ticket);
            return new Receipt(m.eventId(),true,0);
        }catch(ScopeModels.Failure rejected){
            return switch(rejected.getMessage()){
                case "RATE_LIMIT","RETRY_EXHAUSTED" -> new Receipt(m.eventId(),false,60);
                case "WECOM_UNAVAILABLE","TOKEN_UNAVAILABLE","INTERRUPTED" -> new Receipt(m.eventId(),false,0);
                case "INCOMPLETE_DETAIL","RELATION_UNKNOWN" -> new Receipt(m.eventId(),false,0,"REFRESH_REQUIRED");
                default -> new Receipt(m.eventId(),false,0,"UNVERIFIED");
            };
        }
    }

    // An independent refresh never completes or restamps the original inbox row.
    @Override public boolean refresh(Domain d){
        if(!enabled(d))return false;
        var job=journal.claim(d);
        if(job==null)return false;
        String state="TEMPORARY";
        int delay=EventDispatcher.backoff(job.attempts(),0);
        try{
            var data=crypto.open(job.keyVersion(),d.tenant()+job.origin()+job.evidence(),job.encrypted());
            var b=events.current(d,data.userid());
            if(b==null || b.paused() || b.generation()!=job.generation() || b.revision()!=job.revision()
                    || data.employeeId()!=null && !data.employeeId().equals(b.employee()))state="REVOKED";
            else{
                var q=new Request(d.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),
                        b.employee(),data.userid(),job.generation(),job.revision());
                var m=new Message(q,fenceKey(q.corpId(),q.agentId(),q.scopeId(),q.identityScope()),
                        job.id(),job.sequence(),Instant.ofEpochSecond(job.occurredAt()),job.change(),1,job.evidence(),true);
                var result=sync(d,new Ticket(m,job.origin(),job.lease()),data.externalId());
                if(result.committed())state="APPLIED";
                else if(result.error()!=null)state=result.error();
                delay=Math.max(delay,result.retryAfterSeconds());
            }
        }catch(RuntimeException unavailable){state="TEMPORARY";}
        journal.finish(d,job,state,delay);
        return true;
    }
}
