package com.rigour.tenant.iam.application.port.out;

import com.rigour.shared.context.CallerIdentity;
import com.rigour.tenant.iam.application.model.settings.AppAuthorizationSnapshot;

public interface AppAuthorizationStore {
    com.rigour.tenant.iam.application.model.settings.CustomerAssignmentTarget
            customerAssignmentTarget(
                    CallerIdentity caller, String employeeCode, java.util.UUID userId);

    default java.util.List<AppAuthorizationSnapshot> reviewSeat(java.util.UUID tenant,String code,java.util.List<String> actions){
        return java.util.List.of();
    }

    AppAuthorizationSnapshot authorization(CallerIdentity caller, String action);

    default java.util.List<AppAuthorizationSnapshot> authorizations(CallerIdentity caller, java.util.List<String> actions) {
        return actions.stream().map(action -> authorization(caller, action)).toList();
    }
}
