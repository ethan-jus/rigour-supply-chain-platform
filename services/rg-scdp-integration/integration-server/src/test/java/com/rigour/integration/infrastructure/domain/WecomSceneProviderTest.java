package com.rigour.integration.infrastructure.domain;

import com.rigour.integration.application.service.wecom.ScopeConfig;
import com.rigour.integration.application.service.wecom.SceneStore.Owner;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WecomSceneProviderTest {
    @Test void onlyRemoveOwnedSinglePersonCodeWithMatchingState(){
        var d=new ScopeConfig.Domain(UUID.randomUUID(),"xa","西安","Corp","1","10","20",null,true,null);
        var sources=mock(HttpWecomSources.class);
        var api=mock(HttpWecomSources.Official.class);
        when(sources.official(d)).thenReturn(api);
        var json=new ObjectMapper();
        var provider=new WecomSceneProvider(sources);
        String state="a".repeat(24);
        when(api.contactWay(eq("add_contact_way"),any())).thenReturn(json.valueToTree(Map.of(
                "errcode",0,"config_id","id","qr_code","https://wework.qpic.cn/image")));
        var receipt=provider.create(new Owner(d,"user",null),state);
        var get=Map.of("config_id","id");
        var config=new HashMap<String,Object>(Map.of("config_id","id","type",1,"scene",2,"user",List.of("user"),"state","changed"));
        when(api.contactWay("get_contact_way",get)).thenReturn(json.valueToTree(Map.of("errcode",0,"contact_way",config)));
        assertThat(provider.remove(d,receipt)).isFalse();
        verify(api,never()).contactWay(eq("del_contact_way"),any());
        config.put("state",state);
        when(api.contactWay("get_contact_way",get)).thenReturn(json.valueToTree(Map.of("errcode",0,"contact_way",config)));
        when(api.contactWay("del_contact_way",get)).thenReturn(json.valueToTree(Map.of("errcode",0)));
        assertThat(provider.remove(d,receipt)).isTrue();
        verify(api).contactWay("del_contact_way",get);
        assertThat(WecomSceneProvider.allowed(receipt.url())).isTrue();
        assertThat(WecomSceneProvider.allowed("http://wework.qpic.cn/image")).isFalse();
        assertThat(WecomSceneProvider.allowed("https://other.example/image")).isFalse();
    }
}
