package com.rigour.tenant.iam.infrastructure.persistence.settings;

import com.rigour.tenant.iam.application.port.out.AppEmployeeClient.Employee;
import com.rigour.tenant.iam.application.service.settings.AppGrantDeniedException;
import com.rigour.tenant.iam.application.service.settings.AppMemberModels.Assignment;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;

/** 已定义角色的分配边界。业务数据范围只由接收角色的员工解析。 */
record MemberAssignmentPolicy(UUID actor, boolean administrator, Map<UUID, Definition> definitions) {
    record Definition(String code, boolean active, boolean builtin, boolean management,
                      boolean adminOnly, boolean managed) {}

    static boolean managementPermission(String permission) {
        if (permission == null || permission.endsWith(":read")) return false;
        return permission.startsWith("supply:user:") || permission.startsWith("supply:role:")
                || permission.startsWith("supply:menu:") || permission.startsWith("supply:parameter:");
    }

    boolean restricted(UUID roleId) {
        Definition d = definitions.get(roleId);
        return d == null || d.builtin() || (!administrator && (d.management() || d.adminOnly()));
    }

    boolean locked(UUID target, List<Assignment> current) {
        return actor.equals(target) || current.stream().anyMatch(a -> restricted(a.roleId()));
    }

    void checkTarget(UUID target, List<Assignment> current) {
        if (actor.equals(target)) throw AppGrantDeniedException.assignment("不能在用户管理中修改自己的账号或角色");
        if (locked(target, current)) throw AppGrantDeniedException.assignment("该账号包含受限角色，请由管理员操作");
    }

    void checkRoles(List<Assignment> next, boolean active, Employee employee) {
        if (next == null || next.size() > 50 || (active && next.isEmpty()))
            throw new RequestValidationException("启用用户至少选择一个有效角色，最多 50 个角色");
        Set<UUID> seen = new HashSet<>();
        for (Assignment assignment : next) {
            if (assignment == null || assignment.roleId() == null || !seen.add(assignment.roleId())
                    || assignment.parameters() == null || !assignment.parameters().isEmpty())
                throw new RequestValidationException("角色分配重复或参数无效");
            Definition d = definitions.get(assignment.roleId());
            if (d == null || !d.active() || d.builtin())
                throw new RequestValidationException("请选择有效普通角色");
            if (restricted(assignment.roleId()))
                throw AppGrantDeniedException.assignment("所选角色仅管理员可分配");
            if (active && d.managed() && (employee == null || !employee.usable()
                    || employee.managedDepartmentIds().isEmpty()))
                throw new RequestValidationException("该员工尚未负责有效部门，请先在部门管理中设置负责人");
        }
    }
}
