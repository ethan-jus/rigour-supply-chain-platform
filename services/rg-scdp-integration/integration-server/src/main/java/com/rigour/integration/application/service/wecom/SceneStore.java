package com.rigour.integration.application.service.wecom;

import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.merchant.api.v1.model.WecomScene.*;
import java.util.*;

public interface SceneStore {
    record Owner(Domain domain,String user,Grant grant){
        public String app(){return ScopeConfig.hash(List.of(domain.corpId(),domain.agentId()));}
        @Override public String toString(){return "[owner]";}
    }
    record Receipt(String id,String url,String stateHash,String userHash){
        @Override public String toString(){return "[contact way]";}
    }
    record Slot(UUID id,String phase,long expires,String state,Receipt receipt){
        @Override public String toString(){return "[scene slot]";}
    }
    record Job(String tenant,UUID id,long revision,int attempts,Receipt receipt){}
    record Issue(UUID id,String phase,String reason,int attempts,long delay,long revision){}
    record Summary(int occupied,int limit,int backlog,int unknown,List<Issue> issues,boolean retry){}
    interface Provider {
        Receipt create(Owner owner,String state);
        String image(Receipt receipt);
        boolean remove(Domain d,Receipt receipt);
    }
    Slot reserve(Call c,Owner owner,int limit,long now);
    Slot finish(Owner owner,UUID id,Receipt value,boolean valid,long now);
    Answer candidates(Call c,Owner owner);
    void close(Visit visit);
    void expire(Domain d,long now);
    Job claim(Domain d,long now);
    void complete(Job job,boolean removed,long now);
    Summary report(Domain d,int limit,boolean retry);
    void retry(Domain d,UUID id,long revision,UUID actor);
}
