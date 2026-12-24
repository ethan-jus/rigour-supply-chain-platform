package com.rigour.integration.application.service.wecom;

import com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.integration.api.v1.model.WecomDelivery.Message;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import java.util.UUID;

public interface DeltaStore {
    record Ticket(Message message,UUID origin,UUID lease){
        public boolean refresh(){return !origin.equals(message.eventId());}
    }
    record Stamp(String identity,String customer,long version,long arrivals){}
    record Job(UUID id,UUID origin,UUID lease,long generation,long revision,long sequence,long occurredAt,
               String change,String evidence,String keyVersion,byte[] encrypted,int attempts){}
    Stamp before(Domain d,String external);
    Command pending(Domain d,Ticket ticket);
    Command freeze(Domain d,Ticket ticket,Stamp before,CustomerFactV2 fact,String keyVersion);
    boolean owns(Domain d,Ticket ticket);
    void acknowledge(Domain d,Ticket ticket);
    Job claim(Domain d);
    void finish(Domain d,Job job,String state,int delay);
}
