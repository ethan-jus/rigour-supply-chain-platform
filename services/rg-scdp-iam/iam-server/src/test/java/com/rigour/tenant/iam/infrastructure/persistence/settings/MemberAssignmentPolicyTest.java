package com.rigour.tenant.iam.infrastructure.persistence.settings;

import com.rigour.tenant.iam.application.port.out.AppEmployeeClient.Employee;
import com.rigour.tenant.iam.application.service.settings.AppGrantDeniedException;
import com.rigour.tenant.iam.application.service.settings.AppMemberModels.Assignment;
import com.rigour.tenant.iam.infrastructure.persistence.settings.MemberAssignmentPolicy.Definition;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MemberAssignmentPolicyTest {
    private final UUID actor = UUID.randomUUID(), target = UUID.randomUUID(), city = UUID.randomUUID(),
            sensitive = UUID.randomUUID(), management = UUID.randomUUID(), builtin = UUID.randomUUID(),
            disabled = UUID.randomUUID();
    private final Map<UUID, Definition> definitions = Map.of(
            city, new Definition("CITY", true, false, false, false, true),
            management, new Definition("USER_ADMIN", true, false, true, false, false),
            sensitive, new Definition("FINANCE", true, false, false, true, false),
            builtin, new Definition("ROOT", true, true, true, false, false),
            disabled, new Definition("OLD", false, false, false, false, false));
    private final MemberAssignmentPolicy hr = new MemberAssignmentPolicy(actor, false, definitions);
    private final MemberAssignmentPolicy admin = new MemberAssignmentPolicy(actor, true, definitions);

    private Employee employee(Long... departments) {
        return new Employee(1, "E", "员工", "ACTIVE", 1L, "部门", null, null,
                List.of(), 1, 1, 1, true, null, List.of(departments));
    }

    private List<Assignment> grant(UUID id) { return List.of(new Assignment(id, Map.of())); }

    @Test void managedScopeBelongsToRecipient() {
        hr.checkRoles(grant(city), true, employee(22L));
        assertThrows(RequestValidationException.class, () -> hr.checkRoles(grant(city), true, employee()));
        assertThrows(RequestValidationException.class, () -> admin.checkRoles(grant(city), true, employee()));
    }

    @Test void administrativeAndSensitiveAccountsProtectedInBothDirections() {
        for (UUID id : List.of(management, sensitive)) {
            assertThrows(AppGrantDeniedException.class, () -> hr.checkTarget(target, grant(id)));
            assertThrows(AppGrantDeniedException.class, () -> hr.checkRoles(grant(id), true, employee()));
            admin.checkTarget(target, grant(id));
            admin.checkRoles(grant(id), true, employee());
        }
        for (var policy : List.of(hr, admin)) {
            assertThrows(AppGrantDeniedException.class, () -> policy.checkTarget(actor, grant(city)));
            assertThrows(AppGrantDeniedException.class, () -> policy.checkTarget(target, grant(builtin)));
        }
    }

    @Test void invalidRolesAndOverridesAreRejected() {
        for (UUID id : List.of(disabled, builtin, UUID.randomUUID()))
            assertThrows(RequestValidationException.class, () -> admin.checkRoles(grant(id), true, employee()));
        var a = grant(city).getFirst();
        assertThrows(RequestValidationException.class, () -> hr.checkRoles(List.of(a, a), true, employee(22L)));
        var override = new Assignment(city, Map.of(city, Map.of("DEPARTMENT", List.of("1"))));
        assertThrows(RequestValidationException.class, () -> hr.checkRoles(List.of(override), true, employee(22L)));
    }

    @Test void businessAndReadPermissionsAreNotManagementWrites() {
        for (String code : List.of("supply:user:read", "crm:store:archive", "supply:role:read"))
            assertFalse(MemberAssignmentPolicy.managementPermission(code));
        for (String code : List.of("supply:user:reset-password", "supply:user:assign-role",
                "supply:role:grant", "supply:menu:update", "supply:parameter:update"))
            assertTrue(MemberAssignmentPolicy.managementPermission(code));
    }
}
