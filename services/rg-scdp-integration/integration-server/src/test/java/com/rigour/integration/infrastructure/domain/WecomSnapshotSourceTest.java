package com.rigour.integration.infrastructure.domain;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WecomSnapshotSourceTest {
    @Test void discoveryRequiresExactOwnerAndExplicitList(){
        var json=new ObjectMapper();
        var p=json.readTree("""
                {"errcode":0,"external_contact_list":[{"external_contact":{"external_userid":"0aA"},
                "follow_info":{"userid":"User"}}],"next_cursor":"n"}
                """);
        assertThat(WecomSnapshotSource.parse(p,"User","").ids()).containsExactly("0aA");
        assertThatThrownBy(()->WecomSnapshotSource.parse(p,"user","")).hasMessage("BAD_LIST");
        assertThatThrownBy(()->WecomSnapshotSource.parse(json.readTree("{\"errcode\":0}"),"User","")).hasMessage("BAD_LIST");
    }
}
