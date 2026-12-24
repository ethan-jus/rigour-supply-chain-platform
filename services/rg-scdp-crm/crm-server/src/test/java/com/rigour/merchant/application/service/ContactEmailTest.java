package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import com.rigour.merchant.api.StoreContactController;
import com.rigour.merchant.api.StoreWorkController;
import com.rigour.merchant.api.WecomController;
import com.rigour.merchant.api.v1.model.StoreContactModels.*;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted;
import com.rigour.merchant.application.port.out.StoreContactStore;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ContactEmailTest {
    private final String key = "fixed-request-0001";
    private final String email = "Li+tag@sub.example.com";
    private final StoreContactStore store = mock(StoreContactStore.class);
    private final StoreContactService service = new StoreContactService(mock(StorePoolService.class),store,Clock.systemUTC());
    private final Method method = new Method("3","EMAIL",email,"PENDING",null,null,null,1);
    private final Contact row = new Contact("2","甲",1,"店长",false,"ACTIVE",1,List.of(method),List.of());

    @Test void validatesSingleAddressWithoutChangingLocalPart() {
        assertThat(ContactEmail.normalize(" Li+tag@SUB.EXAMPLE.COM ")).isEqualTo(email);
        String longest = "a".repeat(64)+"@"+"x".repeat(63)+"."+"y".repeat(63)+".example";
        assertThat(ContactEmail.normalize(longest)).hasSize(200);
        for (String invalid : List.of(longest+"a","x@"+ "a".repeat(64)+".com","a".repeat(65)+"@a.com",
                "x@y","@x.com","a@a..com","a..b@a.b",".a@a.b","a.@a.b","a@-x.com","a@a-.com",
                "a@b.c.","中@a.com","a@b@c.d","a b@c.d","a@b.c,x@y.z","a@b.c;x@y.z",
                "a@b.c\n","\ra@b.c","a\t@b.c","\"a\"@c.d")) {
            assertThatThrownBy(() -> ContactEmail.normalize(invalid)).isInstanceOf(RequestValidationException.class)
                    .hasMessageNotContaining(invalid);
        }
    }

    @Test void oldAndMultiRoleRequestsHaveStableBytes() {
        var json = new ObjectMapper();
        var roles = List.of(new Role("D_OWNER","老板"),new Role("D_MANAGER","店长"));
        var old = new Create(key,"甲","老板",false,null,null,roles);
        assertThat(json.writeValueAsString(old)).isEqualTo("""
                {"requestId":"fixed-request-0001","name":"甲","role":"老板","primary":false,"phone":null,"wechatHint":null,"roles":[{"code":"D_OWNER","name":"老板"},{"code":"D_MANAGER","name":"店长"}]}""");
        service.create("1","MINE",new Create(key,"甲","店长",false,null,null,null,"  "));
        verify(store).create(any(),eq("1"),argThat(c -> c.email()==null),any());
    }

    @Test void writesRequireBothSwitchesAndExplicitCapability() {
        var api = new StoreContactController(service);
        var create = new Create(key,"甲","店长",false,null,null,null,email);
        var add = new AddMethod(key,"EMAIL"," Li+tag@SUB.EXAMPLE.COM ","补录");
        assertThatThrownBy(() -> api.create("1","MINE",create,true)).hasMessageContaining("暂未开放");
        setField(api,"readEmail",true);
        assertThatThrownBy(() -> api.add("1","2","MINE",add,true)).hasMessageContaining("暂未开放");
        setField(api,"writeEmail",true);
        assertThatThrownBy(() -> api.create("1","MINE",create,false)).hasMessageContaining("暂未开放");
        for (var bad : List.of(new AddMethod(key,"EMAIL"," ","说明"),new AddMethod(key,"EMAIL",email,"")))
            assertThatThrownBy(() -> api.add("1","2","MINE",bad,true)).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(store);
        when(store.addMethod(any(),any(),any(),any(),any())).thenReturn(row);
        assertThat(api.add("1","2","MINE",add,true).data()).isEqualTo(row);
        verify(store).addMethod(any(),eq("1"),eq("2"),argThat(c -> email.equals(c.value())),any());
        when(store.list(any(),eq("1"))).thenReturn(List.of(row));
        assertThatThrownBy(() -> api.verify("1","2","3","MINE",new VerifyMethod(key,1,"VERIFIED","PHONE_CALL","依据"),true))
                .hasMessageContaining("邮箱不支持");
    }

    @Test void lastMileFilteringDoesNotMutateSharedSnapshots() {
        var api = new StoreContactController(service);
        when(store.list(any(),eq("1"))).thenReturn(List.of(row));
        when(store.reception(any(),eq("1"),eq("4"))).thenReturn(List.of(row));
        assertThat(api.list("1","MINE",true).data().getFirst().methods()).isEmpty();
        setField(api,"readEmail",true);
        assertThat(api.list("1","MINE",true).data()).containsExactly(row);
        assertThat(api.list("1","MINE",false).data().getFirst().methods()).isEmpty();
        assertThat(api.reception("1","4","MINE",false).data().getFirst().methods()).isEmpty();
        assertThat(api.reception("1","4","MINE",true).data()).containsExactly(row);
        var wecom = mock(WecomService.class);
        var bind = new WecomController(wecom);
        setField(bind,"readEmail",true);
        when(wecom.bind("3",null)).thenReturn(row);
        assertThat(bind.bind("3",null,false).data().methods()).isEmpty();
        assertThat(bind.bind("3",null,true).data()).isEqualTo(row);
        var work = new StoreWorkController(null);
        var fieldwork = mock(StoreVisitFieldworkService.class);
        setField(work,"readEmail",true);
        setField(work,"fieldwork",fieldwork);
        var accepted = new Accepted(null,"user","employee",null,List.of(row));
        when(fieldwork.validate("1","4",null)).thenReturn(accepted);
        assertThat(work.validateFieldwork("1","4",null,false).data().contacts().getFirst().methods()).isEmpty();
        assertThat(work.validateFieldwork("1","4",null,true).data()).isEqualTo(accepted);
        setField(api,"readEmail",false);
        assertThat(api.list("1","MINE",true).data().getFirst().methods()).isEmpty();
        assertThat(row.methods()).containsExactly(method);
    }
}
