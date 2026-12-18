package com.rigour.hr.api.v1.model;

/** 历史单据展示用，不代表可作为新单据的经办人。 */
public record HrEmployeeLabel(String employeeCode, String employeeName, String employmentStatus) {}
