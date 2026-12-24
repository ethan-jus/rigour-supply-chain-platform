package com.rigour.integration.api.v1.model;

import java.time.Instant;
import java.util.UUID;

public final class WecomScope {
    private WecomScope() {}
    public static final String RESOLVE="/internal/v1/integration/wecom/employee-scope/resolve";
    public static final String PERMISSION="integration:wecom:resolve";
    public static final String CRM="rigour-merchant-crm-service";

    public record Request(String tenantId,String corpId,String agentId,String scopeId,String identityScope,
                          String employeeId,String userid,long generation,long bindingRevision) {}
    public record Decision(Request subject,boolean allowed,String reason,boolean paused,UUID lastSuccessRun,
                           long generation,long bindingRevision,Instant observedAt,Instant expiresAt) {}
}
