package com.rigour.integration.infrastructure.domain;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.integration.api.v1.model.WecomDelta.*;
import java.util.*;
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
}
