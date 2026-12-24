package com.rigour.merchant.infrastructure.integration;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.integration.api.v1.model.WecomScope.*;
import java.util.UUID;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class WecomScopeClientTest {
    @Test void denyMissingExpiredStaleAndForeignProof(){
        var now=Instant.now();
        var q=new Request("t","c","a","x","scope","1","007",2,1);
        var run=UUID.randomUUID();
        assertThat(new WecomScopeClient(RestClient.builder(),null,"http://localhost",false).allows(q)).isFalse();
        var proof=new Decision(q,true,"ALLOWED",false,run,2,1,now,now.plusSeconds(30));
        assertThat(WecomScopeClient.valid(q,proof,now)).isTrue();
        assertThat(WecomScopeClient.valid(q,null,now)).isFalse();
        assertThat(WecomScopeClient.valid(q,proof,now.plusSeconds(31))).isFalse();
        assertThat(WecomScopeClient.valid(q,new Decision(q,true,"",false,run,3,1,now,now.plusSeconds(1)),now)).isFalse();
        assertThat(WecomScopeClient.valid(q,new Decision(q,true,"",true,run,2,1,now,now.plusSeconds(1)),now)).isFalse();
        var other=new Request("other","c","a","x","scope","1","007",2,1);
        assertThat(WecomScopeClient.valid(other,proof,now)).isFalse();
    }
}
