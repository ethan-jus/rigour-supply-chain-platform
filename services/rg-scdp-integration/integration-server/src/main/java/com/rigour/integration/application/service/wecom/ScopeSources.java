package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import com.rigour.hr.api.v1.model.WecomStaff.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;

public interface ScopeSources {
    Page staff(Domain d,String after,Long version);
    Numbers numbers(Domain d,Verify request);
    Directory directory(Domain d);
    interface Directory {
        Roster roster();
        String lookup(String phone);
        User user(String userid);
    }
}
