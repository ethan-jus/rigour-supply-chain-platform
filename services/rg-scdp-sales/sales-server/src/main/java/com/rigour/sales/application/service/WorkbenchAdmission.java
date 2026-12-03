package com.rigour.sales.application.service;

import com.rigour.sales.application.port.out.SalesVoiceProfileRepository;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.util.UUID;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

@Service
public class WorkbenchAdmission {
    private final com.rigour.sales.application.port.out.SalesWorkQueryRepository rules;
    private final com.rigour.sales.application.port.out.SalesWorkAttendanceRepository attendance;
    private final java.time.Clock clock;
    private final Environment environment;
    private final SalesVoiceProfileRepository voices;

    public WorkbenchAdmission(Environment environment, SalesVoiceProfileRepository voices,
            com.rigour.sales.application.port.out.SalesWorkQueryRepository rules,
            com.rigour.sales.application.port.out.SalesWorkAttendanceRepository attendance, java.time.Clock clock) {
        this.rules = rules;
        this.attendance = attendance;
        this.clock = clock;
        this.environment = environment;
        this.voices = voices;
    }

    public void checkAction(UUID tenant, com.rigour.sales.application.port.out.SalesWorkQueryRepository.SalesProfile profile) {
        if (attendance.hasOpenPermissionInterruption(tenant,profile.id()))
            throw new com.rigour.shared.core.exception.StateConflictException("手机作业权限已中断，请恢复定位和麦克风后重试");
        Boolean required = rules.findActiveVisitPolicy(tenant,profile.id(),profile.cityOrgId(),clock.instant())
                .map(com.rigour.sales.application.port.out.SalesWorkQueryRepository.VisitPolicy::captureRules)
                .map(com.rigour.sales.api.v1.model.SalesVisitPolicyModels.CaptureRules::requireVoiceEnrollment).orElse(null);
        if (needsVoice(tenant,profile.id(),profile.employeeCode(),required))
            throw new BusinessException(ErrorCode.SALES_VOICE_PROFILE_REQUIRED);
    }

    private boolean needsVoice(UUID tenant, UUID profile, String employeeCode, Boolean published) {
        String prefix = "rigour.workbench.voice." + tenant;
        boolean required = published != null ? published : environment.getProperty(prefix + ".required", Boolean.class,
                environment.getProperty("rigour.workbench.voice-default-required", Boolean.class, true));
        if (!required) return false;
        var exempt = Binder.get(environment).bind(prefix + ".exempt-employees",
                org.springframework.boot.context.properties.bind.Bindable.listOf(String.class)).orElse(java.util.List.of());
        return (employeeCode == null || !exempt.contains(employeeCode)) && !voices.read(tenant, profile, "").registered();
    }


}
