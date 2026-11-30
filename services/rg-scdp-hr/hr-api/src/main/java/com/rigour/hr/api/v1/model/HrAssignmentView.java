package com.rigour.hr.api.v1.model;

import java.time.Instant;

/** 保留原始任职起止时间，并提供核薪使用的首任起始时间。 */
public record HrAssignmentView(
        Long id,
        Long departmentId,
        String departmentName,
        String positionCode,
        String positionName,
        Instant effectiveFrom,
        Instant effectiveTo,
        Instant payrollEffectiveFrom) {
    public HrAssignmentView(
            Long id, Long departmentId, String departmentName, String positionCode, String positionName,
            Instant effectiveFrom, Instant effectiveTo) {
        this(id, departmentId, departmentName, positionCode, positionName, effectiveFrom, effectiveTo, effectiveFrom);
    }
}
