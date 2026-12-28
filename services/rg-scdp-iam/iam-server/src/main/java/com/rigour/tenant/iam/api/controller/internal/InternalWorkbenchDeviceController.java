package com.rigour.tenant.iam.api.controller.internal;

import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.*;
import com.rigour.tenant.iam.application.port.out.WorkbenchLoginReader;
import org.springframework.web.bind.annotation.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@RestController
public class InternalWorkbenchDeviceController {
    private static final String PERMISSION = "iam:workbench:device-history";
    private static final UUID SALES = UUID.nameUUIDFromBytes("service:rigour-sales-work-service".getBytes(StandardCharsets.UTF_8));
    private final WorkbenchLoginReader history;

    public InternalWorkbenchDeviceController(WorkbenchLoginReader history) { this.history = history; }

    @PostMapping("/internal/v1/iam/workbench-device-logins")
    public ApiResponse<List<LoginEvent>> logins(@RequestBody LoginQuery query) {
        var caller = AuthorizationContext.requireCurrent();
        AuthorizationContext.requirePermission(PERMISSION);
        if (!"SERVICE".equals(caller.principalScope()) || !SALES.equals(caller.principalId()) || caller.tenantId()==null)
            throw new AuthorizationDeniedException(PERMISSION);
        if (query==null || query.date()==null || query.employeeCode()==null || query.employeeCode().isBlank() || query.employeeCode().length()>50)
            throw new RequestValidationException("请指定员工与日期");
        return ApiResponse.success(history.read(caller.tenantId(), query.employeeCode(), query.date()).stream()
                .map(login -> new LoginEvent(login.occurredAt(), login.deviceNumber())).toList());
    }
}
