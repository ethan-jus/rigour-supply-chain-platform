package com.rigour.merchant.application.service;

import static com.rigour.integration.api.v1.model.WecomRead.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.merchant.api.v1.model.WecomStatus.Query;
import com.rigour.merchant.application.port.out.WecomReadStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class WecomReadServiceTest {
    final UUID tenant=UUID.randomUUID();
    final long now=System.currentTimeMillis();
    final String key=Base64.getEncoder().encodeToString(new byte[32]);
    final WecomReadStore store=mock(WecomReadStore.class);
    final Batch batch=batch(0,now+30000);
    final WecomReadService app=new WecomReadService(null,store,
            new MockEnvironment().withProperty("WECOM_READ_SIGNING_KEY",key),Set.of(batch.domain()));

    Batch batch(int size,long expiry){
        return new Batch(tenant.toString(),"corp","1","xa","scope",2,UUID.randomUUID(),now-1000,
                UUID.randomUUID(),1,now,expiry,false,size,size,List.of());
    }
    CallerIdentity actor(UUID id,String permission){
        return new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes(("service:"+WecomDelivery.CLIENT).getBytes()),
                id,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(permission));
    }
    @Test void requireSameTenantAndDedicatedPermissionAndSignature(){
        try(var context=mockStatic(AuthorizationContext.class)){
            for(var user:List.of(actor(tenant,"crm:wecom:delta-write"),actor(UUID.randomUUID(),PERMISSION))){
                context.when(AuthorizationContext::requireCurrent).thenReturn(user);
                assertThatThrownBy(()->app.renew(sign(batch,key))).isInstanceOf(AuthorizationDeniedException.class);
            }
            context.when(AuthorizationContext::requireCurrent).thenReturn(actor(tenant,PERMISSION));
            var tampered=new Renewal(batch(0,now+25000),sign(batch,key).signature());
            assertThatThrownBy(()->app.renew(tampered)).isInstanceOf(AuthorizationDeniedException.class);
            verifyNoInteractions(store);
            assertThat(app.renew(sign(batch,key))).isEqualTo(ack(batch,key));
            verify(store).renew(batch);
        }
    }
    @Test void rejectMissingShardExpiredOrOversizedLease(){
        for(var bad:List.of(batch(1,now+30000),batch(0,now),batch(0,now+30001))){
            assertThatThrownBy(()->WecomReadService.validate(bad,now)).isInstanceOf(RequestValidationException.class);
        }
    }
    @Test void forbidTeamWithoutStoreAndInvalidIdentifiers(){
        for(var q:List.of(new Query("TEAM",null,List.of(),List.of("9"),false),
                new Query("MINE","1",List.of("9","9"),List.of(),true),
                new Query("ALL","1",List.of("9"),List.of("8"),false),
                new Query("MINE","1",List.of("raw"),List.of(),false),
                new Query("ALL","1",Collections.nCopies(51,"9"),List.of(),true))){
            assertThatThrownBy(()->app.read(q,false)).isInstanceOf(RequestValidationException.class);
        }
        verifyNoInteractions(store);
    }
}
