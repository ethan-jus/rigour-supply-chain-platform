package com.rigour.analytics.api.controller;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.analytics.application.port.out.StoreLinkBasis;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
public class StoreLinkBasisController {
    private final StoreLinkBasis store;
    public StoreLinkBasisController(StoreLinkBasis store) { this.store = store; }

    @PostMapping(BASIS)
    public Basis read(@RequestBody FactIds ids) {
        var caller = AuthorizationContext.requireCurrent();
        var order = UUID.nameUUIDFromBytes(("service:" + ORDER_SERVICE).getBytes(StandardCharsets.UTF_8));
        if (!"SERVICE".equals(caller.principalScope()) || !order.equals(caller.principalId())
                || caller.tenantId() == null || !caller.permissions().contains(BASIS_READ))
            throw new AuthorizationDeniedException(BASIS_READ);
        if (ids == null || !valid(ids.orders()) || !valid(ids.payments()))
            throw new RequestValidationException("请核对预演单据范围");
        return store.read(caller.tenantId().toString(),ids);
    }

    private boolean valid(List<Long> ids) {
        return ids != null && ids.size() <= 1000 && ids.stream().allMatch(id -> id != null && id > 0);
    }
}
