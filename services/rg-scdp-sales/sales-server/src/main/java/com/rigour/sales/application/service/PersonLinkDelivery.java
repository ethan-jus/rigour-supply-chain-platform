package com.rigour.sales.application.service;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.sales.application.port.out.PersonLinkOutbox;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class PersonLinkDelivery {
    private final PersonLinkOutbox outbox;
    private final PersonLinkOutbox.Transport transport;
    private final Environment env;
    private final Set<UUID> tenants;
    private final ObjectMapper json=new ObjectMapper();
    public PersonLinkDelivery(PersonLinkOutbox outbox,PersonLinkOutbox.Transport transport,Environment env,
            @Value("${rigour.sales.person-link-tenants:}") Set<UUID> tenants){
        this.outbox=outbox;this.transport=transport;this.env=env;this.tenants=tenants;
    }
    @Scheduled(fixedDelayString="${rigour.sales.person-link-delay-ms:15000}")
    public void deliver(){
        for(var tenant:tenants)for(var message:outbox.claim(tenant)){
            try{
                var key=env.getRequiredProperty(KEY);
                var envelope=sign(PATH,tenant.toString(),json.writeValueAsBytes(message),key);
                var ack=transport.send(envelope);
                if(valid(PATH,envelope,ack,key) && Set.of("RECEIVED","QUARANTINED","OBSOLETE").contains(ack.result()))
                    outbox.done(message,ack);
            }catch(RuntimeException error){
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("企微选择投递未确认，保留原消息重试");
            }
        }
    }
}
