package com.rigour.hr.api.v1.model;

/** Filtered payroll reference for validating later export batches. */
public record PayrollExportSelectionView(String id, int revision, String month, String employeeCode) {}
