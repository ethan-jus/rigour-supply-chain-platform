package com.rigour.integration.application.service.wecom;

import com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import java.util.*;

public interface EventStore {
    record Item(UUID eventId,String change,String state,long sequence,long watermark,int attempts,long ageSeconds,
                String error,long revision,boolean uncertain,boolean conflict){}
    record Report(String state,long pending,long failed,long blocked,long duplicates,long unresolved,long oldestSeconds,
                  long noticeDelay,long total,List<Item> items,boolean retry,boolean dismiss){}
    record Action(String scopeId,UUID requestId,long revision,String reason,String evidence,boolean impactVerified){}
    record Lease(UUID id,UUID token,String scope,long generation,long binding,long sequence,long occurredAt,
                 String change,String digest,String keyVersion,byte[] ciphertext,int attempt,boolean uncertain){}
    record Binding(String employee,long generation,long revision,boolean paused){}
    record Pending(Domain domain,Notice notice){}
    void receive(EventConfig.Route route,List<Domain> domains,WecomCallback.Event event,long deadline);
    Report report(Domain d,int page,int size,boolean all,boolean retry,boolean dismiss);
    void command(Domain d,UUID actor,UUID id,Action action,boolean dismiss);
    record Review(UUID id,String digest,String keyVersion,byte[] ciphertext){}
    Review review(Domain d);
    void associate(List<Domain> domains,Domain target,Review item,Binding binding);
    Lease claim(Domain d,boolean ready);
    Binding current(Domain d,String user);
    boolean owns(Domain d,Lease lease);
    void finish(Domain d,Lease lease,String result,int delay,long version);
    Pending notice(Domain d);
    void notified(Pending pending,boolean success);
    boolean confirmed(Domain d,long generation);
}
