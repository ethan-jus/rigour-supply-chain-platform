package com.rigour.hr.api;

import com.rigour.hr.api.v1.model.HrFieldworkOrganization;
import com.rigour.hr.infrastructure.persistence.repository.FieldworkOrganizationQuery;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.RequestValidationException;

import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.List;

@RestController
public class FieldworkOrganizationController {
    private final FieldworkOrganizationQuery organizations;

    public FieldworkOrganizationController(FieldworkOrganizationQuery organizations) {
        this.organizations = organizations;
    }

    @PostMapping("/internal/v1/hr/fieldwork/organization")
    public ApiResponse<List<HrFieldworkOrganization>> resolve(
            @RequestParam Instant at, @RequestBody List<String> codes) {
        var caller = authorizedCaller();
        if (codes == null
                || codes.size() > 200
                || codes.stream().anyMatch(c -> c == null || c.isBlank() || c.length() > 50))
            throw new RequestValidationException("员工范围无效");
        return ApiResponse.success(organizations.find(caller.tenantId().toString(), at, codes));
    }

    @org.springframework.beans.factory.annotation.Value("${rigour.hr.fieldwork.position-names:业务员}")
    private List<String> fieldworkPositions;

    @PostMapping("/internal/v1/hr/fieldwork/organization/sales-members")
    public ApiResponse<List<HrFieldworkOrganization.Member>> salesMembers(@RequestParam Instant at) {
        return ApiResponse.success(organizations.salesMembers(authorizedCaller().tenantId().toString(), at, fieldworkPositions));
    }

    @PostMapping("/internal/v1/hr/fieldwork/organization/sales-departments")
    public ApiResponse<java.util.Map<String, String>> salesDepartments() {
        var names = new java.util.LinkedHashMap<String, String>();
        for (var row : salesDepartmentRows()) names.put(row.id(), row.name());
        return ApiResponse.success(names);
    }

    @PostMapping("/internal/v1/hr/fieldwork/organization/sales-department-tree")
    public ApiResponse<List<HrFieldworkOrganization.Department>> salesDepartmentTree() {
        return ApiResponse.success(salesDepartmentRows());
    }

    private List<HrFieldworkOrganization.Department> salesDepartmentRows() {
        return organizations.salesDepartments(authorizedCaller().tenantId().toString());
    }

    private CallerIdentity authorizedCaller() {
        var caller = AuthorizationContext.requireCurrent();
        if (!"SERVICE".equals(caller.principalScope()) || caller.tenantId() == null)
            throw new AuthorizationDeniedException("hr:employee:identity-read");
        AuthorizationContext.requirePermission("hr:employee:identity-read");
        return caller;
    }
}
