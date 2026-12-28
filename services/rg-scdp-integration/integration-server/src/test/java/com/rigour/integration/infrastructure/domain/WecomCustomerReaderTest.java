package com.rigour.integration.infrastructure.domain;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.integration.api.v1.model.WecomDelta.*;
import java.util.*;
import java.time.Instant;
import static org.mockito.Mockito.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.ScopeModels.Failure;
import com.rigour.integration.infrastructure.domain.HttpWecomSources.Official;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.*;

class WecomCustomerReaderTest {
    private final ObjectMapper json=new ObjectMapper();
    private JsonNode page(String id,String cursor,String row){
        return json.readTree("""
                {"errcode":0,"external_contact":{"external_userid":"%s","name":"demo","avatar":"https://wx.qlogo.cn/aa"},
                "follow_user":[%s],"next_cursor":"%s"}
                """.formatted(id,row,cursor));
    }
    private String entry(String id){
        return """
                {"userid":"%s","createtime":1700000000,"remark":"private-%s","remark_mobiles":["000000"],
                 "tags":[{"tag_id":"t","group_name":"grp","tag_name":"tag","type":1}]}
                """.formatted(id,id);
    }
    @Test void returnsOnlyAuthorizedRowAcrossAllPages(){
        var pages=new ArrayList<String>();
        var fact=WecomCustomerReader.pages("00Aa","sales",c->{
            pages.add(c);
            return c.isEmpty()?page("00Aa","next",entry("other")):page("00Aa","",entry("sales"));
        });
        assertThat(pages).containsExactly("","next");
        assertThat(fact.notes().remark()).isEqualTo("private-sales");
        assertThat(fact.notes().tags()).containsExactly(new Tag("t","grp","tag",1));
        assertThat(json.writeValueAsString(fact)).doesNotContain("other");
        assertThat(fact.toString()+fact.notes()).doesNotContain("00Aa","private-sales","000000");
    }
    @Test void noResultOnIdentityMismatchCursorCycleOrPartialData(){
        assertThatThrownBy(()->WecomCustomerReader.pages("00Aa","a",c->page("00aa","",entry("a")))).hasMessage("INCOMPLETE_DETAIL");
        assertThatThrownBy(()->WecomCustomerReader.pages("00Aa","a",c->page("00Aa","x",entry("a")))).hasMessage("INCOMPLETE_DETAIL");
        assertThatThrownBy(()->WecomCustomerReader.pages("00Aa","a",c->page("00Aa","",entry("b")))).hasMessage("RELATION_UNKNOWN");
        assertThatThrownBy(()->WecomCustomerReader.pages("00Aa","a",c->page("00Aa","",""))).hasMessage("INCOMPLETE_DETAIL");
        assertThatThrownBy(()->WecomCustomerReader.pages("00Aa","a",c->{
            if(c.isEmpty())return page("00Aa","x",entry("a"));
            throw new IllegalStateException("unavailable");
        })).hasMessage("unavailable");
    }
    @Test void allowOnlyTrustedAvatarAndDistinguishAbsentFields(){
        assertThat(avatarAllowed("https://wx.qlogo.cn/image")).isTrue();
        for(String s:List.of("http://wx.qlogo.cn/image","https://wx.qlogo.cn.example/image",
                "https://customer@wx.qlogo.cn/image","file:///image","https://untrusted.example/img",""))
            assertThat(avatarAllowed(s)).isFalse();
        var fact=WecomCustomerReader.pages("Ext","sales",c->page("Ext","","""
                {"userid":"sales","createtime":1700000000,"tags":[]}
                """));
        assertThat(fact.notes().tags()).isEmpty();
        assertThat(fact.notes().remark()).isNull();
        assertThat(fact.presence()).isEqualTo(35);
    }

