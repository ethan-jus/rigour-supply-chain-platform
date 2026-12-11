package com.rigour.sales.application.port.out;

import com.rigour.hr.api.v1.model.HrFieldworkOrganization;
import com.rigour.merchant.api.v1.model.FieldworkSources;

import java.time.Instant;
import java.util.*;

public interface FieldworkDirectory {
    List<HrFieldworkOrganization.Member> salesMembers(UUID tenant, Instant at);

    List<HrFieldworkOrganization> organization(UUID tenant, Instant instant, List<String> codes);

    List<com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.LoginEvent> deviceLogins(
            UUID tenant, com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.LoginQuery query);

    List<HrFieldworkOrganization.Department> salesDepartments(UUID tenant);

    Map<Long, String> storeRegions(UUID tenant, List<Long> stores);

    FieldworkSources.Result sources(UUID tenant, FieldworkSources.Query query);
}
