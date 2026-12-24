package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.StoreContactModels.*;
import com.rigour.merchant.application.port.out.StoreReferenceClient;
import com.rigour.settings.api.v1.model.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ContactRolesTest {
    private final Role owner = new Role("D_OWNER","老板");
    private final Role buyer = new Role(null," 采购 ");

    @Test void stableOrderAndTextWithoutPunctuationSplitting() {
        var result = ContactRoles.normalize(null,List.of(buyer,owner,buyer));
        assertThat(result.first()).isEqualTo("采购");
        assertThat(result.explicit()).containsExactly(ContactRoles.text("采购"), owner);
        assertThat(ContactRoles.text(" 店长、采购 ").name()).isEqualTo("店长、采购");
        assertThat(ContactRoles.normalize(" 店长 ",null).explicit()).isNull();
    }

    @Test void rejectsMalformedAndContradictoryItems() {
        for (var roles : List.of(List.<Role>of(),List.of(new Role(null," ")),List.of(new Role(null,"长".repeat(51))),
                List.of(owner,new Role("D_OWNER","其他")),List.of(owner,new Role("D_OTHER","老板")),
                List.of(new Role("D_bad","老板")), List.of(new Role("T_wrong","采购")),
                Arrays.asList(owner,null))) {
            assertThatThrownBy(() -> ContactRoles.normalize(null,roles)).isInstanceOf(RequestValidationException.class);
        }
        assertThatThrownBy(() -> ContactRoles.normalize("采购",List.of(owner))).isInstanceOf(RequestValidationException.class);
    }

    @Test void dictionaryIsTenantBoundAndUnchangedCodesDoNotDependOnAvailability() {
        var reference = mock(StoreReferenceClient.class);
        var disabled = new Role("D_OLD","历史");
        ContactRoles.validateNew("t",List.of(disabled),List.of(disabled),reference);
        verifyNoInteractions(reference);
        String code = "STORE_CONTACT_ROLE";
        when(reference.dictionaries("t",List.of(code))).thenReturn(List.of(new EffectiveDictView(
                new DictView(1L,code,"角色","CRM",null,1),List.of(
                new DictItemView(1L,code,1,null,"OWNER","老板",null,1,1),
                new DictItemView(2L,code,1,null,"OLD","历史",null,2,1,false)))));
        ContactRoles.validateNew("t",List.of(owner),List.of(),reference);
        for (var invalid : List.of(disabled,new Role("D_OWNER","伪造"),new Role("D_UNKNOWN","未知"))) {
            assertThatThrownBy(() -> ContactRoles.validateNew("t",List.of(invalid),List.of(),reference))
                    .isInstanceOf(RequestValidationException.class);
        }
        assertThatThrownBy(() -> ContactRoles.validateNew("other",List.of(owner),List.of(),reference))
                .isInstanceOf(RequestValidationException.class);
    }

    @Test void originalConstructorLayoutsPreserveExactCommandBytes() {
        var json = new ObjectMapper();
        var id = "fixed-request-0001";
        assertThat(json.writeValueAsString(new Create(id,"甲","店长",true,null,null))).isEqualTo("""
                {"requestId":"fixed-request-0001","name":"甲","role":"店长","primary":true,"phone":null,"wechatHint":null}""");
        assertThat(json.writeValueAsString(new Update(id,2,3,"甲","店长",true,"ACTIVE","核实"))).isEqualTo("""
                {"requestId":"fixed-request-0001","revision":2,"personRevision":3,"name":"甲","role":"店长","primary":true,"status":"ACTIVE","reason":"核实"}""");
        assertThat(json.writeValueAsString(new Link(id,"1","2"," 店长 ",false,"本人"))).isEqualTo("""
                {"requestId":"fixed-request-0001","sourceStoreId":"1","contactId":"2","role":" 店长 ","primary":false,"reason":"本人"}""");
    }
}