    @Test void clockBoundaryAndOptionalChannelPreserveOldJson(){
        var now=Instant.now();
        assertThat(validFollowTime(now.getEpochSecond()+60,now)).isTrue();
        assertThat(validFollowTime(now.getEpochSecond()+61,now)).isFalse();
        for(long bad:List.of(0L,-1L,Long.MAX_VALUE))
            assertThatThrownBy(()->WecomCustomerReader.pages("e","a",c->page("e","",
                    entry("a").replace("1700000000",Long.toString(bad))))).hasMessage("INCOMPLETE_DETAIL");
        String old="""
                {"remark":"old","description":null,"mobiles":null,"tags":null}
                """.strip();
        var parsed=json.readValue(old,Notes.class);
        assertThat(parsed.addWay()).isNull();
        assertThat(json.writeValueAsString(parsed)).isEqualTo(old);
        var fact=WecomCustomerReader.pages("e","a",c->page("e","","""
                {"userid":"a","createtime":%d,"add_way":0,"state":"secret"}
                """.formatted(now.getEpochSecond()+60)));
        assertThat(fact.presence()).isEqualTo(67);
        assertThat(fact.notes().addWay()).isZero();
        assertThat(json.writeValueAsString(fact)).doesNotContain("secret");
    }

    @Test void singleAndSnapshotLookupsAreScopedAndDoNotMixPersonalOrDeletedTags(){
        var sources=mock(HttpWecomSources.class);
        UUID tenant=UUID.randomUUID();
        int i=0;
        for(var domain:List.of(
                new Domain(tenant,"xa","西安","Corp","1","10","20",null,false,null),
                new Domain(UUID.randomUUID(),"xa","西安","Corp","1","10","20",null,false,null),
                new Domain(tenant,"xa","西安","Corp","2","10","20",null,false,null),
                new Domain(tenant,"xa","西安","Other","1","10","20",null,false,null))){
            var api=mock(Official.class);
            when(sources.official(domain)).thenReturn(api);
            when(api.customer("e","")).thenReturn(page("e","","""
                    {"userid":"a","createtime":100,"add_way":201,"tags":[{"tag_id":"x","tag_name":""},
                     {"tag_id":"y","tag_name":"原名","type":1},{"tag_id":"z","type":2,"tag_name":"个人"}]}
                    """));
            String label="名称"+(++i);
            var dict=Official.parseTags(json.readTree("""
                    {"tag_group":[{"group_name":"组","tag":[{"id":"x","name":"%s"},{"id":"y","name":"新名"},
                      {"id":"z","name":"企业"},{"id":"gone","name":"旧","deleted":true}]}]}
                    """.formatted(label)));
            assertThat(dict).doesNotContainKey("gone");
            when(api.corporateTags()).thenReturn(dict);
            var single=new WecomCustomerReader(sources).read(domain,"e","a");
            assertThat(single.notes().tags()).containsExactly(new Tag("x","组",label,1),
                    new Tag("y","组","原名",1),new Tag("z",null,"个人",2));
            assertThat(single.notes().addWay()).isEqualTo(201);
            assertThat(new WecomSnapshotSource(sources).connect(domain,"a").read("e")).isEqualTo(single);
        }
    }

    @Test void missingOrRateLimitedDictionaryDoesNotLoseTags(){
        var api=mock(Official.class);
        when(api.customer("e","")).thenReturn(page("e","",entry("a")),page("e","","""
                {"userid":"a","createtime":100,"tags":[],"tag_id":["x","y"],"add_way":1}
                """));
        WecomCustomerReader.read(api,"e","a");
        verify(api,never()).corporateTags();
        when(api.corporateTags()).thenThrow(new Failure("RATE_LIMIT"),new Failure("WECOM_UNAVAILABLE"));
        for(int i=0;i<2;i++){
            var notes=WecomCustomerReader.read(api,"e","a").notes();
            assertThat(notes.tags()).containsExactly(new Tag("x",null,null,null),new Tag("y",null,null,null));
            assertThat(notes.addWay()).isOne();
        }
    }
}
