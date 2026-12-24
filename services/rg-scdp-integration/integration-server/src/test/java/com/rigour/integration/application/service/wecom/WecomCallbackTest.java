package com.rigour.integration.application.service.wecom;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import me.chanjar.weixin.common.util.crypto.WxCryptUtil;
import com.rigour.shared.context.*;
import com.rigour.integration.api.controller.WecomCallbackController;

class WecomCallbackTest {
    final UUID tenant=UUID.randomUUID();
    final String ref="a".repeat(32);
    final String key=Base64.getEncoder().withoutPadding().encodeToString(new byte[32]);
    final String token=UUID.randomUUID().toString();
    final MockEnvironment env=new MockEnvironment().withProperty("WECOM_CALLBACK_A_AES_KEY",key)
            .withProperty("WECOM_CALLBACK_A_TOKEN",token);
    final WecomCallback callbacks=new WecomCallback(env);
    final EventConfig.Route route=new EventConfig.Route(ref,tenant,"Corp","1","A",null,null,"K");
    final String xml="<xml><ToUserName>Corp</ToUserName><MsgType>event</MsgType><Event>change_external_contact</Event>"
            +"<ChangeType>edit_external_contact</ChangeType><UserID>007A</UserID><ExternalUserID>ext</ExternalUserID>"
            +"<CreateTime>1760000000</CreateTime></xml>";
    WecomCallback.Input sample(String text,boolean get){
        var c=new WxCryptUtil(token,key,"Corp").encryptContext(text);
        var q=new HashMap<>(Map.of("msg_signature",c.getSignature(),"timestamp",c.getTimeStamp(),"nonce",c.getNonce()));
        if(get)q.put("echostr",c.getEncrypt());
        return new WecomCallback.Input(ref,get,q,get?"":"<xml><ToUserName>Corp</ToUserName><AgentID>1</AgentID><Encrypt><![CDATA["
                +c.getEncrypt()+"]]></Encrypt></xml>",System.currentTimeMillis()+2900);
    }
    @Test void officialSdkGetAndPostAndResend(){
        assertThat(callbacks.verify(route,sample("echo",true),Instant.now()).echo()).isEqualTo("echo");
        var first=callbacks.verify(route,sample(xml,false),Instant.now()).event();
        assertThat(first.user()).isEqualTo("007A");
        assertThat(first.uncertain()).isTrue();
        assertThat(callbacks.verify(route,sample(xml,false),Instant.now()).event()).isEqualTo(first);
    }
    @Test void stateOnlyAddsAnOptionalIndexWithoutChangingLegacyDigest(){
        for(String state:List.of("a".repeat(24),"!", "z".repeat(512))){
            var payload=xml.replace("</xml>","<State>"+state+"</State></xml>");
            var event=callbacks.verify(route,sample(payload,false),Instant.now()).event();
            assertThat(event.digest()).isEqualTo(ScopeConfig.hash(WecomCallback.parse(payload)));
            assertThat(event.stateHash()).isEqualTo(state.length()==24?ScopeConfig.hash(state):null);
        }
    }
    @Test void rotationExpiresAndRejectsInvalidMessages(){
        var v=sample(xml,false);
        var now=Instant.now();
        var rotation=new EventConfig.Route(ref,tenant,"Corp","1","B","A",now.plusSeconds(5),"K");
        assertThat(callbacks.verify(rotation,v,now).event().supported()).isTrue();
        assertThatThrownBy(()->callbacks.verify(rotation,v,now.plusSeconds(6))).isInstanceOf(ScopeModels.Failure.class);
        assertThatThrownBy(()->callbacks.verify(route,v,now.plusSeconds(400))).isInstanceOf(ScopeModels.Failure.class);
        assertThatThrownBy(()->callbacks.verify(route,sample(xml.replace("Corp","Other"),false),now)).isInstanceOf(ScopeModels.Failure.class);
        v.query().put("msg_signature","0".repeat(40));
        assertThatThrownBy(()->callbacks.verify(route,v,now)).isInstanceOf(ScopeModels.Failure.class);
    }
    @Test void onlyFlatUniqueXml(){
        for(var value:List.of("<xml><x><y/></x></xml>","<xml><UserID>a</UserID><UserID>b</UserID></xml>",
                "<!DOCTYPE xml><xml><x>a</x></xml>","x".repeat(65537)))
            assertThatThrownBy(()->WecomCallback.parse(value)).hasMessage("INVALID_XML");
    }
    @Test void noAcknowledgementBeforeSuccessfulCommit(){
        var c=new EventConfig();c.setEnabled(true);c.setRoutes(List.of(route));
        var scopes=new ScopeConfig();
        scopes.setDomains(List.of(new ScopeConfig.Domain(tenant,"xa","西安","Corp","1","10","20",null,false,null)));
        var store=mock(EventStore.class);
        var receiver=new WecomCallbackController(scopes,c,store,callbacks);
        try(var ctx=mockStatic(AuthorizationContext.class)){
            ctx.when(AuthorizationContext::requireCurrent).thenReturn(new CallerIdentity("SERVICE",
                    UUID.nameUUIDFromBytes("service:rigour-gateway".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    null,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of("integration:wecom:callback")));
            doThrow(new IllegalStateException()).doNothing().when(store).receive(any(),any(),any(),anyLong());
            var v=sample(xml,false);
            assertThat(receiver.receive(v).getStatusCode().value()).isEqualTo(503);
            assertThat(receiver.receive(v).getBody()).isEqualTo("success");
            assertThat(receiver.receive(sample("ok",true)).getBody()).isEqualTo("ok");
            verify(store,times(2)).receive(any(),any(),any(),anyLong());
        }
    }
}
