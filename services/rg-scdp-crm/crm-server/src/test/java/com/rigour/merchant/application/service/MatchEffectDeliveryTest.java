package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.merchant.application.port.out.MatchEffects;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class MatchEffectDeliveryTest {
    @Test void onlyExactTargetLeaseAndUnexpiredSignedReceiptCanComplete(){
        var store=mock(MatchEffects.class);
        var remote=mock(MatchEffects.Gateway.class);
        String t=UUID.randomUUID().toString(),key=Base64.getEncoder().encodeToString(new byte[32]);
        var service=new MatchEffectDelivery(store,remote,new MockEnvironment().withProperty(KEY,key));
        var e=new Effect(t,"a".repeat(64),UUID.randomUUID(),1,"SALES","FRIENDS","2","5","9","9",1,2,"b".repeat(64),0,0,0);
        var d=new Delivery(e,UUID.randomUUID(),System.currentTimeMillis()+10000);
        when(store.claim(t)).thenReturn(List.of(d));
        when(remote.refresh(any())).thenAnswer(call->PersonLink.receipt(path("CRM"),call.getArgument(0),"APPLIED",d.deadline(),key))
                .thenAnswer(call->PersonLink.receipt(SALES,call.getArgument(0),"APPLIED",1,key))
                .thenAnswer(call->PersonLink.receipt(SALES,call.getArgument(0),"APPLIED",d.deadline(),key));
        service.run(t);service.run(t);
        verify(store,times(2)).fail(d);
        verify(store,never()).complete(any(),any());
        service.run(t);
        verify(store).complete(eq(d),anyString());
    }
}
