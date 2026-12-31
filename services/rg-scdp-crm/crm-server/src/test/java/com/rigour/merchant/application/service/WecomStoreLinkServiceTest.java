package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.WecomStoreLink.*;
import com.rigour.merchant.application.port.out.WecomStoreLinkStore;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WecomStoreLinkServiceTest {
    final StorePoolService scopes=mock(StorePoolService.class);
    final WecomStoreLinkStore store=mock(WecomStoreLinkStore.class);
    final WecomStoreLinkService service=new WecomStoreLinkService(scopes,store,Clock.systemUTC(),false);
    final String key=UUID.randomUUID().toString(),version="a".repeat(64);
    @Test void disabledByDefaultEvenForValidInput(){
        assertThatThrownBy(()->service.preview(new Target("1","2"))).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.submit(new Submit(key,"1","2","DIRECT",version,"甲","店长","已核实",null)))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.review("3")).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.decide("3",new Decision(key,version,true,"核实",null))).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(scopes,store);
    }
    @Test void malformedAndForgedFieldsNeverReachStorage(){
        assertThatThrownBy(()->service.preview(new Target("9999999999999999999","1"))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.requests(false,"x",20,null)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.requests(false,null,20,"")).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.requests(false,null,20,"1&review=true")).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.requests(true,null,20,"1")).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.submit(new Submit(key,"1","2","REVIEW",version,"甲","店长","核实",new Choice("3",1,1))))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.submit(new Submit(key,"1","2","DIRECT",version,"甲","店长","  ",null)))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.decide("3",new Decision(key,null,true,"核实",null))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.decide("3",new Decision(key,null,null,"核实",null))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.decide("3",new Decision(key,null,false,"核实",new Choice("3",1,1)))).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(scopes,store);
    }
}
