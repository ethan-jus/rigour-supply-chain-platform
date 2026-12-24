package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.EventStore.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Only the S3-3 adapter may return a receipt for a committed customer delta. */
@Service
public class EventDispatcher {
    public interface NoticeClient {boolean send(Notice notice);}
    public interface Consumer {
        boolean enabled(Domain domain);
        boolean refresh(Domain domain);
        Receipt deliver(Domain domain,Message message,String external,UUID lease);
    }
    public record Receipt(UUID eventId,boolean committed,int retryAfterSeconds,String error){
        public Receipt(UUID id,boolean committed,int delay){this(id,committed,delay,null);}
    }
    private final EventConfig config;
    private final ScopeConfig scopes;
    private final EmployeeScopeService access;
    private final EventStore store;
    private final EventEnvelope envelope;
    private final NoticeClient notices;
    private final Optional<Consumer> consumer;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(EventDispatcher.class);
    public EventDispatcher(EventConfig config,ScopeConfig scopes,EmployeeScopeService access,EventStore store,
                           EventEnvelope envelope,NoticeClient notices,Optional<Consumer> consumer){
        this.config=config;this.scopes=scopes;this.access=access;this.store=store;
        this.envelope=envelope;this.notices=notices;this.consumer=consumer;
    }
    private int offset;
    private boolean refreshFirst;
    @Scheduled(fixedDelay=1000)
    public void dispatch(){
        if(!config.isNotifyCrm())return;
        var budget=new HashSet<List<String>>();
        refreshFirst=!refreshFirst;
        var reviews=new HashSet<List<String>>();
        var domains=new ArrayList<>(scopes.getDomains());
        if(domains.isEmpty())return;
        Collections.rotate(domains,-offset);
        offset=(offset+1)%domains.size();
        for(var d:domains){
            try {
                var n=store.notice(d);
                if(n!=null){
                    boolean ok=notices.send(n.notice());
                    store.notified(n,ok);
                    if(!ok)LOG.warn("企微授权通知待重试");
                }
                if(!config.isConsume() || consumer.isEmpty() || !consumer.get().enabled(d) || !scopes.isDownstreamEnabled()
                        || !budget.add(List.of(d.tenant(),d.corpId(),d.agentId())))continue;
                if(reviews.add(List.of(d.tenant(),d.corpId(),d.agentId())))review(d);
                if(refreshFirst && consumer.get().refresh(d))continue;
                var l=store.claim(d,true);
                if(l!=null)deliver(d,l);
                else if(refreshFirst || !consumer.get().refresh(d))budget.remove(List.of(d.tenant(),d.corpId(),d.agentId()));
            }catch(RuntimeException failed){LOG.warn("企微任务待恢复");}
        }
    }
    private void review(Domain first){
        var item=store.review(first);
        if(item==null)return;
        var content=envelope.open(item.keyVersion(),first.tenant()+item.id()+item.digest(),item.ciphertext());
        var domains=scopes.getDomains().stream().filter(d->first.tenant().equals(d.tenant())
                && first.corpId().equals(d.corpId()) && first.agentId().equals(d.agentId())).toList();
        Domain target=null;
        Binding candidate=null;
        for(var d:domains){
            var b=store.current(d,content.userid());
            if(b==null)continue;
            if(target!=null || b.paused())return;
            target=d;candidate=b;
        }
        if(target==null || !store.confirmed(target,candidate.generation()))return;
        var q=new Request(target.tenant(),target.corpId(),target.agentId(),target.scopeId(),target.identityScope(),
                candidate.employee(),content.userid(),candidate.generation(),candidate.revision());
        var decision=access.resolveCurrent(target,q);
        if(q.equals(decision.subject()) && decision.allowed() && !decision.paused() && decision.expiresAt().isAfter(Instant.now()))
            store.associate(domains,target,item,candidate);
    }
    void deliver(Domain d,Lease l){
        String result="TEMPORARY";
        long version=l.generation();
        int delay=backoff(l.attempt(),0);
        try{
            var data=envelope.open(l.keyVersion(),d.tenant()+l.id()+l.digest(),l.ciphertext());
            var b=store.current(d,data.userid());
            if(b==null || b.paused() || !b.employee().equals(data.employeeId()) || b.revision()!=l.binding()){
                result="REVOKED";
            }else if(store.confirmed(d,b.generation())){
                version=b.generation();
                var q=new Request(d.tenant(),d.corpId(),d.agentId(),d.scopeId(),d.identityScope(),
                        data.employeeId(),data.userid(),version,b.revision());
                var decision=access.resolveCurrent(d,q);
                if(!q.equals(decision.subject()) || !decision.allowed() || decision.paused() || !decision.expiresAt().isAfter(Instant.now()))result="REVOKED";
                else if(version!=l.generation())result="REFRESH_REQUIRED";
                else if(consumer.isPresent()){
                    if(!store.owns(d,l))return;
                    var message=new Message(q,fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope()),
                            l.id(),l.sequence(),Instant.ofEpochSecond(l.occurredAt()),l.change(),1,l.digest(),l.uncertain());
                    var ack=consumer.get().deliver(d,message,data.externalId(),l.token());
                    if(!l.id().equals(ack.eventId()))result="INVALID_RECEIPT";
                    else if(ack.error()!=null)result=ack.error();
                    else if(ack.committed())result="APPLIED";
                    else if(ack.retryAfterSeconds()>0){result="THROTTLED";delay=backoff(l.attempt(),ack.retryAfterSeconds());}
                }else result="WAITING_CONSUMER";
            }
        }catch(ScopeModels.Failure invalid){result="KEY_UNAVAILABLE";}
        catch(RuntimeException unavailable){result="TEMPORARY";}
        store.finish(d,l,result,delay,version);
        if(!"APPLIED".equals(result) && l.attempt()>=6)LOG.warn("企微投递超过重试预算");
    }
    static int backoff(int attempt,int minimum){
        int base=1<<Math.min(10,Math.max(1,attempt));
        return Math.max(minimum,base+ThreadLocalRandom.current().nextInt(base));
    }
}
