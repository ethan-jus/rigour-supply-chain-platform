package com.rigour.integration.infrastructure.domain;

import static com.rigour.integration.infrastructure.domain.HttpWecomSources.Official.*;
import static org.assertj.core.api.Assertions.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WecomOfficialTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Domain d=new Domain(UUID.randomUUID(),"xa","西安","Corp","1000019","10","20",null,false,null);
    private final String app="""
            {"agentid":1000019, "close":0, "allow_partys":{"partyid":[1]},
             "allow_userinfos":{"user":[{"userid":"007A"}]}}
            """;

    @Test void integralDepartmentAncestryAndExactStringAccounts(){
        var roster=parseRoster(d,json.readTree(app),json.readTree("""
                [{"id":1,"parentid":0},{"id":20,"parentid":1}]
                """),json.readTree("""
                [{"userid":"007A"},{"userid":"007a"}]
                """),json.readTree("[\"007a\",\"outside\"]"));
        assertThat(roster.visible()).containsExactlyInAnyOrder("007A","007a");
        assertThat(roster.followers()).containsExactly("007a");
        var user=parseUser(d,"007A",json.readTree("""
                {"userid":"007A","name":"员工","department":[20,4294967297],"status":1}
                """));
        assertThat(user.active() && user.inDepartment()).isTrue();
        assertThat(parseLookup(json.readTree("{\"errcode\":0,\"userid\":\"007A\"}"))).isEqualTo("007A");
    }

    @Test void malformedDepartmentListsAndNonStringAccountsAreRejected(){
        var empty=json.readTree("[]");
        assertThatThrownBy(()->parseRoster(d,json.readTree(app),json.readTree("{}"),empty,empty))
                .hasMessage("INCOMPLETE_DIRECTORY");
        assertThatThrownBy(()->parseRoster(d,json.readTree(app.replace("1000019","1000019.5")),empty,empty,empty))
                .hasMessage("INVALID_DIRECTORY");
        assertThatThrownBy(()->parseLookup(json.readTree("{\"errcode\":0,\"userid\":7}")))
                .hasMessage("INVALID_DIRECTORY");
    }

    @Test void onlyMobileLookupMayReturnNoMatchAndOnlyRateCodesRetry(){
        var missing=json.readTree("{\"errcode\":60111}");
        assertThat(retry("user/getuserid",missing)).isFalse();
        assertThat(parseLookup(missing)).isNull();
        assertThatThrownBy(()->retry("user/get",missing)).hasMessage("WECOM_REJECTED");
        for (var code:new int[]{45009,45011})
            assertThat(retry("agent/get",json.readTree("{\"errcode\":"+code+"}"))).isTrue();
        assertThat(retry("agent/get",json.readTree("{\"errcode\":0}"))).isFalse();
        assertThatThrownBy(()->retry("agent/get",json.readTree("{}"))).hasMessage("WECOM_REJECTED");
    }
}
