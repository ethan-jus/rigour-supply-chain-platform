package com.rigour.merchant.application.port.out;

import com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.api.v1.model.WecomScope.*;
import java.time.Instant;

public interface WecomFence {
    interface Resolver {Decision resolve(Request request);}
    void receive(Notice notice);
    void pause(Notice rejected);
    void legacy(String tenant,Runnable operation);
    boolean locked(String tenant);
    void apply(Message message,Instant expires,String digest,Runnable operation);
}
