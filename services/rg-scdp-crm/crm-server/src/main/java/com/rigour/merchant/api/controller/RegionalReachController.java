package com.rigour.merchant.api.controller;

import com.rigour.merchant.api.v1.model.RegionalReach.*;
import com.rigour.merchant.application.port.out.RegionalReachQuery;
import com.rigour.shared.context.*;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class RegionalReachController {
    private final RegionalReachQuery query;

    public RegionalReachController(RegionalReachQuery query) { this.query = query; }

    @PostMapping("/internal/v1/crm/analytics-source/wecom-reach")
    public Counts counts(@RequestBody Request request) {
        var actor = AuthorizationContext.requireCurrent();
        if (!"SERVICE".equals(actor.principalScope()) || actor.tenantId() == null)
            throw new AuthorizationDeniedException("service-source-snapshot-caller");
        AuthorizationContext.requirePermission("crm:analytics:source-read");
        return query.counts(actor.tenantId().toString(), request);
    }
}
