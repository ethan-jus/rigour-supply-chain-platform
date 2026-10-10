package com.rigour.order.application.service.sales;
import com.rigour.order.api.v1.model.PaymentVoucherAuditModels.*;
import com.rigour.order.application.port.out.PaymentVoucherAuditStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.BusinessException;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
class PaymentVoucherAuditServiceTest {
    final UUID tenant=UUID.randomUUID(),user=UUID.randomUUID();
    void caller(String... permissions){TestAuthorizationContext.set(new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of(permissions)));}
    @AfterEach void clear(){TestAuthorizationContext.clear();}
    @Test void reviewRequiresFinancePermissionCurrentFingerprintAndWriteScope() {
        var store=mock(PaymentVoucherAuditStore.class);var service=new PaymentVoucherAuditService(store,mock(com.rigour.order.application.port.out.CrmCustomerAreaDisplayClient.class));
        caller("order:read");
        assertThatThrownBy(()->service.review(new ReviewRequest("g","f","NEED_EVIDENCE","note"))).isInstanceOf(AuthorizationDeniedException.class);
        var p=new Payment("1","P1","1","SO1","C","S",BigDecimal.TEN,null,"CHECKED",false,"T",List.of("a"),List.of(new Evidence("a",BigDecimal.TEN,"T","")));
        var group=PaymentVoucherAuditEngine.scan(List.of(p),Map.of()).groups().get(0);
        when(store.payments(tenant.toString(),"order:read")).thenReturn(List.of(p));
        when(store.payments(tenant.toString(),"order:payment:check")).thenReturn(List.of(p));
        caller("order:read","order:payment:check");
        assertThatThrownBy(()->service.review(new ReviewRequest(group.key(),"old","NORMAL_COMBINED","依据"))).isInstanceOf(BusinessException.class).hasMessageContaining("变化");
        when(store.payments(tenant.toString(),"order:payment:check")).thenReturn(List.of());
        assertThatThrownBy(()->service.review(new ReviewRequest(group.key(),group.fingerprint(),"NORMAL_COMBINED","依据"))).isInstanceOf(AuthorizationDeniedException.class);
        verify(store,never()).appendReview(any(),any(),any(),any(),any(),any(),any());
        when(store.payments(tenant.toString(),"order:payment:check")).thenReturn(List.of(p));
        service.review(new ReviewRequest(group.key(),group.fingerprint(),"NORMAL_COMBINED"," 已查原图 "));
        verify(store).appendReview(tenant.toString(),group.key(),group.fingerprint(),"NORMAL_COMBINED","已查原图",user.toString(),List.of("1"));
        service.review(new ReviewRequest(group.key(),group.fingerprint(),"NORMAL","已确认正常"));
        verify(store).appendReview(tenant.toString(),group.key(),group.fingerprint(),"NORMAL","已确认正常",user.toString(),List.of("1"));
    }
    @Test void cityNamesUseOnlyAuthorizedRowsAndDoNotAffectReviewFingerprint() {
        var store=mock(PaymentVoucherAuditStore.class);
        var areas=mock(com.rigour.order.application.port.out.CrmCustomerAreaDisplayClient.class);
        var service=new PaymentVoucherAuditService(store,areas);
        var p=new Payment("1","P1","1","SO1","C","S",BigDecimal.TEN,null,"CHECKED",false,"T",List.of("a"),List.of(new Evidence("a",BigDecimal.TEN,"T","")),"430100",null);
        caller("order:read");
        when(store.payments(tenant.toString(),"order:read")).thenReturn(List.of(p));
        when(store.reviews(tenant.toString())).thenReturn(Map.of());
        when(areas.resolve(any(),eq(Set.of("430100")))).thenReturn(List.of(new com.rigour.order.application.port.out.CrmCustomerAreaDisplayClient.CustomerAreaDisplay("430100","长沙市")));
        var scan=service.scan();
        assertThat(scan.groups().getFirst().payments().getFirst().city()).isEqualTo("长沙市");
        assertThat(scan.groups().getFirst().fingerprint()).isEqualTo(PaymentVoucherAuditEngine.scan(List.of(p),Map.of()).groups().getFirst().fingerprint());
        verify(areas).resolve(argThat(c->c.tenantId().equals(tenant)),eq(Set.of("430100")));
    }

}
