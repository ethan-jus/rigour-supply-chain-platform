package com.rigour.order.application.service.sales;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.order.api.v1.PaymentFilterApi.Person;
import com.rigour.order.application.port.out.*;
import com.rigour.order.application.port.out.HrEmployeeDisplayClient.EmployeeLabel;
import com.rigour.shared.context.*;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PaymentFilterServiceTest {
    @ParameterizedTest @EnumSource(RegisterPage.class)
    void enrichesVisibleCodesOnlyAndPreservesHistoryWithoutHr(RegisterPage page) {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var store = mock(PaymentFilterStore.class);
        var hr = mock(HrEmployeeDisplayClient.class);
        var first = new Person("A", "原姓名", "BJ", null, List.of("曾用名"));
        var collector = new Person("C", "C", null);
        var unknown = new Person("D", "历史姓名", null);
        when(store.visible(tenant.toString(),page)).thenReturn(new PaymentFilterStore.Visible(
                List.of(first, unknown), List.of(), Set.of(), Map.of(), List.of(), List.of(collector)));
        when(hr.historicalLabels(any(), eq(Set.of("A","C","D")))).thenReturn(List.of(
                new EmployeeLabel("A","新姓名","LEFT"), new EmployeeLabel("C","回款人","LEFT"),
                new EmployeeLabel("B","不允许出现","ACTIVE"))).thenThrow(new IllegalStateException());
        var service = new PaymentFilterService(store, null, hr, null);
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(),1,1,1,Set.of(),Set.of("order:read")));
        try {
            var result = service.options(page);
            assertThat(result.employees()).containsExactly(new Person("A","新姓名","BJ","LEFT",List.of("曾用名","原姓名")), unknown);
            assertThat(result.paymentEmployees()).containsExactly(new Person("C","回款人",null,"LEFT",List.of()));
            assertThat(service.options(page).employees()).containsExactly(first, unknown);
        } finally {
            TestAuthorizationContext.clear();
        }
    }
}
