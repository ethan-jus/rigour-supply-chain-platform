package com.rigour.merchant.application.port.out;

import java.util.List;

/** CRM 只按 HR 稳定员工编码核验新主责，不创建或维护人员档案。 */
public interface CrmEmployeeClient {
    record Owner(
            String code,
            String name,
            boolean usable,
            String unavailableReason,
            long revision,
            Long departmentId,
            String departmentName,
            List<Long> departmentAncestorIds,
            long organizationVersion,
            long accessVersion) {
        public Owner {
            departmentAncestorIds = List.copyOf(departmentAncestorIds);
        }

        public Owner(String code, String name, boolean usable, String reason, long revision) {
            this(code, name, usable, reason, revision, null, null, List.of(), 0, 0);
        }
    }

    java.util.Map<String,String> names(String tenant,List<String> codes);

    Owner owner(String tenant, String employeeCode);

    List<String> departmentMembers(String tenant, List<String> departments, boolean descendants);

    List<Owner> search(String tenant, String keyword);

    record Department(String id, String parentId, String name) {}

    default List<Department> salesDepartments(String tenant) {
        return List.of();
    }

    List<Long> departed(String tenant, List<Long> ids);
}
