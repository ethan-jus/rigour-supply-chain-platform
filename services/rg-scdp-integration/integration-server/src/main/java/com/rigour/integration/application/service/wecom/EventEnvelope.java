package com.rigour.integration.application.service.wecom;

import com.rigour.shared.core.sync.RecordEnvelope;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** A fresh data key per event. The wrapping key is versioned and supplied by the platform environment. */
@Component
public class EventEnvelope {
    private final Environment env;
    private static final ObjectMapper JSON=new ObjectMapper();
    public EventEnvelope(Environment env){this.env=env;}
    public record Content(String employeeId,String userid,String externalId){
        @Override public String toString(){return "[protected]";}
    }
    public byte[] seal(String version,String context,Object value){
        try{return RecordEnvelope.seal(env.getRequiredProperty("WECOM_EVENT_KEK_"+version),context,JSON.writeValueAsBytes(value));}
        catch(Exception unavailable){throw new ScopeModels.Failure("KEY_UNAVAILABLE");}
    }
    public Content open(String version,String context,byte[] bytes){
        return open(version,context,bytes,Content.class);
    }
    public <T> T open(String version,String context,byte[] bytes,Class<T> type){
        try{return JSON.readValue(RecordEnvelope.open(env.getRequiredProperty("WECOM_EVENT_KEK_"+version),context,bytes),type);}
        catch(Exception unavailable){throw new ScopeModels.Failure("KEY_UNAVAILABLE");}
    }
}
