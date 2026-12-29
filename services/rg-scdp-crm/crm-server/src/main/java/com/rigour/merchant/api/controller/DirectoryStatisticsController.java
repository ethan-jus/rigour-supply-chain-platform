package com.rigour.merchant.api.controller;

import com.rigour.merchant.api.v1.model.RegionalReach.SalesSnapshot;
import com.rigour.merchant.application.port.out.DirectoryStatistics;
import com.rigour.shared.context.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class DirectoryStatisticsController {
    private final DirectoryStatistics source;
    public DirectoryStatisticsController(DirectoryStatistics source){this.source=source;}

    @GetMapping("/internal/v1/crm/analytics-source/wecom-directory")
    public SalesSnapshot statistics(){
        var actor=AuthorizationContext.requireCurrent();
        if(!"SERVICE".equals(actor.principalScope()) || actor.tenantId()==null)
            throw new AuthorizationDeniedException("service-source-snapshot-caller");
        AuthorizationContext.requirePermission("crm:analytics:source-read");
        return source.snapshot(actor.tenantId());
    }
}
