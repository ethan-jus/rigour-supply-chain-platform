package com.rigour.tenant.iam.application.service.settings;

import com.rigour.shared.context.CallerIdentity;
import com.rigour.tenant.iam.application.model.settings.AppAuthorizationSnapshot;
import com.rigour.tenant.iam.application.port.out.AppAuthorizationStore;

import org.springframework.stereotype.Service;

/** 授权读取与业务数据执行分工；这里只解析当前 IAM 和 HR 身份事实。 */
@Service
public final class AppAuthorizationService {
    private final AppAuthorizationStore store;

    public AppAuthorizationService(AppAuthorizationStore store) {
        this.store = store;
    }

    public com.rigour.tenant.iam.application.model.settings.CustomerAssignmentTarget
            customerAssignmentTarget(
                    CallerIdentity caller, String employeeCode, java.util.UUID userId) {
        return store.customerAssignmentTarget(caller, employeeCode, userId);
    }

    java.util.List<AppAuthorizationSnapshot> reviewSeat(java.util.UUID tenant,String code,java.util.List<String> actions){
        return store.reviewSeat(tenant,code,actions);
    }

    public AppAuthorizationSnapshot authorization(CallerIdentity caller, String action) {
        return store.authorization(caller, action);
    }

    public java.util.List<AppAuthorizationSnapshot> authorizations(CallerIdentity caller, java.util.List<String> actions) {
        return store.authorizations(caller, actions);
    }
}
