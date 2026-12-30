package com.rigour.order.application.port.out;

import com.rigour.shared.context.CallerIdentity;
import java.util.List;
import java.util.Set;

/** Order读取HR员工展示信息的端口；业务主表只保存员工编码。 */
public interface HrEmployeeDisplayClient {
    /** 无 HR 通道时的空实现；只保留筛选部门本身，不静默放大成全量。 */
    HrEmployeeDisplayClient NONE = new HrEmployeeDisplayClient() {
        @Override
        public List<EmployeeDisplay> resolve(CallerIdentity caller, Set<String> employeeCodes) {
            return List.of();
        }

        @Override
        public Set<Long> departmentIdsInScope(
                CallerIdentity caller, Long departmentId, Boolean includeSubDepartments) {
            return departmentId == null ? Set.of() : Set.of(departmentId);
        }
    };

    record EmployeeLabel(String employeeCode, String employeeName, String employmentStatus) {}

    /** 仅为已获授权的历史单据补展示信息，不能作为业务选人目录。 */
    default List<EmployeeLabel> historicalLabels(CallerIdentity caller, Set<String> codes) {
        return List.of();
    }

    List<EmployeeDisplay> resolve(CallerIdentity caller, Set<String> employeeCodes);

    /**
     * 部门范围内的部门ID集合（含自身；includeSubDepartments 为空或 true 时含子部门）。
     * 订单归属按快照部门匹配，这里只解析部门树，避免用当前员工归属改写历史口径。
     */
    Set<Long> departmentIdsInScope(
            CallerIdentity caller, Long departmentId, Boolean includeSubDepartments);

    /** 当前部门员工仅用于缺少历史部门快照的订单。 */
    default Set<String> departmentEmployeeCodes(CallerIdentity caller, Long departmentId, Boolean includeSubDepartments) {
        throw new UnsupportedOperationException("HR部门人员查询未配置");
    }

    default List<DepartmentDisplay> departments(CallerIdentity caller) { return List.of(); }

    record Assignment(long id, long departmentId, String departmentName, boolean beforeDeparture) {
        public Assignment(long id, long departmentId, String departmentName) {
            this(id, departmentId, departmentName, false);
        }
    }
    default Assignment paymentAssignment(CallerIdentity caller, String code, java.time.Instant at) {
        return assignmentAt(caller, code, at);
    }
    default Assignment assignmentAt(CallerIdentity caller, String code, java.time.Instant at) { return null; }

    record DepartmentDisplay(Long id, Long parentId, String name, String status) {}

    record EmployeeDisplay(
            String employeeCode, String employeeName, String employmentStatus, String departmentName) {
    }
}
