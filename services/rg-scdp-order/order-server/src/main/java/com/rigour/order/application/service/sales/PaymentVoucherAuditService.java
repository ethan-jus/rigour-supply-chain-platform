package com.rigour.order.application.service.sales;

import com.rigour.order.api.v1.model.PaymentVoucherAuditModels.*;
import com.rigour.order.application.port.out.PaymentVoucherAuditStore;
import com.rigour.order.application.port.out.CrmCustomerAreaDisplayClient;
import com.rigour.shared.context.CallerIdentity;
import java.nio.charset.StandardCharsets;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentVoucherAuditService {
    private final PaymentVoucherAuditStore store;
    private final CrmCustomerAreaDisplayClient areas;
    public PaymentVoucherAuditService(PaymentVoucherAuditStore store,CrmCustomerAreaDisplayClient areas) {this.store=store;this.areas=areas;}
    private List<Payment> withCities(String tenant,List<Payment> payments) {
        var codes=new LinkedHashSet<String>();for(var p:payments)if(p.regionCode()!=null&&!p.regionCode().isBlank())codes.add(p.regionCode());
        if(codes.isEmpty())return payments;
        var names=new HashMap<String,String>();
        var caller=new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes("service:rigour-order-center-service".getBytes(StandardCharsets.UTF_8)),UUID.fromString(tenant),null,null,UUID.randomUUID(),0,0,0,Set.of("ORDER_CENTER"),Set.of("crm:customer:read"));
        try {for(var a:areas.resolve(caller,codes))if(a!=null&&a.areaCode()!=null)names.put(a.areaCode(),a.areaName());}
        catch(RuntimeException ignored) { /* 展示名服务不可用时留空，不影响核查。 */ }
        return payments.stream().map(p->p.withCity(names.get(p.regionCode()))).toList();
    }
    private String tenant(String permission) {
        var c=AuthorizationContext.requireCurrent();
        if(c.tenantId()==null)throw new AuthorizationDeniedException("tenant-caller");
        AuthorizationContext.requirePermission(permission); return c.tenantId().toString();
    }
    @Transactional(readOnly=true) public Scan scan() {
        String t=tenant("order:read");
        return PaymentVoucherAuditEngine.scan(withCities(t,store.payments(t,"order:read")),store.reviews(t));
    }
    @Transactional public Review review(ReviewRequest request) {
        String t=tenant("order:payment:check"); tenant("order:read");
        if(request==null || request.groupKey()==null || request.fingerprint()==null || request.conclusion()==null ||
                !Set.of("NORMAL","NORMAL_COMBINED","CONFIRMED_DUPLICATE","NEED_EVIDENCE").contains(request.conclusion()) ||
                request.note()==null || request.note().isBlank() || request.note().length()>1000)
            throw new BusinessException(ErrorCode.BAD_REQUEST,"请选择结论并填写不超过1000字的核查说明",List.of());
        var group=PaymentVoucherAuditEngine.scan(store.payments(t,"order:read"),Map.of()).groups().stream()
            .filter(g->g.key().equals(request.groupKey())).findFirst()
            .orElseThrow(()->new BusinessException(ErrorCode.BAD_REQUEST,"核查组不存在或无权查看，请重新扫描",List.of()));
        var writable=new HashSet<>(store.payments(t,"order:payment:check").stream().map(Payment::id).toList());
        if(!writable.containsAll(group.payments().stream().map(Payment::id).toList())) throw new AuthorizationDeniedException("order:payment:check");
        if(!group.fingerprint().equals(request.fingerprint()))
            throw new BusinessException(ErrorCode.CONFLICT,"回款或凭证已变化，请重新扫描后核查",List.of());
        return store.appendReview(t,group.key(),group.fingerprint(),request.conclusion(),request.note().trim(),
            AuthorizationContext.requireCurrent().principalId().toString(),group.payments().stream().map(Payment::id).toList());
    }
}
