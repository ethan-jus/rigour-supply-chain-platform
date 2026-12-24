package com.rigour.sales;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.sales.application.port.out.MatchEffectInbox;
import com.rigour.sales.application.service.MatchEffectReceiver;
import com.rigour.shared.context.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class MatchEffectReceiverTest {
    @Test void signedDeliveryRequiresFixedServiceTenantAndExpiry(){
        UUID tenant=UUID.randomUUID(),caller=UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8));
        String t=tenant.toString(),key=Base64.getEncoder().encodeToString(new byte[32]);
        var inbox=mock(MatchEffectInbox.class);
        var receiver=new MatchEffectReceiver(inbox,new MockEnvironment().withProperty(KEY,key).withProperty("sales.match.effect-tenants",t));
        var e=new Effect(t,"a".repeat(64),UUID.randomUUID(),1,"SALES","FRIENDS","2","5","9","9",1,2,"b".repeat(64),0,0,0);
        var d=new Delivery(e,UUID.randomUUID(),System.currentTimeMillis()+20000);
        var json=new ObjectMapper();
        var body=PersonLink.sign(SALES,t,json.writeValueAsBytes(d),key);
        try(var context=mockStatic(AuthorizationContext.class)){
            for(var actor:List.of(UUID.randomUUID(),caller)){
                context.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",actor,tenant,null,null,
                        actor,0,0,0,Set.of(),Set.of(RECEIVE)));
                if(!actor.equals(caller))assertThatThrownBy(()->receiver.receive(body)).isInstanceOf(AuthorizationDeniedException.class);
                else{
                    var other=PersonLink.sign(SALES,UUID.randomUUID().toString(),body.body(),key);
                    assertThatThrownBy(()->receiver.receive(other)).isInstanceOf(AuthorizationDeniedException.class);
                    var expired=PersonLink.sign(SALES,t,json.writeValueAsBytes(new Delivery(e,d.lease(),1)),key);
                    assertThatThrownBy(()->receiver.receive(expired)).isInstanceOf(AuthorizationDeniedException.class);
                    var ack=receiver.receive(body);
                    assertThat(PersonLink.valid(SALES,body,ack,key)).isTrue();
                    assertThat(PersonLink.valid(SALES,expired,ack,key)).isFalse();
                }
            }
            verify(inbox).apply(e);
        }
    }
}
